"""Deterministic vector and raster brand asset generator for Hisn Android."""

from __future__ import annotations

import sys
from pathlib import Path
from typing import List, Sequence, Tuple

import numpy as np
from PIL import Image, ImageDraw

if hasattr(sys.stdout, "reconfigure"):
    try:
        sys.stdout.reconfigure(encoding="utf-8")
    except (AttributeError, OSError, ValueError):
        pass

Point = Tuple[float, float]
Cubic = Tuple[Point, Point, Point, Point]
PathCmd = Tuple

# Brand palette constants (exact match to Hisn emerald-on-deep-teal identity)
BG_HEX = "#002625"
BG_GRAD_TOP = (4, 51, 49)
BG_GRAD_MID = (0, 38, 37)
BG_GRAD_BOT = (0, 23, 22)

SHIELD_GRAD_START_HEX = "#FF24EEA8"
SHIELD_GRAD_END_HEX = "#FF00B276"
SHIELD_GRAD_START_SVG = "#24EEA8"
SHIELD_GRAD_END_SVG = "#00B276"
SHIELD_GRAD_START_RGB = np.array([36.0, 238.0, 168.0], dtype=np.float32)
SHIELD_GRAD_END_RGB = np.array([0.0, 178.0, 118.0], dtype=np.float32)

HA_GRAD_START_HEX = "#FFE6FFF5"
HA_GRAD_END_HEX = "#FF96FAD5"
HA_GRAD_START_SVG = "#E6FFF5"
HA_GRAD_END_SVG = "#96FAD5"
HA_GRAD_START_RGB = np.array([230.0, 255.0, 245.0], dtype=np.float32)
HA_GRAD_END_RGB = np.array([150.0, 250.0, 213.0], dtype=np.float32)

# Reference design space: 150x150 centered at (75.0, 75.0)
DESIGN_CX = 75.0
DESIGN_Y_MIN = 27.79
DESIGN_Y_MAX = 122.43
DESIGN_HEIGHT = DESIGN_Y_MAX - DESIGN_Y_MIN  # 94.64
EMBLEM_WIDTH_STRETCH = 1.10  # Balanced fortress shoulder ratio (~0.70 W/H)

# Exact 2-point 45-degree linear gradient vectors in 150x150 design space
SHIELD_GRAD_VEC = ((44.0, 44.0), (98.8, 100.3))
HA_GRAD_VEC = ((52.6, 64.5), (86.5, 99.4))


def eval_cubic(p0: Point, p1: Point, p2: Point, p3: Point, t: float) -> Point:
    u = 1.0 - t
    x = (
        (u**3) * p0[0]
        + 3.0 * (u**2) * t * p1[0]
        + 3.0 * u * (t**2) * p2[0]
        + (t**3) * p3[0]
    )
    y = (
        (u**3) * p0[1]
        + 3.0 * (u**2) * t * p1[1]
        + 3.0 * u * (t**2) * p2[1]
        + (t**3) * p3[1]
    )
    return (x, y)


def split_cubic(p0: Point, p1: Point, p2: Point, p3: Point, t: float) -> Tuple[Cubic, Cubic]:
    def lerp(a: Point, b: Point) -> Point:
        return (a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t)

    p01 = lerp(p0, p1)
    p12 = lerp(p1, p2)
    p23 = lerp(p2, p3)
    p012 = lerp(p01, p12)
    p123 = lerp(p12, p23)
    p0123 = lerp(p012, p123)
    return (p0, p01, p012, p0123), (p0123, p123, p23, p3)


def sub_cubic(seg: Cubic, t0: float, t1: float) -> Cubic:
    _, right = split_cubic(*seg, t0)
    t_rel = (t1 - t0) / (1.0 - t0) if t0 < 1.0 else 0.0
    left, _ = split_cubic(*right, t_rel)
    return left


def rev_cubic(seg: Cubic) -> Cubic:
    return (seg[3], seg[2], seg[1], seg[0])


def mirror_cubic(seg: Cubic, cx: float = DESIGN_CX) -> Cubic:
    return (
        (2.0 * cx - seg[0][0], seg[0][1]),
        (2.0 * cx - seg[1][0], seg[1][1]),
        (2.0 * cx - seg[2][0], seg[2][1]),
        (2.0 * cx - seg[3][0], seg[3][1]),
    )


def find_t_line(seg: Cubic, slope: float, y_apex: float, cx: float = DESIGN_CX) -> float:
    ts = np.linspace(0.0, 1.0, 2000)
    vals = np.array(
        [
            eval_cubic(*seg, float(t))[1]
            - (y_apex + slope * abs(eval_cubic(*seg, float(t))[0] - cx))
            for t in ts
        ]
    )
    crossings = np.where(vals[:-1] * vals[1:] <= 0)[0]
    if len(crossings) == 0:
        return 0.0
    i = int(crossings[0])
    lo, hi = float(ts[i]), float(ts[i + 1])
    v_lo = float(vals[i])
    for _ in range(44):
        mid = 0.5 * (lo + hi)
        x, y = eval_cubic(*seg, mid)
        v_mid = y - (y_apex + slope * abs(x - cx))
        if v_mid * v_lo <= 0.0:
            hi = mid
        else:
            lo = mid
            v_lo = v_mid
    return 0.5 * (lo + hi)


def find_t_y(seg: Cubic, y_target: float) -> float:
    lo, hi = 0.0, 1.0
    for _ in range(44):
        mid = 0.5 * (lo + hi)
        if eval_cubic(*seg, mid)[1] < y_target:
            lo = mid
        else:
            hi = mid
    return 0.5 * (lo + hi)


def build_master_geometry() -> Tuple[List[List[PathCmd]], List[PathCmd]]:
    """Return exact master paths in 150x150 design space: (shield_subpaths, ha_path)."""
    cx = DESIGN_CX
    s_chev = 0.3385
    s_turret = 0.735

    def yl(x: float, y75: float, slope: float = s_chev) -> float:
        return y75 + slope * abs(x - cx)

    b_out_l: Cubic = ((44.84, 64.00), (44.84, 85.85), (51.92, 105.93), (75.00, 122.43))
    b_in_l: Cubic = ((50.00, 64.00), (50.00, 83.23), (56.00, 99.79), (75.00, 115.99))
    b_ha_out_l: Cubic = ((53.86, 65.00), (53.86, 81.33), (59.99, 98.16), (75.00, 111.01))
    b_ha_in_l: Cubic = ((59.50, 74.00), (59.50, 75.72), (64.39, 94.77), (75.00, 103.42))

    b_out_r = mirror_cubic(b_out_l, cx)
    b_in_r = mirror_cubic(b_in_l, cx)
    b_ha_out_r = mirror_cubic(b_ha_out_l, cx)
    b_ha_in_r = mirror_cubic(b_ha_in_l, cx)

    # Component 1: Outer fortress shield silhouette (CW) + two cutouts (CCW)
    y_turret_eave = 27.79 + s_turret * (75.0 - 65.51)
    y_notch_bot_in = yl(65.51, 37.92)
    y_notch_bot_out = yl(63.15, 37.92)
    y_shoulder_in = yl(63.15, 33.98)
    y_shoulder_out = yl(44.84, 33.98)

    outer_cmds: List[PathCmd] = [
        ("M", (75.00, 27.79)),
        ("L", (150.0 - 65.51, y_turret_eave)),
        ("L", (150.0 - 65.51, y_notch_bot_in)),
        ("L", (150.0 - 63.15, y_notch_bot_out)),
        ("L", (150.0 - 63.15, y_shoulder_in)),
        ("L", (150.0 - 44.84, y_shoulder_out)),
        ("L", b_out_r[0]),
        ("C", b_out_r[1], b_out_r[2], b_out_r[3]),
        ("C", b_out_l[2], b_out_l[1], b_out_l[0]),
        ("L", (44.84, y_shoulder_out)),
        ("L", (63.15, y_shoulder_in)),
        ("L", (63.15, y_notch_bot_out)),
        ("L", (65.51, y_notch_bot_in)),
        ("L", (65.51, y_turret_eave)),
        ("Z",),
    ]

    # Cutout 1 (CCW): Crenellated fortress battlement arch above crossbar
    y_ti_eave = 34.65 + 0.715 * (75.0 - 71.00)
    y_b2_in = yl(71.00, 43.45)
    y_b2_out = yl(58.00, 43.45)
    y_b1_in = yl(58.00, 39.65)
    y_b1_out = yl(50.00, 39.65)
    y_cb_top = yl(50.00, 47.26)

    hole1_cmds: List[PathCmd] = [
        ("M", (75.00, 34.65)),
        ("L", (71.00, y_ti_eave)),
        ("L", (71.00, y_b2_in)),
        ("L", (58.00, y_b2_out)),
        ("L", (58.00, y_b1_in)),
        ("L", (50.00, y_b1_out)),
        ("L", (50.00, y_cb_top)),
        ("L", (75.00, 47.26)),
        ("L", (100.00, y_cb_top)),
        ("L", (100.00, y_b1_out)),
        ("L", (92.00, y_b1_in)),
        ("L", (92.00, y_b2_out)),
        ("L", (79.00, y_b2_in)),
        ("L", (79.00, y_ti_eave)),
        ("Z",),
    ]

    # Cutout 2 (CCW): Lower shield interior cavity below chevron crossbar
    y_cb_bot = yl(50.00, 53.02)
    hole2_cmds: List[PathCmd] = [
        ("M", (75.00, 53.02)),
        ("L", (50.00, y_cb_bot)),
        ("L", b_in_l[0]),
        ("C", b_in_l[1], b_in_l[2], b_in_l[3]),
        ("C", b_in_r[2], b_in_r[1], b_in_r[0]),
        ("L", (100.00, y_cb_bot)),
        ("Z",),
    ]

    # Component 2: Inner stylized Arabic letter Ha (CW) via exact De Casteljau splits
    y_ut = 56.99 + 0.333 * (75.0 - 53.86)
    t_lb_r = find_t_line(b_ha_out_r, 0.336, 72.30)
    seg_right_outer = sub_cubic(b_ha_out_r, 0.0, t_lb_r)

    t_lb_l = find_t_line(b_ha_in_l, 0.338, 72.25)
    seg_in_l = sub_cubic(b_ha_in_l, t_lb_l, 1.0)

    t_tail_in = find_t_line(b_ha_in_r, 0.338, 83.88)
    t_tail_out = find_t_line(b_ha_out_r, 0.338, 83.88)
    seg_in_r_up = rev_cubic(sub_cubic(b_ha_in_r, t_tail_in, 1.0))

    seg_out_r_down = sub_cubic(b_ha_out_r, t_tail_out, 1.0)
    t_lt_l = find_t_line(b_ha_out_l, 0.336, 66.54)
    seg_out_l_up = rev_cubic(sub_cubic(b_ha_out_l, t_lt_l, 1.0))

    p_fold_bot = (90.55, 66.54 + 0.336 * (90.55 - 75.0))
    p_fold_top = (90.82, 62.78 + 0.338 * (90.82 - 75.0))

    t_ub_end = find_t_y(b_ha_out_l, 70.50)
    p_ub_end = eval_cubic(*b_ha_out_l, t_ub_end)
    p_ub_mid = (59.50, 62.78 + 0.338 * (75.0 - 59.50))
    seg_left_tip_up = rev_cubic(sub_cubic(b_ha_out_l, 0.0, t_ub_end))

    ha_cmds: List[PathCmd] = [
        ("M", (53.86, y_ut)),
        ("L", (75.00, 56.99)),
        ("L", (150.0 - 53.86, y_ut)),
        ("L", seg_right_outer[0]),
        ("C", seg_right_outer[1], seg_right_outer[2], seg_right_outer[3]),
        ("L", (75.00, 72.28)),
        ("L", seg_in_l[0]),
        ("C", seg_in_l[1], seg_in_l[2], seg_in_l[3]),
        ("C", seg_in_r_up[1], seg_in_r_up[2], seg_in_r_up[3]),
        ("L", seg_out_r_down[0]),
        ("C", seg_out_r_down[1], seg_out_r_down[2], seg_out_r_down[3]),
        ("C", seg_out_l_up[1], seg_out_l_up[2], seg_out_l_up[3]),
        ("L", (75.00, 66.54)),
        ("L", p_fold_bot),
        ("L", p_fold_top),
        ("L", (75.00, 62.78)),
        ("L", p_ub_mid),
        ("L", p_ub_end),
        ("C", seg_left_tip_up[1], seg_left_tip_up[2], seg_left_tip_up[3]),
        ("Z",),
    ]

    return [outer_cmds, hole1_cmds, hole2_cmds], ha_cmds


def build_status_icon_geometry() -> Tuple[List[List[PathCmd]], List[PathCmd]]:
    """Optically tuned 24x24 status bar notification icon geometry.

    Preserves the authentic Hisn shield proportions, fortress battlements,
    chevron crossbar, and stylized Arabic letter Ha while keeping every internal
    channel >= 1.30 viewport units so the icon remains crisp at 18px-24px.
    """
    cx = 12.0
    s_chev = 0.305
    s_turret = 0.70

    def yl(x: float, y12: float, slope: float = s_chev) -> float:
        return y12 + slope * abs(x - cx)

    # Outer shield envelope: x in [4.20, 19.80] (w=15.6), y in [1.00, 23.00] (h=22.0, aspect=0.71)
    # Wall thickness: 1.40dp; inner shield wall starts at x=5.60
    b_out_l: Cubic = ((4.20, 9.60), (4.20, 14.70), (6.00, 19.35), (12.00, 23.00))
    b_in_l: Cubic = ((5.60, 9.60), (5.60, 14.05), (7.15, 17.95), (12.00, 21.15))

    # Inner Ha concentric curves: uniform ~1.35dp perpendicular channel from outer shield
    b_ha_out_l: Cubic = ((6.95, 10.24), (6.95, 13.60), (8.30, 16.55), (12.00, 19.20))
    b_ha_in_l: Cubic = ((8.45, 11.95), (8.45, 13.00), (9.50, 15.35), (12.00, 17.15))

    b_out_r = mirror_cubic(b_out_l, cx)
    b_in_r = mirror_cubic(b_in_l, cx)
    b_ha_out_r = mirror_cubic(b_ha_out_l, cx)
    b_ha_in_r = mirror_cubic(b_ha_in_l, cx)

    # Outer battlement crown: crisp 1.15dp top notches & 2.20dp central doorway
    x_t_out = 9.55
    x_notch = 8.40
    x_t_in = 10.90
    y_t_eave = 1.00 + s_turret * (cx - x_t_out)
    y_n_in = yl(x_t_out, 3.55)
    y_n_out = yl(x_notch, 3.55)
    y_sh_in = yl(x_notch, 2.35)
    y_sh_out = yl(4.20, 2.35)

    outer_cmds: List[PathCmd] = [
        ("M", (12.00, 1.00)),
        ("L", (24.0 - x_t_out, y_t_eave)),
        ("L", (24.0 - x_t_out, y_n_in)),
        ("L", (24.0 - x_notch, y_n_out)),
        ("L", (24.0 - x_notch, y_sh_in)),
        ("L", (24.0 - 4.20, y_sh_out)),
        ("L", b_out_r[0]),
        ("C", b_out_r[1], b_out_r[2], b_out_r[3]),
        ("C", b_out_l[2], b_out_l[1], b_out_l[0]),
        ("L", (4.20, y_sh_out)),
        ("L", (x_notch, y_sh_in)),
        ("L", (x_notch, y_n_out)),
        ("L", (x_t_out, y_n_in)),
        ("L", (x_t_out, y_t_eave)),
        ("Z",),
    ]

    # Cutout 1 (CCW): Hollow central doorway + clear 1.35dp channel above crossbar
    y_ti_eave = 2.85 + 0.66 * (cx - x_t_in)
    y_crown_bot_in = yl(x_t_in, 4.55)
    y_crown_bot_out = yl(5.60, 4.55)
    y_cb_top = yl(5.60, 5.95)

    hole1_cmds: List[PathCmd] = [
        ("M", (12.00, 2.85)),
        ("L", (x_t_in, y_ti_eave)),
        ("L", (x_t_in, y_crown_bot_in)),
        ("L", (5.60, y_crown_bot_out)),
        ("L", (5.60, y_cb_top)),
        ("L", (12.00, 5.95)),
        ("L", (18.40, y_cb_top)),
        ("L", (18.40, y_crown_bot_out)),
        ("L", (24.0 - x_t_in, y_crown_bot_in)),
        ("L", (24.0 - x_t_in, y_ti_eave)),
        ("Z",),
    ]

    # Cutout 2 (CCW): Lower shield cavity below 1.40dp thick crossbar
    y_cb_bot = yl(5.60, 7.35)
    hole2_cmds: List[PathCmd] = [
        ("M", (12.00, 7.35)),
        ("L", (5.60, y_cb_bot)),
        ("L", b_in_l[0]),
        ("C", b_in_l[1], b_in_l[2], b_in_l[3]),
        ("C", b_in_r[2], b_in_r[1], b_in_r[0]),
        ("L", (18.40, y_cb_bot)),
        ("Z",),
    ]

    # Inner stylized Arabic letter Ha with ~1.35dp channels and 1.45dp strokes
    y_ut_apex = 8.70
    y_ub_apex = 10.15
    y_lt_apex = 11.55
    y_lb_apex = 13.00

    y_ut = yl(6.95, y_ut_apex)
    t_lb_r = find_t_line(b_ha_out_r, s_chev, y_lb_apex, cx)
    seg_right_outer = sub_cubic(b_ha_out_r, 0.0, t_lb_r)

    t_lb_l = find_t_line(b_ha_in_l, s_chev, y_lb_apex, cx)
    seg_in_l = sub_cubic(b_ha_in_l, t_lb_l, 1.0)

    t_tail_in = find_t_line(b_ha_in_r, s_chev, 14.55, cx)
    t_tail_out = find_t_line(b_ha_out_r, s_chev, 14.55, cx)
    seg_in_r_up = rev_cubic(sub_cubic(b_ha_in_r, t_tail_in, 1.0))

    seg_out_r_down = sub_cubic(b_ha_out_r, t_tail_out, 1.0)
    t_lt_l = find_t_line(b_ha_out_l, s_chev, y_lt_apex, cx)
    seg_out_l_up = rev_cubic(sub_cubic(b_ha_out_l, t_lt_l, 1.0))

    x_fold_in = 15.65
    p_fold_bot = (x_fold_in, yl(x_fold_in, y_lt_apex))
    p_fold_top = (x_fold_in + 0.08, yl(x_fold_in + 0.08, y_ub_apex))

    t_ub_end = find_t_line(b_ha_out_l, s_chev, y_ub_apex, cx)
    p_ub_end = eval_cubic(*b_ha_out_l, t_ub_end)
    seg_left_tip_up = rev_cubic(sub_cubic(b_ha_out_l, 0.0, t_ub_end))

    ha_cmds: List[PathCmd] = [
        ("M", (6.95, y_ut)),
        ("L", (12.00, y_ut_apex)),
        ("L", seg_right_outer[0]),
        ("C", seg_right_outer[1], seg_right_outer[2], seg_right_outer[3]),
        ("L", (12.00, y_lb_apex)),
        ("L", seg_in_l[0]),
        ("C", seg_in_l[1], seg_in_l[2], seg_in_l[3]),
        ("C", seg_in_r_up[1], seg_in_r_up[2], seg_in_r_up[3]),
        ("L", seg_out_r_down[0]),
        ("C", seg_out_r_down[1], seg_out_r_down[2], seg_out_r_down[3]),
        ("C", seg_out_l_up[1], seg_out_l_up[2], seg_out_l_up[3]),
        ("L", (12.00, y_lt_apex)),
        ("L", p_fold_bot),
        ("L", p_fold_top),
        ("L", (12.00, y_ub_apex)),
        ("L", p_ub_end),
        ("C", seg_left_tip_up[1], seg_left_tip_up[2], seg_left_tip_up[3]),
        ("Z",),
    ]

    return [outer_cmds, hole1_cmds, hole2_cmds], ha_cmds


def stretch_point_x(pt: Point, cx: float = DESIGN_CX, sx: float = EMBLEM_WIDTH_STRETCH) -> Point:
    return (cx + (pt[0] - cx) * sx, pt[1])


def stretch_cmds_x(cmds: Sequence[PathCmd], cx: float = DESIGN_CX, sx: float = EMBLEM_WIDTH_STRETCH) -> List[PathCmd]:
    out: List[PathCmd] = []
    for cmd in cmds:
        op = cmd[0]
        if op in ("M", "L"):
            out.append((op, stretch_point_x(cmd[1], cx, sx)))
        elif op == "C":
            out.append(
                (
                    "C",
                    stretch_point_x(cmd[1], cx, sx),
                    stretch_point_x(cmd[2], cx, sx),
                    stretch_point_x(cmd[3], cx, sx),
                )
            )
        else:
            out.append(("Z",))
    return out


def transform_point(pt: Point, scale: float, tx: float, ty: float) -> Point:
    return (pt[0] * scale + tx, pt[1] * scale + ty)


def transform_cmds(cmds: Sequence[PathCmd], scale: float, tx: float, ty: float) -> List[PathCmd]:
    out: List[PathCmd] = []
    for cmd in cmds:
        op = cmd[0]
        if op in ("M", "L"):
            out.append((op, transform_point(cmd[1], scale, tx, ty)))
        elif op == "C":
            out.append(
                (
                    "C",
                    transform_point(cmd[1], scale, tx, ty),
                    transform_point(cmd[2], scale, tx, ty),
                    transform_point(cmd[3], scale, tx, ty),
                )
            )
        else:
            out.append(("Z",))
    return out


def fmt_num(val: float, decimals: int = 2) -> str:
    s = f"{val:.{decimals}f}".rstrip("0").rstrip(".")
    return "0" if s in ("", "-0") else s


def cmds_to_path_data(subpaths: Sequence[Sequence[PathCmd]], decimals: int = 2) -> str:
    tokens: List[str] = []
    for cmds in subpaths:
        for cmd in cmds:
            op = cmd[0]
            if op in ("M", "L"):
                x, y = cmd[1]
                tokens.append(f"{op}{fmt_num(x, decimals)},{fmt_num(y, decimals)}")
            elif op == "C":
                p1, p2, p3 = cmd[1], cmd[2], cmd[3]
                tokens.append(
                    f"C{fmt_num(p1[0], decimals)},{fmt_num(p1[1], decimals)} "
                    f"{fmt_num(p2[0], decimals)},{fmt_num(p2[1], decimals)} "
                    f"{fmt_num(p3[0], decimals)},{fmt_num(p3[1], decimals)}"
                )
            elif op == "Z":
                tokens.append("Z")
    return " ".join(tokens)


def cmds_to_polygon(cmds: Sequence[PathCmd], curve_steps: int = 128) -> List[Point]:
    pts: List[Point] = []
    cur: Point = (0.0, 0.0)
    for cmd in cmds:
        op = cmd[0]
        if op in ("M", "L"):
            cur = cmd[1]
            pts.append(cur)
        elif op == "C":
            p1, p2, p3 = cmd[1], cmd[2], cmd[3]
            for i in range(1, curve_steps + 1):
                t = i / float(curve_steps)
                pts.append(eval_cubic(cur, p1, p2, p3, t))
            cur = p3
    return pts


def compute_fit_transform(
    target_cx: float, target_cy: float, target_emblem_height: float
) -> Tuple[float, float, float]:
    """Map 150x150 design emblem centered at (75, 75.11) to target center and height."""
    scale = target_emblem_height / DESIGN_HEIGHT
    design_mid_y = 0.5 * (DESIGN_Y_MIN + DESIGN_Y_MAX)
    tx = target_cx - DESIGN_CX * scale
    ty = target_cy - design_mid_y * scale
    return scale, tx, ty


def rasterize_emblem(
    width: int,
    height: int,
    shield_subpaths: Sequence[Sequence[PathCmd]],
    ha_cmds: Sequence[PathCmd],
    shield_grad: Tuple[Point, Point],
    ha_grad: Tuple[Point, Point],
    ss: int = 4,
) -> Image.Image:
    """Render supersampled RGBA image from exact Bezier subpaths and linear gradients."""
    sw, sh = width * ss, height * ss

    def make_mask(add_list: Sequence[Sequence[PathCmd]], sub_list: Sequence[Sequence[PathCmd]]) -> np.ndarray:
        canvas = Image.new("L", (sw, sh), 0)
        draw = ImageDraw.Draw(canvas)
        for sp in add_list:
            poly = [(x * ss, y * ss) for x, y in cmds_to_polygon(sp)]
            draw.polygon(poly, fill=255)
        for sp in sub_list:
            poly = [(x * ss, y * ss) for x, y in cmds_to_polygon(sp)]
            draw.polygon(poly, fill=0)
        hi = np.array(canvas, dtype=np.float32) / 255.0
        return hi.reshape(height, ss, width, ss).mean(axis=(1, 3))

    m1 = make_mask([shield_subpaths[0]], shield_subpaths[1:])
    m2 = make_mask([ha_cmds], [])

    yy, xx = np.mgrid[0:height, 0:width].astype(np.float32)
    xx += 0.5
    yy += 0.5

    def eval_grad(vec: Tuple[Point, Point], start_rgb: np.ndarray, end_rgb: np.ndarray) -> np.ndarray:
        (x0, y0), (x1, y1) = vec
        dx, dy = x1 - x0, y1 - y0
        l2 = dx * dx + dy * dy
        t = np.clip(((xx - x0) * dx + (yy - y0) * dy) / max(l2, 1e-6), 0.0, 1.0)
        return start_rgb[None, None, :] * (1.0 - t[:, :, None]) + end_rgb[None, None, :] * t[:, :, None]

    c1 = eval_grad(shield_grad, SHIELD_GRAD_START_RGB, SHIELD_GRAD_END_RGB)
    c2 = eval_grad(ha_grad, HA_GRAD_START_RGB, HA_GRAD_END_RGB)

    total_a = np.clip(m1 + m2, 0.0, 1.0)
    premul_rgb = c1 * m1[:, :, None] + c2 * m2[:, :, None]
    safe_a = np.where(total_a > 1e-6, total_a, 1.0)
    rgb = np.where(total_a[:, :, None] > 1e-6, premul_rgb / safe_a[:, :, None], 0.0)

    out = np.zeros((height, width, 4), dtype=np.uint8)
    out[:, :, :3] = np.clip(np.round(rgb), 0, 255).astype(np.uint8)
    out[:, :, 3] = np.clip(np.round(total_a * 255.0), 0, 255).astype(np.uint8)
    return Image.fromarray(out, mode="RGBA")


def make_vertical_gradient_bg(size: int) -> Image.Image:
    """Create deep emerald-teal vertical gradient with subtle centered radial glow."""
    t = np.linspace(0.0, 1.0, size, dtype=np.float32)[:, None]
    top = np.array(BG_GRAD_TOP, dtype=np.float32)
    mid = np.array(BG_GRAD_MID, dtype=np.float32)
    bot = np.array(BG_GRAD_BOT, dtype=np.float32)
    upper = top * (1.0 - 2.0 * t) + mid * (2.0 * t)
    lower = mid * (1.0 - 2.0 * (t - 0.5)) + bot * (2.0 * (t - 0.5))
    col = np.where(t <= 0.5, upper, lower)
    grid = np.broadcast_to(col[:, None, :], (size, size, 3)).copy()

    yy, xx = np.mgrid[0:size, 0:size].astype(np.float32)
    cx = (size - 1) * 0.5
    dist = np.sqrt((xx - cx) ** 2 + (yy - cx) ** 2) / max(size * 0.48, 1.0)
    glow = (np.clip(1.0 - dist, 0.0, 1.0) ** 2) * 0.14
    glow_col = np.array([36.0, 238.0, 168.0], dtype=np.float32)
    grid = grid * (1.0 - glow[:, :, None]) + glow_col[None, None, :] * glow[:, :, None]

    rgba = np.dstack([np.clip(np.round(grid), 0, 255).astype(np.uint8), np.full((size, size), 255, dtype=np.uint8)])
    return Image.fromarray(rgba, mode="RGBA")


def write_master_svg(
    out_path: Path,
    shield_subpaths: Sequence[Sequence[PathCmd]],
    ha_cmds: Sequence[PathCmd],
    shield_grad_vec: Tuple[Point, Point],
    ha_grad_vec: Tuple[Point, Point],
) -> None:
    """Write 512x512 master SVG on #002625 background with luminous two-tone emerald-mint gradients."""
    scale, tx, ty = compute_fit_transform(256.0, 256.0, 332.0)
    s_sub = [transform_cmds(sp, scale, tx, ty) for sp in shield_subpaths]
    h_cmd = transform_cmds(ha_cmds, scale, tx, ty)
    sg0, sg1 = transform_point(shield_grad_vec[0], scale, tx, ty), transform_point(shield_grad_vec[1], scale, tx, ty)
    hg0, hg1 = transform_point(ha_grad_vec[0], scale, tx, ty), transform_point(ha_grad_vec[1], scale, tx, ty)

    svg = f"""<?xml version="1.0" encoding="UTF-8"?>
<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 512 512" width="512" height="512">
  <defs>
    <radialGradient id="hisnBgGlow" cx="50%" cy="50%" r="48%">
      <stop offset="0%" stop-color="#24EEA8" stop-opacity="0.16" />
      <stop offset="100%" stop-color="{BG_HEX}" stop-opacity="0" />
    </radialGradient>
    <linearGradient id="hisnShieldGrad" gradientUnits="userSpaceOnUse" x1="{fmt_num(sg0[0])}" y1="{fmt_num(sg0[1])}" x2="{fmt_num(sg1[0])}" y2="{fmt_num(sg1[1])}">
      <stop offset="0%" stop-color="{SHIELD_GRAD_START_SVG}" />
      <stop offset="100%" stop-color="{SHIELD_GRAD_END_SVG}" />
    </linearGradient>
    <linearGradient id="hisnHaGrad" gradientUnits="userSpaceOnUse" x1="{fmt_num(hg0[0])}" y1="{fmt_num(hg0[1])}" x2="{fmt_num(hg1[0])}" y2="{fmt_num(hg1[1])}">
      <stop offset="0%" stop-color="{HA_GRAD_START_SVG}" />
      <stop offset="100%" stop-color="{HA_GRAD_END_SVG}" />
    </linearGradient>
  </defs>
  <rect width="512" height="512" fill="{BG_HEX}" />
  <rect width="512" height="512" fill="url(#hisnBgGlow)" />
  <g id="hisn_emblem">
    <path
      fill="url(#hisnShieldGrad)"
      fill-rule="evenodd"
      d="{cmds_to_path_data(s_sub)}" />
    <path
      fill="url(#hisnHaGrad)"
      d="{cmds_to_path_data([h_cmd])}" />
  </g>
</svg>
"""
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(svg, encoding="utf-8", newline="\n")


def write_gradient_vector_drawable(
    out_path: Path,
    vp_w: int,
    vp_h: int,
    emblem_h: float,
    shield_subpaths: Sequence[Sequence[PathCmd]],
    ha_cmds: Sequence[PathCmd],
    shield_grad_vec: Tuple[Point, Point],
    ha_grad_vec: Tuple[Point, Point],
) -> None:
    """Write Android VectorDrawable XML with native <aapt:attr> linear gradients."""
    scale, tx, ty = compute_fit_transform(vp_w * 0.5, vp_h * 0.5, emblem_h)
    s_sub = [transform_cmds(sp, scale, tx, ty) for sp in shield_subpaths]
    h_cmd = transform_cmds(ha_cmds, scale, tx, ty)
    sg0, sg1 = transform_point(shield_grad_vec[0], scale, tx, ty), transform_point(shield_grad_vec[1], scale, tx, ty)
    hg0, hg1 = transform_point(ha_grad_vec[0], scale, tx, ty), transform_point(ha_grad_vec[1], scale, tx, ty)

    xml = f"""<?xml version="1.0" encoding="utf-8"?>
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:aapt="http://schemas.android.com/aapt"
    android:width="{vp_w}dp"
    android:height="{vp_h}dp"
    android:viewportWidth="{vp_w}"
    android:viewportHeight="{vp_h}">

    <path
        android:fillType="evenOdd"
        android:pathData="{cmds_to_path_data(s_sub)}">
        <aapt:attr name="android:fillColor">
            <gradient
                android:type="linear"
                android:startX="{fmt_num(sg0[0])}"
                android:startY="{fmt_num(sg0[1])}"
                android:endX="{fmt_num(sg1[0])}"
                android:endY="{fmt_num(sg1[1])}"
                android:startColor="{SHIELD_GRAD_START_HEX}"
                android:endColor="{SHIELD_GRAD_END_HEX}" />
        </aapt:attr>
    </path>

    <path
        android:pathData="{cmds_to_path_data([h_cmd])}">
        <aapt:attr name="android:fillColor">
            <gradient
                android:type="linear"
                android:startX="{fmt_num(hg0[0])}"
                android:startY="{fmt_num(hg0[1])}"
                android:endX="{fmt_num(hg1[0])}"
                android:endY="{fmt_num(hg1[1])}"
                android:startColor="{HA_GRAD_START_HEX}"
                android:endColor="{HA_GRAD_END_HEX}" />
        </aapt:attr>
    </path>
</vector>
"""
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(xml, encoding="utf-8", newline="\n")


def write_monochrome_vector_drawable(
    out_path: Path,
    vp_w: int,
    vp_h: int,
    shield_subpaths: Sequence[Sequence[PathCmd]],
    ha_cmds: Sequence[PathCmd],
    fill_color: str = "#FFFFFFFF",
) -> None:
    """Write pure monochrome Android VectorDrawable XML."""
    xml = f"""<?xml version="1.0" encoding="utf-8"?>
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="{vp_w}dp"
    android:height="{vp_h}dp"
    android:viewportWidth="{vp_w}"
    android:viewportHeight="{vp_h}">

    <path
        android:fillColor="{fill_color}"
        android:fillType="evenOdd"
        android:pathData="{cmds_to_path_data(shield_subpaths)}" />

    <path
        android:fillColor="{fill_color}"
        android:pathData="{cmds_to_path_data([ha_cmds])}" />
</vector>
"""
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(xml, encoding="utf-8", newline="\n")


def generate_assets() -> None:
    project_root = Path(__file__).resolve().parent.parent
    art_dir = project_root / "art"
    res_dir = project_root / "app" / "src" / "main" / "res"
    drawable_dir = res_dir / "drawable"

    raw_shield_subpaths, raw_ha_cmds = build_master_geometry()
    shield_subpaths = [stretch_cmds_x(sp) for sp in raw_shield_subpaths]
    ha_cmds = stretch_cmds_x(raw_ha_cmds)
    shield_grad_vec = (stretch_point_x(SHIELD_GRAD_VEC[0]), stretch_point_x(SHIELD_GRAD_VEC[1]))
    ha_grad_vec = (stretch_point_x(HA_GRAD_VEC[0]), stretch_point_x(HA_GRAD_VEC[1]))
    stat_shield_subpaths, stat_ha_cmds = build_status_icon_geometry()

    # 1. Master SVG (512x512)
    svg_path = art_dir / "hisn_brand_logo.svg"
    write_master_svg(svg_path, shield_subpaths, ha_cmds, shield_grad_vec, ha_grad_vec)
    print(f"Saved: {svg_path}")

    # 2. High-resolution PNG (2048x2048) on #002625 glow background for READMEs
    png_size = 2048
    scale_png, tx_png, ty_png = compute_fit_transform(png_size * 0.5, png_size * 0.5, png_size * (332.0 / 512.0))
    png_shield = [transform_cmds(sp, scale_png, tx_png, ty_png) for sp in shield_subpaths]
    png_ha = transform_cmds(ha_cmds, scale_png, tx_png, ty_png)
    png_sg = (transform_point(shield_grad_vec[0], scale_png, tx_png, ty_png), transform_point(shield_grad_vec[1], scale_png, tx_png, ty_png))
    png_hg = (transform_point(ha_grad_vec[0], scale_png, tx_png, ty_png), transform_point(ha_grad_vec[1], scale_png, tx_png, ty_png))
    emblem_2048 = rasterize_emblem(png_size, png_size, png_shield, png_ha, png_sg, png_hg, ss=2)
    bg_2048 = make_vertical_gradient_bg(png_size)
    bg_2048.alpha_composite(emblem_2048)
    png_path = art_dir / "hisn_brand_logo.png"
    bg_2048.convert("RGB").save(png_path, format="PNG", optimize=True)
    print(f"Saved: {png_path} ({png_size}x{png_size})")

    # 3. Android VectorDrawable: In-app brand emblem (92dp x 120dp proportional viewport)
    emblem_xml = drawable_dir / "ic_hisn_shield_emblem.xml"
    write_gradient_vector_drawable(emblem_xml, 92, 120, 114.0, shield_subpaths, ha_cmds, shield_grad_vec, ha_grad_vec)
    print(f"Saved: {emblem_xml}")

    # 4. Android VectorDrawable: Android 12+ Splash Screen icon (288dp x 288dp, 148dp emblem inside 160dp safe circle)
    splash_xml = drawable_dir / "ic_hisn_splash_logo.xml"
    write_gradient_vector_drawable(splash_xml, 288, 288, 148.0, shield_subpaths, ha_cmds, shield_grad_vec, ha_grad_vec)
    print(f"Saved: {splash_xml}")

    # 5. Android VectorDrawable: Adaptive Icon foreground (108dp x 108dp, 59dp emblem inside 66dp/72dp safe zone)
    fg_xml = drawable_dir / "ic_launcher_foreground.xml"
    write_gradient_vector_drawable(fg_xml, 108, 108, 59.0, shield_subpaths, ha_cmds, shield_grad_vec, ha_grad_vec)
    print(f"Saved: {fg_xml}")

    # 6. Android VectorDrawable: Material You monochrome launcher icon (108dp x 108dp)
    scale_m, tx_m, ty_m = compute_fit_transform(54.0, 54.0, 59.0)
    mono_shield = [transform_cmds(sp, scale_m, tx_m, ty_m) for sp in shield_subpaths]
    mono_ha = transform_cmds(ha_cmds, scale_m, tx_m, ty_m)
    mono_xml = drawable_dir / "ic_launcher_monochrome.xml"
    write_monochrome_vector_drawable(mono_xml, 108, 108, mono_shield, mono_ha, fill_color="#FFFFFFFF")
    print(f"Saved: {mono_xml}")

    # 7. Android VectorDrawable: Optically-tuned status bar notification icon (24dp x 24dp)
    stat_xml = drawable_dir / "ic_stat_hisn.xml"
    write_monochrome_vector_drawable(stat_xml, 24, 24, stat_shield_subpaths, stat_ha_cmds, fill_color="#FFFFFFFF")
    print(f"Saved: {stat_xml}")

    # 8. Legacy WebP Mipmaps (4x supersampled on #002625 gradient + subtle glow background)
    density_mipmaps = {
        "mipmap-mdpi": 48,
        "mipmap-hdpi": 72,
        "mipmap-xhdpi": 96,
        "mipmap-xxhdpi": 144,
        "mipmap-xxxhdpi": 192,
    }
    for folder, size in density_mipmaps.items():
        out_dir = res_dir / folder
        out_dir.mkdir(parents=True, exist_ok=True)
        bg_tile = make_vertical_gradient_bg(size)

        # Rounded-square legacy icon (emblem height 70%)
        sc_sq, tx_sq, ty_sq = compute_fit_transform(size * 0.5, size * 0.5, size * 0.70)
        sq_shield = [transform_cmds(sp, sc_sq, tx_sq, ty_sq) for sp in shield_subpaths]
        sq_ha = transform_cmds(ha_cmds, sc_sq, tx_sq, ty_sq)
        sq_sg = (transform_point(shield_grad_vec[0], sc_sq, tx_sq, ty_sq), transform_point(shield_grad_vec[1], sc_sq, tx_sq, ty_sq))
        sq_hg = (transform_point(ha_grad_vec[0], sc_sq, tx_sq, ty_sq), transform_point(ha_grad_vec[1], sc_sq, tx_sq, ty_sq))
        sq_emblem = rasterize_emblem(size, size, sq_shield, sq_ha, sq_sg, sq_hg, ss=4)
        sq_comp = bg_tile.copy()
        sq_comp.alpha_composite(sq_emblem)

        corner_radius = max(2, int(round(size * 0.18)))
        sq_mask_hi = Image.new("L", (size * 4, size * 4), 0)
        ImageDraw.Draw(sq_mask_hi).rounded_rectangle(
            [(0, 0), (size * 4 - 1, size * 4 - 1)], radius=corner_radius * 4, fill=255
        )
        sq_mask = sq_mask_hi.resize((size, size), Image.Resampling.LANCZOS)
        final_sq = Image.new("RGBA", (size, size), (0, 0, 0, 0))
        final_sq.paste(sq_comp, (0, 0), mask=sq_mask)
        sq_path = out_dir / "ic_launcher.webp"
        final_sq.save(sq_path, format="WEBP", quality=95, method=6)
        print(f"Saved: {sq_path} ({size}x{size})")

        # Circular legacy icon (emblem height 69% for balanced circular presence)
        sc_rd, tx_rd, ty_rd = compute_fit_transform(size * 0.5, size * 0.5, size * 0.69)
        rd_shield = [transform_cmds(sp, sc_rd, tx_rd, ty_rd) for sp in shield_subpaths]
        rd_ha = transform_cmds(ha_cmds, sc_rd, tx_rd, ty_rd)
        rd_sg = (transform_point(shield_grad_vec[0], sc_rd, tx_rd, ty_rd), transform_point(shield_grad_vec[1], sc_rd, tx_rd, ty_rd))
        rd_hg = (transform_point(ha_grad_vec[0], sc_rd, tx_rd, ty_rd), transform_point(ha_grad_vec[1], sc_rd, tx_rd, ty_rd))
        rd_emblem = rasterize_emblem(size, size, rd_shield, rd_ha, rd_sg, rd_hg, ss=4)
        rd_comp = bg_tile.copy()
        rd_comp.alpha_composite(rd_emblem)

        rd_mask_hi = Image.new("L", (size * 4, size * 4), 0)
        ImageDraw.Draw(rd_mask_hi).ellipse([(0, 0), (size * 4 - 1, size * 4 - 1)], fill=255)
        rd_mask = rd_mask_hi.resize((size, size), Image.Resampling.LANCZOS)
        final_rd = Image.new("RGBA", (size, size), (0, 0, 0, 0))
        final_rd.paste(rd_comp, (0, 0), mask=rd_mask)
        rd_path = out_dir / "ic_launcher_round.webp"
        final_rd.save(rd_path, format="WEBP", quality=95, method=6)
        print(f"Saved: {rd_path} ({size}x{size})")

    print("\nAll Hisn brand vector and mipmap assets generated successfully.")


if __name__ == "__main__":
    generate_assets()
