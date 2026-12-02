package com.monkfitness.app.character

import kotlin.math.exp
import kotlin.math.sqrt

/**
 * One secondary-motion chain: bones the exercise pose does not aim, hanging from their parent and
 * settling under gravity, stiffness, drag and collisions.
 *
 * [bones] run root → tip. [restCurl] bends each joint by a constant about [curlAxis], which is how a
 * relaxed hand keeps a natural grip arc instead of a straight line of phalanges.
 */
class SpringChain(
    val name: String,
    val bones: List<String>,
    /** Pull toward the chain's own rest shape, per second. */
    val stiffness: Float = 40f,
    /** Velocity decay, per second. */
    val drag: Float = 4f,
    /** Gravity multiplier; 0 makes a chain weightless (a sash pinned at both ends). */
    val gravityScale: Float = 1f,
    /** Constant bend per joint, radians, about [curlAxis]. */
    val restCurl: Float = 0f,
    /** Parent-frame axis the rest curl bends about; unused when [restCurl] is zero. */
    val curlAxis: FloatArray = FloatArray(3),
    /** Collision radius of the chain itself, metres. */
    val radius: Float = 0.004f
)

/**
 * Damped spring-pendulum secondary motion over rig bones: hair tails, sleeves, sashes and hems ride
 * gravity and the root's acceleration and are pushed out of the body's collision capsules.
 *
 * Every buffer is sized at construction, so [step] allocates nothing; a rig that declares no chains is
 * never given a solver, which is what keeps the feature free when it is unused.
 */
class SpringBoneSolver(
    private val rig: GltfRig,
    private val chains: List<SpringChain>,
    private val gravity: Float = 9.81f
) {

    /** What the last step did; the gates and the device readout read these, not the positions. */
    class Report {
        var steps: Long = 0
        var moved: Int = 0
        var capsuleCorrections: Int = 0
        var maxDisplacementMetres: Float = 0f
        var resets: Int = 0
    }

    val report = Report()

    val isEmpty: Boolean get() = chains.isEmpty()
    val chainCount: Int get() = chains.size

    private val particleCount: Int
    private val node: IntArray
    private val parentNode: IntArray
    private val chainStart: IntArray
    private val chainParticles: IntArray
    private val localOffset: FloatArray
    private val restLength: FloatArray
    private val position: FloatArray
    private val previous: FloatArray
    private val target: FloatArray
    private val anchorPrev: FloatArray
    private val anchorPrev2: FloatArray
    private val started: BooleanArray

    private val quat = FloatArray(4)
    private val parentQuat = FloatArray(4)
    private val scratch = FloatArray(3)
    private val restFlat = FloatArray(4)

    private var lastStepNanos: Long = 0L

    init {
        var particles = 0
        for (c in chains.indices) {
            val chain = chains[c]
            require(chain.bones.isNotEmpty()) { "spring chain ${chain.name} is empty" }
            for (k in chain.bones.indices) {
                val index = rig.nodeByName(chain.bones[k])
                    ?: error("spring chain ${chain.name} names unknown bone ${chain.bones[k]}")
                if (k > 0) {
                    require(rig.nodes[index].parent == rig.nodeByName(chain.bones[k - 1])) {
                        "spring chain ${chain.name} is not a parent-child run at ${chain.bones[k]}"
                    }
                }
                particles++
            }
        }
        particleCount = particles
        node = IntArray(particles)
        parentNode = IntArray(particles)
        chainStart = IntArray(chains.size)
        chainParticles = IntArray(chains.size)
        localOffset = FloatArray(particles * 3)
        restLength = FloatArray(particles)
        position = FloatArray(particles * 3)
        previous = FloatArray(particles * 3)
        target = FloatArray(particles * 3)
        anchorPrev = FloatArray(chains.size * 3)
        anchorPrev2 = FloatArray(chains.size * 3)
        started = BooleanArray(chains.size)

        val restRotations = rig.restWorldRotations()
        val restPositions = rig.restWorldTranslations()
        var slot = 0
        for (c in chains.indices) {
            val chain = chains[c]
            chainStart[c] = slot
            chainParticles[c] = chain.bones.size
            for (k in chain.bones.indices) {
                val index = rig.nodeByName(chain.bones[k])!!
                val parent = rig.nodes[index].parent
                node[slot] = index
                parentNode[slot] = parent
                // Authored in the parent's own frame, so a chain follows a hand that turns instead of
                // shearing its segments apart.
                val dx = restPositions[index][0] - restPositions[parent][0]
                val dy = restPositions[index][1] - restPositions[parent][1]
                val dz = restPositions[index][2] - restPositions[parent][2]
                val r = restRotations[parent]
                restFlat[0] = r.x; restFlat[1] = r.y; restFlat[2] = r.z; restFlat[3] = r.w
                RigQuatMath.conjugate(quat, 0, restFlat, 0)
                RigQuatMath.rotateVector(scratch, 0, quat, 0, dx, dy, dz)
                var lx = scratch[0]
                var ly = scratch[1]
                var lz = scratch[2]
                if (chain.restCurl != 0f && k > 0) {
                    // Each joint keeps every bend before it, so the chain is one smooth arc.
                    RigQuatMath.fromAxisAngle(
                        quat, 0, chain.curlAxis[0], chain.curlAxis[1], chain.curlAxis[2],
                        chain.restCurl * k
                    )
                    RigQuatMath.rotateVector(scratch, 0, quat, 0, lx, ly, lz)
                    lx = scratch[0]; ly = scratch[1]; lz = scratch[2]
                }
                localOffset[slot * 3] = lx
                localOffset[slot * 3 + 1] = ly
                localOffset[slot * 3 + 2] = lz
                restLength[slot] = sqrt(lx * lx + ly * ly + lz * lz)
                slot++
            }
        }
    }

    /**
     * Advances the chains by the caller's clock and writes the moved bones back.
     * Returns the number of particles that moved.
     */
    fun advance(
        nowNanos: Long,
        worldRotations: FloatArray,
        worldPositions: Array<FloatArray>,
        capsuleSegments: FloatArray
    ): Int {
        if (isEmpty) return 0
        val dt = if (lastStepNanos == 0L) MIN_DT else (nowNanos - lastStepNanos) * 1e-9f
        lastStepNanos = nowNanos
        return step(dt, worldRotations, worldPositions, capsuleSegments)
    }

    /**
     * One dynamics step. A non-finite or non-positive [dtSeconds] leaves the chains untouched rather
     * than poisoning them, and every value is clamped before it reaches a skin matrix.
     */
    fun step(
        dtSeconds: Float,
        worldRotations: FloatArray,
        worldPositions: Array<FloatArray>,
        capsuleSegments: FloatArray
    ): Int {
        if (isEmpty) return 0
        if (!dtSeconds.isFinite() || dtSeconds <= 0f) return 0
        val dt = dtSeconds.coerceIn(MIN_DT, MAX_DT)
        report.steps++
        report.moved = 0
        report.capsuleCorrections = 0
        report.maxDisplacementMetres = 0f
        report.resets = 0
        var moved = 0

        for (c in chains.indices) {
            val chain = chains[c]
            val start = chainStart[c]
            val count = chainParticles[c]
            val anchor = parentNode[start]
            if (anchor < 0) continue
            val anchorPosition = worldPositions[anchor]

            // The root's acceleration, so the chain lags behind a body that lunges instead of
            // travelling rigidly with it. Second difference, capped: a hitch is not an impact.
            var ax = 0f
            var ay = 0f
            var az = 0f
            if (started[c]) {
                val dt2 = dt * dt
                ax = ((anchorPosition[0] - anchorPrev[c * 3]) -
                    (anchorPrev[c * 3] - anchorPrev2[c * 3])) / dt2
                ay = ((anchorPosition[1] - anchorPrev[c * 3 + 1]) -
                    (anchorPrev[c * 3 + 1] - anchorPrev2[c * 3 + 1])) / dt2
                az = ((anchorPosition[2] - anchorPrev[c * 3 + 2]) -
                    (anchorPrev[c * 3 + 2] - anchorPrev2[c * 3 + 2])) / dt2
                ax = ax.coerceIn(-MAX_ACCEL, MAX_ACCEL)
                ay = ay.coerceIn(-MAX_ACCEL, MAX_ACCEL)
                az = az.coerceIn(-MAX_ACCEL, MAX_ACCEL)
            }
            anchorPrev2[c * 3] = anchorPrev[c * 3]
            anchorPrev2[c * 3 + 1] = anchorPrev[c * 3 + 1]
            anchorPrev2[c * 3 + 2] = anchorPrev[c * 3 + 2]
            anchorPrev[c * 3] = anchorPosition[0]
            anchorPrev[c * 3 + 1] = anchorPosition[1]
            anchorPrev[c * 3 + 2] = anchorPosition[2]

            val damping = exp(-chain.drag * dt)
            val pull = 1f - exp(-chain.stiffness * dt)

            for (k in 0 until count) {
                val i = start + k
                // Target: the parent's own simulated position plus this segment's rest offset, so a
                // chain hangs from the particle it is attached to rather than from an independent
                // rest line that gravity would pull apart.
                val baseX = if (k == 0) anchorPosition[0] else position[(i - 1) * 3]
                val baseY = if (k == 0) anchorPosition[1] else position[(i - 1) * 3 + 1]
                val baseZ = if (k == 0) anchorPosition[2] else position[(i - 1) * 3 + 2]
                val frame = if (k == 0) anchor else node[i - 1]
                RigQuatMath.copy(parentQuat, 0, worldRotations, frame * 4)
                RigQuatMath.rotateVector(
                    scratch, 0, parentQuat, 0,
                    localOffset[i * 3], localOffset[i * 3 + 1], localOffset[i * 3 + 2]
                )
                val targetX = baseX + scratch[0]
                val targetY = baseY + scratch[1]
                val targetZ = baseZ + scratch[2]
                target[i * 3] = targetX
                target[i * 3 + 1] = targetY
                target[i * 3 + 2] = targetZ

                if (!started[c]) {
                    position[i * 3] = targetX
                    position[i * 3 + 1] = targetY
                    position[i * 3 + 2] = targetZ
                    previous[i * 3] = targetX
                    previous[i * 3 + 1] = targetY
                    previous[i * 3 + 2] = targetZ
                }

                var vx = (position[i * 3] - previous[i * 3]) * damping
                var vy = (position[i * 3 + 1] - previous[i * 3 + 1]) * damping
                var vz = (position[i * 3 + 2] - previous[i * 3 + 2]) * damping
                if (!vx.isFinite() || !vy.isFinite() || !vz.isFinite()) {
                    vx = 0f; vy = 0f; vz = 0f
                }
                val speed = sqrt(vx * vx + vy * vy + vz * vz)
                if (speed > MAX_SPEED) {
                    val scale = MAX_SPEED / speed
                    vx *= scale; vy *= scale; vz *= scale
                }
                previous[i * 3] = position[i * 3]
                previous[i * 3 + 1] = position[i * 3 + 1]
                previous[i * 3 + 2] = position[i * 3 + 2]

                var nx = position[i * 3] + vx + ax * INERTIA * dt * dt
                var ny = position[i * 3 + 1] + vy +
                    (ay * INERTIA - gravity * chain.gravityScale) * dt * dt
                var nz = position[i * 3 + 2] + vz + az * INERTIA * dt * dt
                nx += (targetX - nx) * pull
                ny += (targetY - ny) * pull
                nz += (targetZ - nz) * pull

                if (!nx.isFinite() || !ny.isFinite() || !nz.isFinite()) {
                    nx = targetX; ny = targetY; nz = targetZ
                    previous[i * 3] = targetX
                    previous[i * 3 + 1] = targetY
                    previous[i * 3 + 2] = targetZ
                    report.resets++
                }
                // A chain that runs away is a caller clock bug, not a physical event.
                val ox = nx - targetX
                val oy = ny - targetY
                val oz = nz - targetZ
                val offset = sqrt(ox * ox + oy * oy + oz * oz)
                if (offset > MAX_ESCAPE) {
                    val scale = MAX_ESCAPE / offset
                    nx = targetX + ox * scale
                    ny = targetY + oy * scale
                    nz = targetZ + oz * scale
                }
                position[i * 3] = nx
                position[i * 3 + 1] = ny
                position[i * 3 + 2] = nz
                if (k > 0) enforceLength(i, i - 1)
                if (offset > report.maxDisplacementMetres) report.maxDisplacementMetres = offset
                moved++
            }
            started[c] = true
        }

        if (moved > 0) {
            projectCapsules(capsuleSegments)
            writeBack(worldRotations, worldPositions)
        }
        report.moved = moved
        return moved
    }

    /** Inextensible segment: a spring bone stretches by millimetres, never by its own length. */
    private fun enforceLength(child: Int, parent: Int) {
        val dx = position[child * 3] - position[parent * 3]
        val dy = position[child * 3 + 1] - position[parent * 3 + 1]
        val dz = position[child * 3 + 2] - position[parent * 3 + 2]
        val length = sqrt(dx * dx + dy * dy + dz * dz)
        val limit = restLength[child] * 1.02f
        if (!(length > 1e-6f) || length <= limit) return
        val scale = limit / length
        position[child * 3] = position[parent * 3] + dx * scale
        position[child * 3 + 1] = position[parent * 3 + 1] + dy * scale
        position[child * 3 + 2] = position[parent * 3 + 2] + dz * scale
    }

    private fun projectCapsules(capsules: FloatArray) {
        if (capsules.size < CAPSULE_STRIDE) return
        val count = capsules.size / CAPSULE_STRIDE
        for (c in chains.indices) {
            val chain = chains[c]
            val start = chainStart[c]
            val particles = chainParticles[c]
            for (k in 0 until particles) {
                val i = start + k
                for (cap in 0 until count) {
                    val o = cap * CAPSULE_STRIDE
                    val ax = capsules[o]
                    val ay = capsules[o + 1]
                    val az = capsules[o + 2]
                    val bx = capsules[o + 3] - ax
                    val by = capsules[o + 4] - ay
                    val bz = capsules[o + 5] - az
                    val required = capsules[o + 6] + chain.radius
                    val px = position[i * 3] - ax
                    val py = position[i * 3 + 1] - ay
                    val pz = position[i * 3 + 2] - az
                    val len2 = bx * bx + by * by + bz * bz
                    var t = if (len2 > 1e-12f) (px * bx + py * by + pz * bz) / len2 else 0f
                    t = t.coerceIn(0f, 1f)
                    val cx = ax + bx * t
                    val cy = ay + by * t
                    val cz = az + bz * t
                    var dx = position[i * 3] - cx
                    var dy = position[i * 3 + 1] - cy
                    var dz = position[i * 3 + 2] - cz
                    val distance = sqrt(dx * dx + dy * dy + dz * dz)
                    if (!(distance < required)) continue
                    report.capsuleCorrections++
                    if (distance > 1e-6f) {
                        dx /= distance; dy /= distance; dz /= distance
                    } else {
                        // Exactly on the axis: step out along a fixed direction, deterministically.
                        dx = 1f; dy = 0f; dz = 0f
                    }
                    position[i * 3] = cx + dx * required
                    position[i * 3 + 1] = cy + dy * required
                    position[i * 3 + 2] = cz + dz * required
                }
                if (k > 0) enforceLength(i, i - 1)
            }
        }
    }

    /**
     * Deepest overlap between any particle and any capsule after the last step, metres; zero when
     * everything clears. The gate reads this rather than trusting the projection's own bookkeeping.
     */
    fun worstPenetration(capsules: FloatArray): Float {
        if (capsules.size < CAPSULE_STRIDE || particleCount == 0) return 0f
        val count = capsules.size / CAPSULE_STRIDE
        var worst = 0f
        for (c in chains.indices) {
            val chain = chains[c]
            val start = chainStart[c]
            val particles = chainParticles[c]
            for (k in 0 until particles) {
                val i = start + k
                for (cap in 0 until count) {
                    val o = cap * CAPSULE_STRIDE
                    val ax = capsules[o]
                    val ay = capsules[o + 1]
                    val az = capsules[o + 2]
                    val bx = capsules[o + 3] - ax
                    val by = capsules[o + 4] - ay
                    val bz = capsules[o + 5] - az
                    val len2 = bx * bx + by * by + bz * bz
                    var t = if (len2 > 1e-12f) {
                        ((position[i * 3] - ax) * bx + (position[i * 3 + 1] - ay) * by +
                            (position[i * 3 + 2] - az) * bz) / len2
                    } else {
                        0f
                    }
                    t = t.coerceIn(0f, 1f)
                    val dx = position[i * 3] - (ax + bx * t)
                    val dy = position[i * 3 + 1] - (ay + by * t)
                    val dz = position[i * 3 + 2] - (az + bz * t)
                    val depth = capsules[o + 6] + chain.radius - sqrt(dx * dx + dy * dy + dz * dz)
                    if (depth > worst) worst = depth
                }
            }
        }
        return worst
    }

    private fun writeBack(worldRotations: FloatArray, worldPositions: Array<FloatArray>) {
        for (c in chains.indices) {
            val start = chainStart[c]
            val count = chainParticles[c]
            for (k in 0 until count) {
                val i = start + k
                val parent = parentNode[i]
                val p = worldPositions[node[i]]
                p[0] = position[i * 3]
                p[1] = position[i * 3 + 1]
                p[2] = position[i * 3 + 2]
                val fromX = if (k == 0) worldPositions[parent][0] else position[(i - 1) * 3]
                val fromY = if (k == 0) worldPositions[parent][1] else position[(i - 1) * 3 + 1]
                val fromZ = if (k == 0) worldPositions[parent][2] else position[(i - 1) * 3 + 2]
                var dirX = position[i * 3] - fromX
                var dirY = position[i * 3 + 1] - fromY
                var dirZ = position[i * 3 + 2] - fromZ
                val length = sqrt(dirX * dirX + dirY * dirY + dirZ * dirZ)
                if (!(length > 1e-6f) || !length.isFinite()) {
                    // A collapsed segment has no direction; keep the parent's frame.
                    RigQuatMath.copy(worldRotations, node[i] * 4, worldRotations, parent * 4)
                    continue
                }
                dirX /= length; dirY /= length; dirZ /= length
                // Bind direction in the parent's frame, so an inherited roll is preserved.
                RigQuatMath.copy(parentQuat, 0, worldRotations, parent * 4)
                val bindX = localOffset[i * 3] / restLength[i]
                val bindY = localOffset[i * 3 + 1] / restLength[i]
                val bindZ = localOffset[i * 3 + 2] / restLength[i]
                RigQuatMath.conjugate(quat, 0, parentQuat, 0)
                RigQuatMath.rotateVector(scratch, 0, quat, 0, dirX, dirY, dirZ)
                shortestArc(scratch[0], scratch[1], scratch[2], bindX, bindY, bindZ)
                RigQuatMath.multiply(quat, 0, parentQuat, 0, quat, 0)
                RigQuatMath.normalize(quat, 0)
                RigQuatMath.copy(worldRotations, node[i] * 4, quat, 0)
            }
        }
    }

    /** Rotates [from] onto [to] by the short arc; writes a unit quaternion into [quat]. */
    private fun shortestArc(fx: Float, fy: Float, fz: Float, tx: Float, ty: Float, tz: Float) {
        val dot = (fx * tx + fy * ty + fz * tz).coerceIn(-1f, 1f)
        if (dot > 1f - 1e-6f) {
            RigQuatMath.identity(quat, 0)
            return
        }
        if (dot < -1f + 1e-6f) {
            // Antiparallel: any perpendicular works, so pick the axis least aligned with `from`.
            var ax = 1f; var ay = 0f; var az = 0f
            if (kotlin.math.abs(fx) > 0.9f) { ax = 0f; ay = 1f }
            val cx = fy * az - fz * ay
            val cy = fz * ax - fx * az
            val cz = fx * ay - fy * ax
            val len = sqrt(cx * cx + cy * cy + cz * cz)
            if (len < 1e-6f || !len.isFinite()) {
                RigQuatMath.identity(quat, 0)
            } else {
                quat[0] = cx / len; quat[1] = cy / len; quat[2] = cz / len; quat[3] = 0f
            }
            return
        }
        quat[0] = fy * tz - fz * ty
        quat[1] = fz * tx - fx * tz
        quat[2] = fx * ty - fy * tx
        quat[3] = 1f + dot
        RigQuatMath.normalize(quat, 0)
    }

    /** Forgets the last frame, so the next step seeds the chains at their rest shape. */
    fun reset() {
        lastStepNanos = 0L
        report.steps = 0L
        for (c in started.indices) started[c] = false
    }

    companion object {
        /** Floats per capsule in the spring pass: `[ax, ay, az, bx, by, bz, radius]`. */
        const val CAPSULE_STRIDE = 7

        /** Below this a step is a duplicate clock read, not a frame. */
        const val MIN_DT = 1f / 240f

        /** Above this the frame was a hitch; simulating it as one step keeps the springs stable. */
        const val MAX_DT = 1f / 30f

        /** A chain that moves faster than this is a numerical runaway, not cloth. */
        const val MAX_SPEED = 3f

        /** How far a particle may sit from its rest target before it is pulled back, metres. */
        const val MAX_ESCAPE = 0.35f

        /** Root acceleration above this is a teleport, not a movement. */
        const val MAX_ACCEL = 80f

        /** Share of the root's acceleration the chain feels: 1 would be rigid, 0 weightless. */
        const val INERTIA = 0.65f
    }
}
