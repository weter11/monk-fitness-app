"""Draft the Lai-Shan (来衫) pattern as flat panels plus the seams that join them.

A pattern is drafted in *parameter space*: every panel is a quad grid over (u, v), where u runs
across the cloth and v runs up it. That parameter is written to the mesh's UV layer, so after the
Subdivision modifier runs the boundary vertices still carry an exact u or v of 0 or 1, and a seam can
pair two edges by rank without guessing which vertex met which.

Nothing here knows about Blender or the simulation. The panels are placed on the body's *measured*
sections (an initial condition, like pinning paper on a mannequin); every fold in the finished
garment comes from the cloth solve, not from these coordinates.

Sides and spans, so the seam table reads unambiguously:

    left   u = 0, param rises with v      right  u = 1, param rises with v
    bottom v = 0, param rises with u      top    v = 1, param rises with u

A seam may narrow both edges with ``a_span`` / ``b_span`` (fractions of the edge) and may reverse the
second edge, which is what lets one armhole be one loop around the sleeve and two runs along the body.
"""

import math

import numpy as np


def smoothstep(edge0, edge1, x):
    t = np.clip((np.asarray(x, dtype=float) - edge0) / (edge1 - edge0), 0.0, 1.0)
    return t * t * (3.0 - 2.0 * t)


class Section:
    """A measured cross-section family: a centre line plus per-axis half extents.

    ``ax`` is the lateral half width; ``ay_front``/``ay_back`` are the depths to the -y and +y
    surfaces. The torso is not symmetric front to back, and a single depth buries the chest.
    """

    def __init__(self, z, cx, cy, ax, ay_front, ay_back):
        self.z = np.asarray(z, float)
        self.cx = np.asarray(cx, float)
        self.cy = np.asarray(cy, float)
        self.ax = np.asarray(ax, float)
        self.ay_front = np.asarray(ay_front, float)
        self.ay_back = np.asarray(ay_back, float)

    def at(self, z):
        return tuple(float(np.interp(z, self.z, values))
                     for values in (self.cx, self.cy, self.ax, self.ay_front, self.ay_back))

    def point(self, z, theta, ease=0.0, lateral=1.0, cap=None):
        """A point on the section at angle ``theta``; theta = 0 faces -y, rises toward +x."""
        cx, cy, ax, ay_f, ay_b = self.at(z)
        cos = math.cos(theta)
        ay = ay_f if cos >= 0.0 else ay_b
        ax, ay = ax + ease, ay + ease
        if cap is not None:
            ax, ay = min(ax, cap), min(ay, cap)
        return (cx + ax * lateral * math.sin(theta), cy - ay * cos, z)


class Panel:
    """A quad grid of (v, u) vertices with pattern-space UVs."""

    def __init__(self, name, grid, uv=None):
        grid = np.asarray(grid, float)
        self.name = name
        self.nv = grid.shape[0] - 1
        self.nu = grid.shape[1] - 1
        self.grid = grid
        if uv is None:
            v = np.linspace(0.0, 1.0, self.nv + 1)[:, None]
            u = np.linspace(0.0, 1.0, self.nu + 1)[None, :]
            uv = np.stack(np.broadcast_arrays(u, v), axis=-1)
        self.uv = np.asarray(uv, float)

    @property
    def vertices(self):
        return self.grid.reshape(-1, 3)

    @property
    def texcoords(self):
        return self.uv.reshape(-1, 2)

    @property
    def faces(self):
        faces = []
        for j in range(self.nv):
            for i in range(self.nu):
                a = j * (self.nu + 1) + i
                faces.append((a, a + 1, a + self.nu + 2, a + self.nu + 1))
        return faces

    def edge_count(self, side):
        return {"left": self.nv + 1, "right": self.nv + 1,
                "bottom": self.nu + 1, "top": self.nu + 1}[side]


class Seam:
    """Two boundary runs that must be pulled together, and the axis they are ranked along."""

    def __init__(self, a, a_edge, b, b_edge, a_span=(0.0, 1.0), b_span=(0.0, 1.0),
                 b_reverse=False, label=""):
        self.a, self.a_edge = a, a_edge
        self.b, self.b_edge = b, b_edge
        self.a_span, self.b_span = a_span, b_span
        self.b_reverse = b_reverse
        self.label = label or f"{a.name}.{a_edge}->{b.name}.{b_edge}"

    def sides(self):
        return (self.a, self.a_edge, self.a_span, False), (self.b, self.b_edge, self.b_span,
                                                          self.b_reverse)


def loop_panel(name, section, zs, theta_of, nu, ease_of=None, lateral=1.0, cap=None):
    """A panel swept over measured sections, with theta a function of (v, t)."""
    zs = np.asarray(zs, float)
    nv = len(zs) - 1
    grid = np.zeros((nv + 1, nu + 1, 3))
    v = np.linspace(0.0, 1.0, nv + 1)
    for j, z in enumerate(zs):
        ease = 0.0 if ease_of is None else float(ease_of(v[j]))
        for i in range(nu + 1):
            grid[j, i] = section.point(float(z), theta_of(float(v[j]), i / nu), ease, lateral,
                                       cap)
    return Panel(name, grid)


def shoulder_panel(name, section, z_hem, z_neck, z_shoulder, rows, theta_of, nu,
                   ease_hem=0.0, ease_top=0.0, neck_cap=0.072, surface=None, top_blend=0.90):
    """A body panel that follows the torso and converges to the neck/shoulder edge at the top.

    The panel is drafted on the measured sections so it clears the chest by its ease, and only the
    last stretch of its height is pulled onto the neck-to-shoulder curve. A straight ruled surface
    from hem to neckline cuts through the sternum; a pure section loft rings the neck and leaves the
    shoulders bare. The garment needs both: contour below, yoke above.
    """
    grid = np.zeros((rows + 1, nu + 1, 3))
    for i in range(nu + 1):
        t = i / nu
        theta_top = theta_of(1.0, t)
        lift = math.sin(theta_top) ** 2
        neck = np.array(section.point(z_neck, theta_top, 0.0, 1.0, neck_cap))
        shoulder = np.array(section.point(z_shoulder, theta_top, ease_top))
        top = neck * (1.0 - lift) + shoulder * lift
        if surface is not None:
            top = surface(top, max(ease_top * 0.45, 0.012))
        for j in range(rows + 1):
            v = j / rows
            theta = theta_of(v, t)
            z = z_hem + (top[2] - z_hem) * v
            ease = ease_hem + (ease_top - ease_hem) * v
            body = np.array(section.point(z, theta, ease))
            w = float(smoothstep(top_blend, 1.0, v))
            grid[j, i] = body * (1.0 - w) + top * w
    return Panel(name, grid)


def grid_panel(name, corners, nu, nv):
    """A bilinear patch from four corners: bottom-left, bottom-right, top-right, top-left."""
    bl, br, tr, tl = (np.asarray(c, float) for c in corners)
    grid = np.zeros((nv + 1, nu + 1, 3))
    for j in range(nv + 1):
        t = j / nv
        left = bl * (1 - t) + tl * t
        right = br * (1 - t) + tr * t
        for i in range(nu + 1):
            grid[j, i] = left * (1 - i / nu) + right * (i / nu)
    return Panel(name, grid)


# --------------------------------------------------------------------------- the garment

class Laishan:
    """The drafted tunic, trousers, wraps and sash, with the seam table that joins them.

    The tunic is five panels: a back, two front halves whose inner edges meet in a diagonal wrap,
    and two sleeves. Sewing closes the side seams, the shoulder seams, both armholes and both
    underarm seams; the diagonal neck edges stay free, which is what a cross-collar is.
    """

    def __init__(self, torso, arm_l, arm_r, leg_l, leg_r, params=None, surface=None):
        p = dict(
            z_hem=0.700, z_neck=1.470, z_armpit=1.265, z_shoulder=1.405,
            z_cuff=1.045, z_waist=1.020, z_trouser_top=0.950, z_ankle=0.150,
            rows_body=26, rows_sleeve=16, rows_leg=20,
            ease_hem=0.075, ease_waist=0.045, ease_chest=0.030,
            sleeve_top=0.052, sleeve_cuff=0.118, sleeve_half_top=math.radians(85.0),
            sleeve_half_cuff=math.radians(168.0),
            trouser_ease=0.055, trouser_flare=0.010, trouser_cap=0.120,
            wrap_top=0.292, wrap_bottom=0.105, wrap_ease=0.048,
            sash_bottom=0.952, sash_top=1.078, sash_ease=0.010,
            lapel_neck=0.34, lapel_hem=-1.15,
        )
        if params:
            p.update(params)
        self.p = p
        self.torso, self.arm_l, self.arm_r, self.leg_l, self.leg_r = torso, arm_l, arm_r, leg_l, leg_r
        self.surface = surface
        # The armhole is a whole number of rows: the sleeve's top arc is given exactly as many
        # vertices as the body edge it meets, so no seam is paired across unequal runs.
        row_arm = min(p["rows_body"] - 2,
                      int(math.ceil(p["rows_body"] * (p["z_armpit"] - p["z_hem"])
                                    / (p["z_neck"] - p["z_hem"]))))
        self.v_arm = row_arm / p["rows_body"]
        self.arm_rows = p["rows_body"] - row_arm + 1
        self.sleeve_cols = max(4, 2 * (self.arm_rows - 1))
        self.panels = {}
        self.seams = []
        self.draw()

    # -- tunic -------------------------------------------------------------------------
    def draw(self):
        p = self.p
        lapel = lambda v: p["lapel_neck"] * v + p["lapel_hem"] * (1.0 - v)
        shelf = dict(z_hem=p["z_hem"], z_neck=p["z_neck"], z_shoulder=p["z_shoulder"],
                     rows=p["rows_body"], ease_hem=p["ease_hem"], ease_top=p["ease_chest"],
                     surface=self.surface)
        self.panels["Tunic_Back"] = shoulder_panel(
            "Tunic_Back", self.torso, theta_of=lambda v, t: math.pi / 2 + math.pi * t,
            nu=22, **shelf)
        self.panels["Tunic_FrontR"] = shoulder_panel(
            "Tunic_FrontR", self.torso,
            theta_of=lambda v, t: -math.pi / 2 + (0.30 + math.pi / 2) * t, nu=12, **shelf)
        # The over-lapping lapel must start outside the panel it covers, or both layers occupy the
        # same space across the whole chest and the solver shoves them apart.
        self.panels["Tunic_FrontL"] = shoulder_panel(
            "Tunic_FrontL", self.torso,
            theta_of=lambda v, t: lapel(v) + (math.pi / 2 - lapel(v)) * t, nu=14,
            ease_hem=p["ease_hem"] + 0.009, ease_top=p["ease_chest"] + 0.009,
            surface=self.surface,
            z_hem=p["z_hem"], z_neck=p["z_neck"], z_shoulder=p["z_shoulder"],
            rows=p["rows_body"])

        for side, section, sign in (("L", self.arm_l, 1.0), ("R", self.arm_r, -1.0)):
            self.panels[f"Sleeve_{side}"] = self._sleeve(f"Sleeve_{side}", section, sign)

        self._trouser("Trousers_L", self.leg_l, 1.0)
        self._trouser("Trousers_R", self.leg_r, -1.0)
        self._wrap("ShinWrap_L", self.leg_l, 1.0)
        self._wrap("ShinWrap_R", self.leg_r, -1.0)
        self._sash()
        self._seams()

    def _sleeve(self, name, arm, sign):
        p = self.p
        nv, nu = p["rows_sleeve"], self.sleeve_cols
        grid = np.zeros((nv + 1, nu + 1, 3))
        for j in range(nv + 1):
            v = j / nv
            half = p["sleeve_half_top"] + (p["sleeve_half_cuff"] - p["sleeve_half_top"]) * (1 - v)
            radius = p["sleeve_cuff"] + (p["sleeve_top"] - p["sleeve_cuff"]) * v
            for i in range(nu + 1):
                phi = (-half + 2 * half * (i / nu))
                # The sleeve's top edge drops to the armpit at its front and back ends, so it lies
                # along the armhole instead of scaffolding a cap above the shoulder.
                z_top = p["z_shoulder"] - (p["z_shoulder"] - p["z_armpit"]) * \
                    (abs(phi) / half) ** 2
                z = p["z_cuff"] + (z_top - p["z_cuff"]) * v
                cx, cy, ax, ay_f, ay_b = arm.at(z)
                # The cap rides out to the shoulder tip: at the arm's own axis it would start
                # inside the ribcage, because a hanging arm's centre is medial to the shoulder.
                cx = cx + sign * 0.016 * v
                grid[j, i] = (cx + sign * radius * math.cos(phi),
                              cy + radius * math.sin(phi),
                              z)
        return Panel(name, grid)

    def _trouser(self, name, leg, sign):
        p = self.p
        nv, nu = p["rows_leg"], 22
        zs = p["z_trouser_top"] + (p["z_ankle"] - p["z_trouser_top"]) * np.linspace(0, 1, nv + 1)
        gap = 0.10
        theta_lo = -math.pi / 2 * sign + gap * sign
        span = 2 * math.pi - 2 * gap
        self.panels[name] = loop_panel(
            name, leg, zs, lambda v, t: theta_lo + span * t, nu,
            lambda v: float(np.interp(v, [0.0, 0.5, 1.0],
                                      [p["trouser_ease"], p["trouser_ease"] * 1.4,
                                       p["trouser_ease"] * 0.55])),
            1.0, p["trouser_cap"])

    def _wrap(self, name, leg, sign):
        p = self.p
        nv = 10
        zs = p["wrap_bottom"] + (p["wrap_top"] - p["wrap_bottom"]) * np.linspace(0, 1, nv + 1)
        gap = 0.30
        theta_lo = -math.pi / 2 * sign + gap * sign
        span = 2 * math.pi - 2 * gap
        self.panels[name] = loop_panel(
            name, leg, zs, lambda v, t: theta_lo + span * t, 16,
            lambda v: p["wrap_ease"] * (1.0 + 0.35 * (1 - v)))

    def _sash(self):
        p = self.p
        nv, nu = 8, 24
        zs = p["sash_bottom"] + (p["sash_top"] - p["sash_bottom"]) * np.linspace(0, 1, nv + 1)
        gap = 0.12
        self.panels["Sash_Band"] = loop_panel(
            "Sash_Band", self.torso, zs,
            lambda v, t: math.pi + gap + (2 * math.pi - 2 * gap) * t, nu,
            lambda v: p["ease_waist"] + p["sash_ease"])
        for side, sign in (("L", 1.0), ("R", -1.0)):
            cx, cy, ax, ay_f, _ = self.torso.at(p["z_waist"])
            x = sign * (cx + 0.052)
            y = cy - ay_f - 0.070
            top, bottom = p["sash_top"] + 0.006, 0.790
            width = 0.072
            corners = [(x - width / 2, y, bottom), (x + width / 2, y - 0.004, bottom),
                       (x + width / 2, y - 0.004, top), (x - width / 2, y, top)]
            self.panels[f"Sash_Tail_{side}"] = grid_panel(f"Sash_Tail_{side}", corners, 6, 18)

    def _seams(self):
        p = self.p
        v_arm = self.v_arm
        back, fr, fl = self.panels["Tunic_Back"], self.panels["Tunic_FrontR"], self.panels["Tunic_FrontL"]

        # Side seams below the armpit, then the armhole above it.
        self.seams += [
            Seam(back, "left", fl, "right", (0.0, v_arm), (0.0, v_arm), label="side-left"),
            Seam(back, "right", fr, "left", (0.0, v_arm), (0.0, v_arm), label="side-right"),
            Seam(fl, "right", back, "left", (v_arm, 1.0), (v_arm, 1.0), label="shoulder-left"),
            Seam(fr, "left", back, "right", (v_arm, 1.0), (v_arm, 1.0), label="shoulder-right"),
        ]
        for side, theta_edge, body_edge in (("L", "left", "right"), ("R", "right", "left")):
            sleeve = self.panels[f"Sleeve_{side}"]
            body = fl if side == "L" else fr
            # The sleeve's top edge runs front -> lateral -> back. The armhole runs armpit -> shoulder
            # twice: the front half meets it ascending, the back half descending, which is the reverse.
            self.seams += [
                Seam(body, body_edge, sleeve, "top", (v_arm, 1.0), (0.0, 0.5),
                     label=f"armhole-{side}-front"),
                Seam(back, theta_edge, sleeve, "top", (v_arm, 1.0), (0.5, 1.0), b_reverse=True,
                     label=f"armhole-{side}-back"),
                Seam(sleeve, "left", sleeve, "right", label=f"underarm-{side}"),
            ]
        for side in ("L", "R"):
            leg = self.panels[f"Trousers_{side}"]
            self.seams.append(Seam(leg, "left", leg, "right", label=f"trouser-seam-{side}"))
            wrap = self.panels[f"ShinWrap_{side}"]
            self.seams.append(Seam(wrap, "left", wrap, "right", label=f"wrap-seam-{side}"))
        band = self.panels["Sash_Band"]
        self.seams.append(Seam(band, "left", band, "right", label="sash-seam"))

    # -- reporting ---------------------------------------------------------------------
    def summary(self):
        verts = {name: int(panel.vertices.shape[0]) for name, panel in self.panels.items()}
        tris = {name: int(panel.nu * panel.nv * 2) for name, panel in self.panels.items()}
        return {"panels": verts, "triangles": tris,
                "total_vertices": int(sum(verts.values())),
                "total_triangles": int(sum(tris.values())),
                "seams": [s.label for s in self.seams]}

    def part_ranges(self):
        """Panel name -> (start, count) in the concatenated vertex array."""
        ranges, cursor = {}, 0
        for name, panel in self.panels.items():
            count = int(panel.vertices.shape[0])
            ranges[name] = (cursor, count)
            cursor += count
        return ranges
