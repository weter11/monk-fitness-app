package com.monkfitness.app.character

import com.monkfitness.app.anatomy.AnatomyDefinition
import com.monkfitness.app.anatomy.AnatomyFrame
import com.monkfitness.app.anatomy.AnatomySolver
import com.monkfitness.app.anatomy.MuscleDefinition
import com.monkfitness.app.anatomy.MuscleHeadId
import com.monkfitness.app.anatomy.MuscleLayer
import com.monkfitness.app.anatomy.MuscleSide
import com.monkfitness.app.animation.Joint
import com.monkfitness.app.animation.SkeletonDefinition
import com.monkfitness.app.animation.SkeletonPose
import com.monkfitness.app.animation.Vector3
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Builds one muscle layer's skinned GLB: a section per muscle and side, each head swept along its
 * solved rest path.
 *
 * The surface is sculpted from what the atlas already authors — the radius knots give the profile,
 * `widthMetres`/`thicknessMetres` the cross-section's two semi-axes, and the tendon fractions where
 * the belly ends — rather than from a second table of anatomical numbers. Every ring vertex is then
 * pulled in to the skin's own surface, so a section cannot be authored outside the body it is drawn
 * in; a ring's outward direction is what that clearance is measured along.
 *
 * The builder lives in the app module, not in the exporter, so the check that regenerates the
 * checked-in assets is the same code that wrote them. It allocates freely: it runs offline.
 */
object MuscleMeshBuild {

    /** Ring vertices around the path; twelve carry an elliptical cross-section and its striation. */
    const val RING_SEGMENTS = 12

    /** Rings per head, so a belly's contour and its two tendon tapers interpolate rather than cut. */
    const val RING_COUNT = 17

    /** A ring's minor semi-axis keeps at least this share of its major one. */
    private const val MIN_ASPECT = 0.35f

    /**
     * How far a ring looks for the skin along one direction. It is a constant, not "a little past the
     * vertex", because the answer must not depend on where the ray stops: the export and the gate that
     * checks it cast the same length and must read the same run.
     */
    const val SKIN_REACH_METRES = 0.35f

    /** How far a ring looks along its own axes for the side it has less room on. */
    private const val AXIS_SEARCH_METRES = SKIN_REACH_METRES

    /** The narrowest a ring may be drawn across: below it a section is a line, not a surface. */
    private const val MIN_MAJOR_RADIUS_METRES = 0.0015f
    const val MIN_MINOR_RADIUS_METRES = 0.0006f

    /** A ring may use at most this fraction of the width a bend allows before the surface folds. */
    private const val FOLD_FRACTION = 0.9f

    /** How deep a fibre groove cuts, as a share of the ring's major semi-axis. */
    private const val GROOVE_DEPTH = 0.05f

    /** Path fraction over which the tendon's pale colour fades into the belly's. */
    private const val TENDON_FADE = 0.03f

    private const val MODE_TRIANGLES = 4
    private const val ARRAY_BUFFER = 34962
    private const val ELEMENT_ARRAY_BUFFER = 34963

    /**
     * Everything the mesh is derived from: the authored atlas, the bind-stance frame the solver
     * returns for it, the helper manifest and the rig whose skin the sections sit under.
     */
    class Input(
        val definition: AnatomyDefinition,
        val frame: AnatomyFrame,
        val atlas: HelperBindSet,
        val rig: GltfRig,
        val skin: MuscleSkinSurface,
        val unitsPerMetre: Float
    ) {
        companion object {
            /**
             * Solves the bind stance once and requires a rest path for every head, so a section is
             * never emitted around a path that does not exist.
             */
            fun of(
                definition: AnatomyDefinition,
                atlas: HelperBindSet,
                rigBytes: ByteArray,
                skeleton: SkeletonDefinition = SkeletonDefinition.DEFAULT_ADULT
            ): Input {
                val rig = GltfRig.parse(rigBytes)
                // The palette binds the rig's first `skinJoints` joints: the body's original 34, which
                // carry every muscle. A later joint may be appended (the distal digits are), but never
                // inserted before the palette, because the skin indexes them by position.
                require(rig.jointNodes.size >= atlas.skinJoints) {
                    "the rig skins ${rig.jointNodes.size} joints, the binds assume ${atlas.skinJoints}"
                }
                val driven = BoneMap.byJoint.values.toSet()
                for (index in atlas.skinJoints until rig.jointNodes.size) {
                    val name = rig.nodes[rig.jointNodes[index]].name
                    require(name !in driven) {
                        "joint $name sits past the muscle palette but the engine drives it"
                    }
                }
                val unitsPerMetre = X1Bind.unitsPerMetre(skeleton)
                val bindJoints = Array(Joint.entries.size) { Vector3() }
                for ((joint, position) in X1Bind.bindJoints(skeleton)) {
                    bindJoints[joint.index].set(position)
                }
                val bind = SkeletonPose(joints = bindJoints)
                val solver = AnatomySolver(definition, skeleton, unitsPerMetre.toDouble(), bind)
                val frame = AnatomyFrame.of(definition)
                try {
                    solver.solve(bind, frame)
                } finally {
                    solver.close()
                }
                for (slot in 0 until frame.headCount) {
                    require(frame.pointCounts[slot] >= 2) {
                        "head ${frame.heads[slot]} has no rest path, so it has no section to emit"
                    }
                }
                return Input(definition, frame, atlas, rig, MuscleSkinSurface.read(rigBytes), unitsPerMetre)
            }
        }
    }

    fun build(input: Input, layer: MuscleLayer): ByteArray {
        val binds = input.atlas.partition(layer)
        val sections = sections(input, binds, layer)
        return Glb(binds, input.rig, sections).write()
    }

    /** Every section of [layer], in the frame's own head order, sides after muscles. */
    private fun sections(input: Input, binds: HelperBinds, layer: MuscleLayer): List<Section> {
        val out = ArrayList<Section>()
        for (muscle in input.definition.muscles) {
            if (muscle.layer != layer) continue
            val shape = Shape.of(muscle)
            for (side in MuscleSide.entries) {
                val section = Section("${muscle.id}_${side.name}")
                for (headIndex in muscle.heads.indices) {
                    val head = MuscleHeadId(muscle.id, side, headIndex)
                    val group = binds.groupOf(head)
                    require(group >= 0) { "$head has no helper binds" }
                    val slot = input.frame.heads.indexOf(head)
                    require(slot >= 0) { "$head is not a slot of the definition" }
                    section.appendHead(
                        shape,
                        group,
                        binds,
                        pathOf(input.frame, slot, input.unitsPerMetre),
                        input.skin
                    )
                }
                require(section.vertexCount > 0) { "${section.name} has no geometry" }
                out += section
            }
        }
        return out
    }

    /**
     * One muscle's sculpting inputs: the radius profile, the cross-section's aspect and where its
     * tendon ends are. All three are authored in the atlas; nothing here invents a dimension.
     */
    private class Shape(
        val knots: List<Pair<Float, Float>>,
        val aspect: Float,
        val originTendon: Float,
        val insertionTendon: Float
    ) {
        val maxRadius: Float = knots.maxOf { it.second }

        fun radiusAt(u: Float): Float {
            require(knots.size >= 2) { "a muscle needs two radius knots to have a profile" }
            if (u <= knots.first().first) return knots.first().second
            if (u >= knots.last().first) return knots.last().second
            for (index in 0 until knots.size - 1) {
                val start = knots[index]
                val next = knots[index + 1]
                if (u > next.first) continue
                val span = next.first - start.first
                if (!(span > 0f)) return next.second
                // Cosine easing between two knots: the belly's contour leaves each knot with a zero
                // slope, which a straight line turns into a visible crease at every station.
                val t = (u - start.first) / span
                val eased = (1.0 - cos(Math.PI * t.toDouble())).toFloat() * 0.5f
                return start.second + (next.second - start.second) * eased
            }
            return knots.last().second
        }

        /** How much of the way this fraction of the path is into a tendon: 0 belly, 1 tendon. */
        fun tendonWeight(u: Float): Float {
            val origin = if (originTendon > 0f) clamp01((originTendon - u) / TENDON_FADE) else 0f
            val insertion = if (insertionTendon > 0f) {
                clamp01((u - (1f - insertionTendon)) / TENDON_FADE)
            } else {
                0f
            }
            return max(origin, insertion)
        }

        companion object {
            fun of(muscle: MuscleDefinition): Shape {
                val aspect = if (muscle.widthMetres > 0f) {
                    (muscle.thicknessMetres / muscle.widthMetres).coerceIn(MIN_ASPECT, 1f)
                } else {
                    1f
                }
                require(aspect > 0f) { "${muscle.id} has no cross-section thickness" }
                return Shape(
                    knots = muscle.radiusKnots,
                    aspect = aspect,
                    originTendon = muscle.tendon.originFraction.coerceIn(0f, 0.5f),
                    insertionTendon = muscle.tendon.insertionFraction.coerceIn(0f, 0.5f)
                )
            }
        }
    }

    /** One head's rest path in the rig's asset metres, with its cumulative arc length. */
    private fun pathOf(frame: AnatomyFrame, slot: Int, unitsPerMetre: Float): Path {
        val count = frame.pointCounts[slot]
        val points = FloatArray(count * 3)
        val scratch = FloatArray(3)
        for (index in 0 until count) {
            X1Bind.toAssetInto(
                Vector3(
                    frame.pointComponent(slot, index, 0),
                    frame.pointComponent(slot, index, 1),
                    frame.pointComponent(slot, index, 2)
                ),
                unitsPerMetre,
                scratch
            )
            scratch.copyInto(points, index * 3)
        }
        val cumulative = DoubleArray(count)
        for (index in 1 until count) {
            var sum = 0.0
            for (component in 0..2) {
                val delta = (points[index * 3 + component] - points[(index - 1) * 3 + component]).toDouble()
                sum += delta * delta
            }
            cumulative[index] = cumulative[index - 1] + sqrt(sum)
        }
        require(cumulative[count - 1] > 0.0) { "head ${frame.heads[slot]} has a degenerate rest path" }
        return Path(points, cumulative[count - 1], cumulative)
    }

    /** One muscle side's skinned surface: every head it owns, as sculpted rings. */
    private class Section(val name: String) {

        val positions = Floats()
        val normals = Floats()
        val tangents = Floats()
        val uvs = Floats()
        val colours = Floats()
        val joints = Ints()
        val weights = Floats()

        /** Belly triangles first, then the two tendon ends, so each range is a primitive of its own. */
        val bellyIndices = Ints()
        val tendonIndices = Ints()

        val vertexCount: Int get() = positions.size / 3

        fun appendHead(shape: Shape, group: Int, binds: HelperBinds, path: Path, skin: MuscleSkinSurface) {
            val stations = Array(binds.stationCount) { station ->
                val helper = binds.binds[binds.helperIndexOf(group, station)]
                Frame(helper.position, helper.basis)
            }
            val rings = Array(RING_COUNT) { ring -> ringFrame(ring, binds, stations, path) }

            // Which of the two radial axes is the flattened one is a property of the muscle, not of
            // one ring: deciding it ring by ring can turn the ellipse a right angle between two rings
            // and twist the bands between them through each other.
            val minorFirst = flattenedAxis(rings, skin)
            val bendLimit = FloatArray(RING_COUNT) { ring -> bendAllowance(rings, ring) }
            val points = Array(RING_COUNT) { ring ->
                val u = ring.toFloat() / (RING_COUNT - 1)
                ringEllipse(rings[ring], shape, u, minorFirst, min(bendLimit[ring], Float.MAX_VALUE), skin)
            }
            fitToSkin(rings, points, skin)
            val surfaceNormals = normalsOf(points)

            val first = vertexCount
            for (ring in 0 until RING_COUNT) {
                val u = ring.toFloat() / (RING_COUNT - 1)
                val owner = ownerAt(binds.stations, u)
                val frame = rings[ring]
                val tendon = shape.tendonWeight(u)
                for (segment in 0 until RING_SEGMENTS) {
                    val point = points[ring][segment]
                    val normal = surfaceNormals[ring * RING_SEGMENTS + segment]
                    positions.add(point[0])
                    positions.add(point[1])
                    positions.add(point[2])
                    normals.add(normal[0])
                    normals.add(normal[1])
                    normals.add(normal[2])
                    val tangent = orthogonalise(frame.axes, normal)
                    tangents.add(tangent[0])
                    tangents.add(tangent[1])
                    tangents.add(tangent[2])
                    tangents.add(1f)
                    uvs.add(u)
                    uvs.add(segment.toFloat() / RING_SEGMENTS)
                    writeColour(tendon, segment)
                    val helper = binds.paletteIndex(binds.helperIndexOf(group, owner.first))
                    val other = binds.paletteIndex(binds.helperIndexOf(group, owner.second))
                    joints.add(helper)
                    joints.add(other)
                    joints.add(helper)
                    joints.add(helper)
                    weights.add(owner.firstWeight)
                    weights.add(owner.secondWeight)
                    weights.add(0f)
                    weights.add(0f)
                }
            }

            for (ring in 0 until RING_COUNT - 1) {
                val lower = first + ring * RING_SEGMENTS
                val upper = lower + RING_SEGMENTS
                val tendon = shape.tendonWeight(ring.toFloat() / (RING_COUNT - 1)) >= 0.5f &&
                    shape.tendonWeight((ring + 1).toFloat() / (RING_COUNT - 1)) >= 0.5f
                val target = if (tendon) tendonIndices else bellyIndices
                for (segment in 0 until RING_SEGMENTS) {
                    val next = (segment + 1) % RING_SEGMENTS
                    // Wound so (b - a) x (c - a) points along the outward radial, not into the muscle.
                    target.add(lower + segment)
                    target.add(upper + segment)
                    target.add(upper + next)
                    target.add(lower + segment)
                    target.add(upper + next)
                    target.add(lower + next)
                }
            }

            appendCap(rings[0], binds, group, ownerAt(binds.stations, 0f), first, shape, inward = true)
            appendCap(
                rings[RING_COUNT - 1], binds, group, ownerAt(binds.stations, 1f),
                first + (RING_COUNT - 1) * RING_SEGMENTS, shape, inward = false
            )
        }

        /**
         * The ring's vertices: an ellipse whose minor axis is the muscle's flattened direction,
         * carved by alternating fibre grooves that fade out as the muscle thins into its tendon.
         */
        private fun ringEllipse(
            frame: Frame,
            shape: Shape,
            u: Float,
            minorIsFirst: Boolean,
            bendLimit: Float,
            skin: MuscleSkinSurface
        ): Array<FloatArray> {
            val radius = min(shape.radiusAt(u), bendLimit)
            val bellyShare = if (shape.maxRadius > 0f) clamp01(radius / shape.maxRadius) else 0f
            val groove = GROOVE_DEPTH * bellyShare * bellyShare
            val major = if (minorIsFirst) 2 else 0
            val minor = if (minorIsFirst) 0 else 2
            // Room is capped per axis, not as one sphere: where the path runs against the skin the
            // muscle flattens into the space it has instead of pinching to a point, which is how a
            // belly lies on the bone it covers.
            val roomMajor = roomAlong(frame, major, skin)
            val roomMinor = roomAlong(frame, minor, skin)
            val majorRadius = min(radius, roomMajor - MuscleSkinSurface.SKIN_MARGIN_METRES)
                .coerceAtLeast(MIN_MAJOR_RADIUS_METRES)
            val minorRadius = min(majorRadius * shape.aspect, roomMinor - MuscleSkinSurface.SKIN_MARGIN_METRES)
                .coerceIn(MIN_MINOR_RADIUS_METRES, majorRadius)
            val out = Array(RING_SEGMENTS) { FloatArray(3) }
            // Swapping which axis is major reverses the order the ring is walked in, which would
            // wind the band triangles inside out; walking it the other way cancels that.
            val spin = if (minorIsFirst) -1f else 1f
            for (segment in 0 until RING_SEGMENTS) {
                val angle = spin * 2.0 * Math.PI * segment / RING_SEGMENTS
                val cosA = cos(angle).toFloat()
                val sinA = sin(angle).toFloat()
                // Step round the section by equal angle, not by equal ellipse parameter: on a
                // flattened section the parameter crowds consecutive vertices together at the wide
                // ends, until the band between two rings there is a sliver whose facing is noise.
                val parameter = atan2(majorRadius * sinA, minorRadius * cosA)
                val cosT = cos(parameter).toFloat()
                val sinT = sin(parameter).toFloat()
                val across = if (segment % 2 == 0) 1f else 1f - groove
                val point = FloatArray(3)
                for (component in 0 until 3) {
                    point[component] = frame.point[component] +
                        cosT * majorRadius * across * frame.axes[major * 3 + component] +
                        sinT * minorRadius * frame.axes[minor * 3 + component]
                }
                out[segment] = point
            }
            return out
        }

        /** The tightest room the skin leaves along both directions of one radial axis. */
        private fun roomAlong(frame: Frame, axis: Int, skin: MuscleSkinSurface): Float {
            var tightest = Float.MAX_VALUE
            for (sign in intArrayOf(1, -1)) {
                val direction = floatArrayOf(
                    sign * frame.axes[axis * 3],
                    sign * frame.axes[axis * 3 + 1],
                    sign * frame.axes[axis * 3 + 2]
                )
                val reach = skin.reach(frame.point, direction, AXIS_SEARCH_METRES)
                if (reach < tightest) tightest = reach
            }
            return tightest
        }

        /**
         * Pulls each ring in until every vertex of it clears the skin, and spreads that pull to the
         * rings either side of it.
         *
         * Three things have to hold at once, which is why this is not one clamp per vertex. A vertex
         * that clears the skin by a wide margin still cannot be *stretched* — the ring's radius is the
         * ceiling everywhere. A single tight vertex must not leave a spike behind it, because the band
         * on either side folds around one — so the allowances are blended round the ring first. And the
         * blend can carry a neighbour's allowance over a vertex's own, so the ring then takes one
         * factor: the smallest ratio between an allowance and its blended radius. Sharing that factor
         * with the neighbouring rings makes the surface taper into a tight passage rather than step
         * into it.
         */
        private fun fitToSkin(rings: Array<Frame>, points: Array<Array<FloatArray>>, skin: MuscleSkinSurface) {
            val fitted = Array(RING_COUNT) { ring -> fitRing(rings[ring].point, points[ring], skin) }
            for (ring in 0 until RING_COUNT) {
                val shared = min(
                    fitted[ring].factor,
                    min(fitted[maxOf(ring - 1, 0)].factor, fitted[minOf(ring + 1, RING_COUNT - 1)].factor)
                )
                val centre = rings[ring].point
                for (segment in 0 until RING_SEGMENTS) {
                    val point = points[ring][segment]
                    val length = distance(centre, point)
                    if (!(length > 0f)) continue
                    // The radius that is drawn is the blended one, not the ellipse's: the blend is what
                    // the skin's room was measured against, and it is what the next ring has to meet.
                    val radius = min(fitted[ring].radius[segment] * shared, length)
                    for (component in 0 until 3) {
                        point[component] = centre[component] + (point[component] - centre[component]) * (radius / length)
                    }
                }
            }
        }

        /** One ring's radius per vertex, and the factor that brings all of them inside the skin. */
        private class Fitted(val radius: FloatArray, val factor: Float)

        /** The blended radius of a ring and the one factor that keeps every vertex of it inside the skin. */
        private fun fitRing(centre: FloatArray, ring: Array<FloatArray>, skin: MuscleSkinSurface): Fitted {
            val allowed = FloatArray(RING_SEGMENTS) { segment ->
                val point = ring[segment]
                val length = distance(centre, point)
                if (!(length > 0f)) return@FloatArray MIN_MINOR_RADIUS_METRES
                val direction = floatArrayOf(
                    (point[0] - centre[0]) / length,
                    (point[1] - centre[1]) / length,
                    (point[2] - centre[2]) / length
                )
                (skin.reach(centre, direction, SKIN_REACH_METRES) -
                    MuscleSkinSurface.SKIN_MARGIN_METRES).coerceAtLeast(MIN_MINOR_RADIUS_METRES)
            }
            var blended = FloatArray(RING_SEGMENTS) { segment ->
                min(allowed[segment], distance(centre, ring[segment]))
            }
            repeat(2) {
                val previous = blended.copyOf()
                for (segment in 0 until RING_SEGMENTS) {
                    blended[segment] = 0.25f * previous[(segment + RING_SEGMENTS - 1) % RING_SEGMENTS] +
                        0.5f * previous[segment] +
                        0.25f * previous[(segment + 1) % RING_SEGMENTS]
                }
            }
            var factor = 1f
            for (segment in 0 until RING_SEGMENTS) {
                if (blended[segment] > 0f) factor = min(factor, allowed[segment] / blended[segment])
            }
            return Fitted(blended, min(factor, 1f))
        }


        /**
         * How wide a ring at [ring] may be before the surface folds through its own centre line: a
         * section of radius `r` swept around a turn of angle `θ` in steps of `s` turns inside out once
         * `r > (s / 2) / tan(θ / 2)`. A straight run turns by nothing and bounds nothing.
         *
         * Gluteus maximus doubles back through 125° between two helper stations, which is the one
         * place a section of its authored width cannot follow its path; every other head turns far
         * less and keeps its radius.
         */
        private fun bendAllowance(rings: Array<Frame>, ring: Int): Float {
            var cap = Float.MAX_VALUE
            for (index in maxOf(ring - 1, 1)..minOf(ring + 1, RING_COUNT - 2)) {
                val before = subtract(rings[index].point, rings[index - 1].point)
                val after = subtract(rings[index + 1].point, rings[index].point)
                val beforeLength = magnitude(before)
                val afterLength = magnitude(after)
                if (!(beforeLength > 0f) || !(afterLength > 0f)) continue
                val cosine = (dot(before, after) / (beforeLength * afterLength)).coerceIn(-1f, 1f)
                val turn = Math.acos(cosine.toDouble())
                if (turn < 1e-6) continue
                val allowed = (0.5 * min(beforeLength, afterLength) / Math.tan(turn / 2.0)).toFloat()
                if (allowed < cap) cap = allowed * FOLD_FRACTION
            }
            return cap
        }

        /**
         * True when the muscle's first radial axis is the one it is flattened against, decided over the
         * whole head: the axis that has less room on more stations than its partner.
         */
        private fun flattenedAxis(rings: Array<Frame>, skin: MuscleSkinSurface): Boolean {
            var vote = 0f
            for (frame in rings) {
                vote += roomAlong(frame, 0, skin) - roomAlong(frame, 2, skin)
            }
            return vote <= 0f
        }

        /**
         * Closes an open end with a fan to the frame's centre. An open tube reads as a hollow sleeve at
         * the tendon end, which a single-sided material would show as a hole.
         */
        private fun appendCap(
            frame: Frame,
            binds: HelperBinds,
            group: Int,
            owner: Owner,
            ringBase: Int,
            shape: Shape,
            inward: Boolean
        ) {
            val centre = vertexCount
            val sign = if (inward) -1f else 1f
            positions.add(frame.point[0])
            positions.add(frame.point[1])
            positions.add(frame.point[2])
            normals.add(sign * frame.axes[3])
            normals.add(sign * frame.axes[4])
            normals.add(sign * frame.axes[5])
            tangents.add(frame.axes[3])
            tangents.add(frame.axes[4])
            tangents.add(frame.axes[5])
            tangents.add(1f)
            uvs.add(if (inward) 0f else 1f)
            uvs.add(0.5f)
            writeColour(shape.tendonWeight(if (inward) 0f else 1f), groove = 0)
            val helper = binds.paletteIndex(binds.helperIndexOf(group, owner.first))
            joints.add(helper)
            joints.add(helper)
            joints.add(helper)
            joints.add(helper)
            weights.add(1f)
            weights.add(0f)
            weights.add(0f)
            weights.add(0f)

            val target = if (shape.tendonWeight(if (inward) 0f else 1f) >= 0.5f) tendonIndices else bellyIndices
            for (segment in 0 until RING_SEGMENTS) {
                val next = (segment + 1) % RING_SEGMENTS
                target.add(centre)
                if (inward) {
                    target.add(ringBase + segment)
                    target.add(ringBase + next)
                } else {
                    target.add(ringBase + next)
                    target.add(ringBase + segment)
                }
            }
        }

        /** The authored belly colour, the tendon's pale fibre, or the groove between two ribs. */
        private fun writeColour(tendon: Float, groove: Int) {
            val dim = if (groove % 2 == 0) 1f else 0.82f
            val bellyRed = BELLY_RED * dim
            val bellyGreen = BELLY_GREEN * dim
            val bellyBlue = BELLY_BLUE * dim
            colours.add(bellyRed + (TENDON_RED - bellyRed) * tendon)
            colours.add(bellyGreen + (TENDON_GREEN - bellyGreen) * tendon)
            colours.add(bellyBlue + (TENDON_BLUE - bellyBlue) * tendon)
            colours.add(1f)
        }
    }

    /**
     * The surface normals of one head, from the sculpted rings themselves: the two ring neighbours
     * give the along-path tangent and the two segment neighbours the around-ring one, and the cross
     * product is flipped to point away from the ring's own centre.
     */
    private fun normalsOf(points: Array<Array<FloatArray>>): Array<FloatArray> {
        val out = Array(RING_COUNT * RING_SEGMENTS) { FloatArray(3) }
        for (ring in 0 until RING_COUNT) {
            val below = if (ring > 0) ring - 1 else ring
            val above = if (ring < RING_COUNT - 1) ring + 1 else ring
            val centre = average(points[ring])
            for (segment in 0 until RING_SEGMENTS) {
                val left = (segment - 1 + RING_SEGMENTS) % RING_SEGMENTS
                val right = (segment + 1) % RING_SEGMENTS
                val along = subtract(points[above][segment], points[below][segment])
                val around = subtract(points[ring][right], points[ring][left])
                val normal = cross(around, along)
                val radial = subtract(points[ring][segment], centre)
                if (dot(normal, radial) < 0f) {
                    for (component in 0 until 3) normal[component] = -normal[component]
                }
                val length = magnitude(normal)
                out[ring * RING_SEGMENTS + segment] = if (length > 1e-9f) {
                    floatArrayOf(normal[0] / length, normal[1] / length, normal[2] / length)
                } else {
                    unitOr(radial, floatArrayOf(0f, 1f, 0f))
                }
            }
        }
        return out
    }

    /** The along-path tangent made perpendicular to [normal]; the TANGENT frame a lit material needs. */
    private fun orthogonalise(axes: FloatArray, normal: FloatArray): FloatArray {
        val along = floatArrayOf(axes[3], axes[4], axes[5])
        val projection = dot(along, normal)
        val candidate = floatArrayOf(
            along[0] - normal[0] * projection,
            along[1] - normal[1] * projection,
            along[2] - normal[2] * projection
        )
        return unitOr(candidate, floatArrayOf(axes[3], axes[4], axes[5]))
    }

    private fun unitOr(value: FloatArray, fallback: FloatArray): FloatArray {
        val length = magnitude(value)
        return if (length > 1e-9f) {
            floatArrayOf(value[0] / length, value[1] / length, value[2] / length)
        } else {
            fallback
        }
    }

    /**
     * A ring's frame: the blend of the two helper binds that own its arc fraction, centred on the
     * solved path itself. A centre interpolated between the two binds would run along the chord and
     * put a corner at every station, and a tube of this radius folds at a corner rather than bending.
     */
    private fun ringFrame(ring: Int, binds: HelperBinds, stations: Array<Frame>, path: Path): Frame {
        val u = ring.toFloat() / (RING_COUNT - 1)
        val owner = ownerAt(binds.stations, u)
        val first = stations[owner.first]
        val second = stations[owner.second]
        val axes = if (owner.secondWeight <= 0f) first.axes
        else if (owner.secondWeight >= 1f) second.axes
        else slerpAxes(first.axes, second.axes, owner.secondWeight)
        return Frame(path.at(u), pathAlignedAxes(axes, path, u))
    }

    /**
     * The helper's authored cross-section, turned onto the path's own direction.
     *
     * A station's basis was measured on the body the manifest was cut from. When a body binds in a
     * different stance — the monk's arms stand 41 degrees abducted — the path leaves the station's own
     * direction, and a ring built in the station's plane would be a stack of coins skewed across the
     * arm: a flat ribbon at the surface instead of a belly around it. The roll (which axis is the
     * flattened one) is the authored part and is kept; only the along-path row moves.
     */
    private fun pathAlignedAxes(axes: FloatArray, path: Path, u: Float): FloatArray {
        val span = 0.5f / (RING_COUNT - 1)
        val before = path.at(maxOf(u - span, 0f))
        val after = path.at(minOf(u + span, 1f))
        var tx = after[0] - before[0]
        var ty = after[1] - before[1]
        var tz = after[2] - before[2]
        var length = sqrt(tx * tx + ty * ty + tz * tz)
        if (!(length > 1e-9f)) return axes
        tx /= length; ty /= length; tz /= length

        var ax = axes[0]; var ay = axes[1]; var az = axes[2]
        val along = ax * tx + ay * ty + az * tz
        ax -= tx * along; ay -= ty * along; az -= tz * along
        length = sqrt(ax * ax + ay * ay + az * az)
        if (!(length > 1e-6f)) {
            // The authored major axis ran down the path itself; take the other radial row instead.
            ax = axes[6]; ay = axes[7]; az = axes[8]
            val second = ax * tx + ay * ty + az * tz
            ax -= tx * second; ay -= ty * second; az -= tz * second
            length = sqrt(ax * ax + ay * ay + az * az)
            if (!(length > 1e-6f)) {
                // Both authored rows are along the path: pick any determinate perpendicular.
                ax = 1f; ay = 0f; az = 0f
                if (abs(tx) > 0.9f) { ax = 0f; ay = 1f }
                val projected = ax * tx + ay * ty + az * tz
                ax -= tx * projected; ay -= ty * projected; az -= tz * projected
                length = sqrt(ax * ax + ay * ay + az * az)
                if (!(length > 1e-6f)) return axes
            }
        }
        ax /= length; ay /= length; az /= length
        // Right-handed rows: row0 x row1 = row2, the same convention the authored basis has.
        val bx = ay * tz - az * ty
        val by = az * tx - ax * tz
        val bz = ax * ty - ay * tx
        return floatArrayOf(ax, ay, az, tx, ty, tz, bx, by, bz)
    }

    /** One head's rest path, sampled by arc fraction into the rig's asset metres. */
    private class Path(private val points: FloatArray, private val total: Double, private val cumulative: DoubleArray) {

        val count: Int get() = cumulative.size

        fun at(u: Float): FloatArray {
            val target = total * u.toDouble()
            var segment = 0
            while (segment < count - 2 && cumulative[segment + 1] < target) segment++
            val span = cumulative[segment + 1] - cumulative[segment]
            val blend = if (span > 0.0) ((target - cumulative[segment]) / span).coerceIn(0.0, 1.0) else 0.0
            return FloatArray(3) { component ->
                val from = points[(segment * 3 + component)]
                val to = points[((segment + 1) * 3 + component)]
                from + (to - from) * blend.toFloat()
            }
        }
    }

    /** A point in asset metres and its three axes, rows `x`, `y` (the path direction), `z`. */
    private class Frame(val point: FloatArray, val axes: FloatArray)

    /** The pair of helpers a station-to-station length belongs to, and the blend between them. */
    private class Owner(val first: Int, val firstWeight: Float, val second: Int, val secondWeight: Float)

    private fun ownerAt(stations: FloatArray, u: Float): Owner {
        val last = stations.size - 1
        if (u <= stations[0]) return Owner(0, 1f, 0, 0f)
        if (u >= stations[last]) return Owner(last, 1f, last, 0f)
        for (index in 0 until last) {
            if (u <= stations[index + 1]) {
                val span = stations[index + 1] - stations[index]
                val t = if (span > 0f) ((u - stations[index]) / span).coerceIn(0f, 1f) else 0f
                return Owner(index, 1f - t, index + 1, t)
            }
        }
        return Owner(last, 1f, last, 0f)
    }

    /** Two frames blended on the shortest arc; a plain lerp of the axes can swing them the wrong way. */
    private fun slerpAxes(from: FloatArray, to: FloatArray, t: Float): FloatArray {
        val a = quaternion(from)
        val b = quaternion(to)
        var bx = b[0]
        var by = b[1]
        var bz = b[2]
        var bw = b[3]
        var dot = a[0] * bx + a[1] * by + a[2] * bz + a[3] * bw
        if (dot < 0f) {
            // The same rotation with the opposite sign is the shorter way round.
            bx = -bx; by = -by; bz = -bz; bw = -bw
            dot = -dot
        }
        val blended = if (dot > 0.9995f) {
            floatArrayOf(
                a[0] + (bx - a[0]) * t, a[1] + (by - a[1]) * t,
                a[2] + (bz - a[2]) * t, a[3] + (bw - a[3]) * t
            )
        } else {
            val angle = Math.acos(dot.toDouble())
            val sinAngle = sin(angle).toFloat()
            val wa = (sin((1.0 - t) * angle) / sinAngle).toFloat()
            val wb = (sin(t * angle) / sinAngle).toFloat()
            floatArrayOf(
                a[0] * wa + bx * wb, a[1] * wa + by * wb,
                a[2] * wa + bz * wb, a[3] * wa + bw * wb
            )
        }
        // The blend is not a unit quaternion, and a ring built from a stretched triad has normals that
        // are not unit length: normalize before reading the axes out.
        val length = sqrt(blended[0] * blended[0] + blended[1] * blended[1] + blended[2] * blended[2] + blended[3] * blended[3])
        if (!(length > 0f)) return from
        for (entry in 0 until 4) blended[entry] /= length
        return axesOf(blended)
    }

    /** The quaternion of a rotation whose basis rows are the three axes, as `x, y, z, w`. */
    private fun quaternion(basis: FloatArray): FloatArray {
        // A basis row is an axis, so the matrix' column `c` is basis row `c`: M[r][c] = basis[c * 3 + r].
        val m00 = basis[0]; val m10 = basis[1]; val m20 = basis[2]
        val m01 = basis[3]; val m11 = basis[4]; val m21 = basis[5]
        val m02 = basis[6]; val m12 = basis[7]; val m22 = basis[8]
        val trace = m00 + m11 + m22
        return if (trace > 0f) {
            val s = sqrt(trace + 1f) * 2f
            floatArrayOf((m21 - m12) / s, (m02 - m20) / s, (m10 - m01) / s, 0.25f * s)
        } else if (m00 > m11 && m00 > m22) {
            val s = sqrt(1f + m00 - m11 - m22) * 2f
            floatArrayOf(0.25f * s, (m01 + m10) / s, (m02 + m20) / s, (m21 - m12) / s)
        } else if (m11 > m22) {
            val s = sqrt(1f + m11 - m00 - m22) * 2f
            floatArrayOf((m01 + m10) / s, 0.25f * s, (m12 + m21) / s, (m02 - m20) / s)
        } else {
            val s = sqrt(1f + m22 - m00 - m11) * 2f
            floatArrayOf((m02 + m20) / s, (m12 + m21) / s, 0.25f * s, (m10 - m01) / s)
        }
    }

    /** Back to basis rows: one row per axis of the rotation. */
    private fun axesOf(q: FloatArray): FloatArray {
        val x = q[0]
        val y = q[1]
        val z = q[2]
        val w = q[3]
        val xx = x * x
        val yy = y * y
        val zz = z * z
        val xy = x * y
        val xz = x * z
        val yz = y * z
        val wx = w * x
        val wy = w * y
        val wz = w * z
        return floatArrayOf(
            1f - 2f * (yy + zz), 2f * (xy + wz), 2f * (xz - wy),
            2f * (xy - wz), 1f - 2f * (xx + zz), 2f * (yz + wx),
            2f * (xz + wy), 2f * (yz - wx), 1f - 2f * (xx + yy)
        )
    }

    /** The GLB container: one buffer, one buffer view and one accessor per attribute, one skin. */
    private class Glb(
        private val binds: HelperBinds,
        private val body: GltfRig,
        private val sections: List<Section>
    ) {

        private val bin = Bin()
        private val views = ArrayList<View>()
        private val accessors = ArrayList<Accessor>()
        private val sectionAccessors = ArrayList<PrimitiveAccessors>()

        fun write(): ByteArray {
            for (section in sections) sectionAccessors += append(section)
            val inverseBinds = appendInverseBinds()
            return container(json(inverseBinds))
        }

        private fun append(section: Section): PrimitiveAccessors {
            val count = section.vertexCount
            val positions = section.positions.toFloatArray()
            val min = FloatArray(3) { Float.MAX_VALUE }
            val max = FloatArray(3) { -Float.MAX_VALUE }
            for (vertex in 0 until count) {
                for (component in 0..2) {
                    min[component] = minOf(min[component], positions[vertex * 3 + component])
                    max[component] = maxOf(max[component], positions[vertex * 3 + component])
                }
            }
            val position = addAccessor("VEC3", FLOAT, count, bin.floats(positions), ARRAY_BUFFER, min, max)
            val normal = addAccessor("VEC3", FLOAT, count, bin.floats(section.normals.toFloatArray()), ARRAY_BUFFER)
            val tangent = addAccessor("VEC4", FLOAT, count, bin.floats(section.tangents.toFloatArray()), ARRAY_BUFFER)
            val uv = addAccessor("VEC2", FLOAT, count, bin.floats(section.uvs.toFloatArray()), ARRAY_BUFFER)
            val colour = addAccessor(
                "VEC4", UNSIGNED_BYTE, count, bin.bytes(section.colours.toFloatArray()),
                ARRAY_BUFFER, normalized = true
            )
            val joints = addAccessor("VEC4", UNSIGNED_SHORT, count, bin.ushorts(section.joints.toIntArray()), ARRAY_BUFFER)
            val weights = addAccessor("VEC4", FLOAT, count, bin.floats(section.weights.toFloatArray()), ARRAY_BUFFER)
            val belly = addAccessor(
                "SCALAR", UNSIGNED_INT, section.bellyIndices.size,
                bin.uints(section.bellyIndices.toIntArray()), ELEMENT_ARRAY_BUFFER
            )
            val tendon = addAccessor(
                "SCALAR", UNSIGNED_INT, section.tendonIndices.size,
                bin.uints(section.tendonIndices.toIntArray()), ELEMENT_ARRAY_BUFFER
            )
            return PrimitiveAccessors(position, normal, tangent, uv, colour, joints, weights, belly, tendon)
        }

        private fun appendInverseBinds(): Int {
            val matrices = FloatArray(binds.palette * 16)
            for (index in 0 until binds.skinJoints) {
                // The rig's own range keeps the body's inverse binds, so a vertex weighted to a body
                // joint deforms with the body it sits on rather than with an identity.
                body.inverseBinds[index].copyInto(matrices, index * 16)
            }
            for (helper in 0 until binds.helperCount) {
                val scratch = FloatArray(16)
                binds.inverseBindInto(helper, scratch)
                scratch.copyInto(matrices, (binds.skinJoints + helper) * 16)
            }
            return addAccessor("MAT4", FLOAT, binds.palette, bin.floats(matrices), 0, null, null)
        }

        private fun addAccessor(
            type: String,
            componentType: Int,
            count: Int,
            bytes: ByteArray,
            target: Int,
            min: FloatArray? = null,
            max: FloatArray? = null,
            normalized: Boolean = false
        ): Int {
            bin.align()
            val offset = bin.size
            bin.write(bytes)
            views += View(offset, bytes.size, target)
            accessors += Accessor(type, componentType, count, views.size - 1, min, max, normalized)
            return accessors.size - 1
        }

        private fun json(inverseBindAccessor: Int): String {
            val text = StringBuilder(96 * 1024)
            text.append("{\n")
            text.append("\"asset\":{\"version\":\"2.0\",\"generator\":\"monk-anatomy-export\"},\n")
            text.append("\"scene\":0,\n")
            text.append("\"scenes\":[{\"name\":\"Muscles\",\"nodes\":[0]}],\n")

            text.append("\"nodes\":[")
            text.append("{\"name\":\"Muscles\",\"children\":[")
            val children = ArrayList<String>(binds.palette + sections.size)
            for (index in 1..binds.palette) children += index.toString()
            for (index in 0 until sections.size) children += (1 + binds.palette + index).toString()
            text.append(children.joinToString(","))
            text.append("]}")
            // The body's own joint names, in the order its skin uploads them, so a matrix read back from
            // this asset can be named against the rig the rest of the character uses.
            for (index in 0 until binds.skinJoints) {
                text.append(",{\"name\":\"").append(escape(body.nodes[body.jointNodes[index]].name)).append("\"}")
            }
            for (helper in 0 until binds.helperCount) {
                text.append(",{\"name\":\"").append(escape(helperName(helper))).append("\"}")
            }
            for ((index, section) in sections.withIndex()) {
                text.append(",{\"name\":\"").append(escape(section.name))
                text.append("\",\"mesh\":").append(index).append(",\"skin\":0}")
            }
            text.append("],\n")

            text.append("\"skins\":[{\"name\":\"MuscleHelpers\",\"skeleton\":0,\"joints\":[")
            text.append((1..binds.palette).joinToString(","))
            text.append("],\"inverseBindMatrices\":").append(inverseBindAccessor).append("}],\n")

            // Vertex colours carry the belly/tendon split, so both factors are white and the two
            // materials differ only in the response the surface gives light.
            text.append("\"materials\":[{\"name\":\"Muscle\",\"doubleSided\":false,")
            text.append("\"pbrMetallicRoughness\":{\"baseColorFactor\":[1.0,1.0,1.0,1.0],")
            text.append("\"metallicFactor\":0.0,\"roughnessFactor\":$MUSCLE_ROUGHNESS}},")
            text.append("{\"name\":\"Tendon\",\"doubleSided\":false,")
            text.append("\"pbrMetallicRoughness\":{\"baseColorFactor\":[1.0,1.0,1.0,1.0],")
            text.append("\"metallicFactor\":0.0,\"roughnessFactor\":$TENDON_ROUGHNESS}}],\n")

            text.append("\"meshes\":[")
            for ((index, section) in sections.withIndex()) {
                val primitive = sectionAccessors[index]
                text.append("{\"name\":\"").append(escape(section.name)).append("\",\"primitives\":[")
                appendPrimitive(text, primitive, primitive.bellyIndices, 0)
                if (section.tendonIndices.size > 0) {
                    text.append(',')
                    appendPrimitive(text, primitive, primitive.tendonIndices, 1)
                }
                text.append("]}")
                if (index != sections.lastIndex) text.append(',')
            }
            text.append("],\n")

            text.append("\"accessors\":[")
            for ((index, accessor) in accessors.withIndex()) {
                text.append("{\"bufferView\":").append(accessor.view)
                text.append(",\"componentType\":").append(accessor.componentType)
                text.append(",\"count\":").append(accessor.count)
                text.append(",\"type\":\"").append(accessor.type).append('"')
                if (accessor.normalized) text.append(",\"normalized\":true")
                accessor.min?.let { text.append(",\"min\":[").append(it.joinToString(",") { value -> number(value) }).append(']') }
                accessor.max?.let { text.append(",\"max\":[").append(it.joinToString(",") { value -> number(value) }).append(']') }
                text.append('}')
                if (index != accessors.lastIndex) text.append(',')
            }
            text.append("],\n")

            text.append("\"bufferViews\":[")
            for ((index, view) in views.withIndex()) {
                text.append("{\"buffer\":0,\"byteOffset\":").append(view.offset)
                text.append(",\"byteLength\":").append(view.length)
                if (view.target != 0) text.append(",\"target\":").append(view.target)
                text.append('}')
                if (index != views.lastIndex) text.append(',')
            }
            text.append("],\n")
            text.append("\"buffers\":[{\"byteLength\":").append(bin.size).append("}]\n")
            text.append("}\n")
            return text.toString()
        }

        private fun appendPrimitive(
            text: StringBuilder,
            primitive: PrimitiveAccessors,
            indices: Int,
            material: Int
        ) {
            text.append("{\"attributes\":{")
            text.append("\"POSITION\":").append(primitive.positions).append(",")
            text.append("\"NORMAL\":").append(primitive.normals).append(",")
            text.append("\"TANGENT\":").append(primitive.tangents).append(",")
            text.append("\"TEXCOORD_0\":").append(primitive.uv).append(",")
            text.append("\"COLOR_0\":").append(primitive.colours).append(",")
            text.append("\"JOINTS_0\":").append(primitive.joints).append(",")
            text.append("\"WEIGHTS_0\":").append(primitive.weights)
            text.append("},\"indices\":").append(indices)
            text.append(",\"material\":").append(material)
            text.append(",\"mode\":").append(MODE_TRIANGLES).append("}")
        }

        private fun helperName(helper: Int): String {
            val head = binds.binds[helper].head
            return "${head.muscleId}_${head.side.name}_${head.headIndex}_${helper % binds.stationCount}"
        }

        private fun container(json: String): ByteArray {
            val jsonBytes = json.toByteArray(Charsets.UTF_8)
            val jsonPadding = (4 - jsonBytes.size % 4) % 4
            bin.align()
            val binBytes = bin.toByteArray()
            val total = 12 + 8 + jsonBytes.size + jsonPadding + 8 + binBytes.size
            val buffer = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
            buffer.putInt(MAGIC)
            buffer.putInt(2)
            buffer.putInt(total)
            buffer.putInt(jsonBytes.size + jsonPadding)
            buffer.putInt(CHUNK_JSON)
            buffer.put(jsonBytes)
            repeat(jsonPadding) { buffer.put(' '.code.toByte()) }
            buffer.putInt(binBytes.size)
            buffer.putInt(CHUNK_BIN)
            buffer.put(binBytes)
            return buffer.array()
        }
    }

    private class PrimitiveAccessors(
        val positions: Int,
        val normals: Int,
        val tangents: Int,
        val uv: Int,
        val colours: Int,
        val joints: Int,
        val weights: Int,
        val bellyIndices: Int,
        val tendonIndices: Int
    )

    private class View(val offset: Int, val length: Int, val target: Int)

    private class Accessor(
        val type: String,
        val componentType: Int,
        val count: Int,
        val view: Int,
        val min: FloatArray?,
        val max: FloatArray?,
        val normalized: Boolean
    )

    private class Bin {
        private val out = ByteArrayOutputStream(512 * 1024)
        val size: Int get() = out.size()

        fun align() {
            while (out.size() % 4 != 0) out.write(0)
        }

        fun write(bytes: ByteArray) {
            out.write(bytes)
        }

        fun floats(values: FloatArray): ByteArray {
            val buffer = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            buffer.asFloatBuffer().put(values)
            return buffer.array()
        }

        fun bytes(values: FloatArray): ByteArray {
            val out = ByteArray(values.size)
            for (index in values.indices) {
                out[index] = (values[index].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
            }
            return out
        }

        fun uints(values: IntArray): ByteArray {
            val buffer = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            buffer.asIntBuffer().put(values)
            return buffer.array()
        }

        fun ushorts(values: IntArray): ByteArray {
            val buffer = ByteBuffer.allocate(values.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (value in values) {
                require(value in 0..0xFFFF) { "$value does not fit a joint index" }
                buffer.putShort(value.toShort())
            }
            return buffer.array()
        }

        fun toByteArray(): ByteArray = out.toByteArray()
    }

    private class Floats(capacity: Int = 1024) {
        private var data = FloatArray(capacity)
        var size: Int = 0
            private set

        fun add(value: Float) {
            if (size == data.size) data = data.copyOf(data.size * 2)
            data[size++] = value
        }

        fun toFloatArray(): FloatArray = data.copyOf(size)
    }

    private class Ints(capacity: Int = 1024) {
        private var data = IntArray(capacity)
        var size: Int = 0
            private set

        fun add(value: Int) {
            if (size == data.size) data = data.copyOf(data.size * 2)
            data[size++] = value
        }

        fun toIntArray(): IntArray = data.copyOf(size)
    }

    private fun subtract(a: FloatArray, b: FloatArray): FloatArray =
        floatArrayOf(a[0] - b[0], a[1] - b[1], a[2] - b[2])

    private fun cross(a: FloatArray, b: FloatArray): FloatArray = floatArrayOf(
        a[1] * b[2] - a[2] * b[1],
        a[2] * b[0] - a[0] * b[2],
        a[0] * b[1] - a[1] * b[0]
    )

    private fun dot(a: FloatArray, b: FloatArray): Float = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]

    private fun magnitude(v: FloatArray): Float = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])

    private fun distance(a: FloatArray, b: FloatArray): Float =
        magnitude(floatArrayOf(a[0] - b[0], a[1] - b[1], a[2] - b[2]))

    private fun average(points: Array<FloatArray>): FloatArray {
        val out = FloatArray(3)
        for (point in points) {
            for (component in 0 until 3) out[component] += point[component] / points.size
        }
        return out
    }

    private fun clamp01(value: Float): Float = min(1f, max(0f, value))

    private const val BELLY_RED = 0.62f
    private const val BELLY_GREEN = 0.20f
    private const val BELLY_BLUE = 0.24f
    private const val TENDON_RED = 0.84f
    private const val TENDON_GREEN = 0.80f
    private const val TENDON_BLUE = 0.72f

    /** The belly's response: matte, so the sculpted contour reads from its normals alone. */
    const val MUSCLE_ROUGHNESS = 0.62f

    /** The tendon's: tighter, so the pale ends catch a highlight the belly does not. */
    const val TENDON_ROUGHNESS = 0.28f

    private const val FLOAT = 5126
    private const val UNSIGNED_BYTE = 5121
    private const val UNSIGNED_SHORT = 5123
    private const val UNSIGNED_INT = 5125
    private const val MAGIC = 0x46546C67
    private const val CHUNK_JSON = 0x4E4F534A
    private const val CHUNK_BIN = 0x004E4942

    private fun number(value: Float): String = if (value == 0f) "0.0" else value.toString()

    private fun escape(value: String): String = value.replace("\\", "\\\\").replace("\"", "\\\"")
}
