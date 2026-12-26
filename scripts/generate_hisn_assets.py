"""Deterministic vector and raster brand asset generator for Hisn Android.

Single source of truth driven by the exact designer SVG:
  HISN SVG 2.svg (512x512 viewBox)

All paths are parsed directly with full floating-point precision, no-op `h0`
tokens are stripped, relative commands are resolved to absolute coordinates,
and every quadratic Bezier (`Q/q`) is elevated to its mathematically identical
cubic Bezier (`C`). All 5-stop linear gradients and the radial glow background
have the SVG `gradientTransform` baked directly into absolute coordinates.
"""

from __future__ import annotations

import re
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
PathCmd = Tuple
ColorStop = Tuple[float, Tuple[int, int, int], float]  # (offset, (r, g, b), opacity)

# ---------------------------------------------------------------------------
# Exact designer SVG constants (HISN SVG 2.svg, viewBox 0 0 512 512)
# ---------------------------------------------------------------------------
DESIGN_VIEWBOX = 512.0

BG_HEX = "#002625"
BG_ARGB = "#FF002625"
BG_RGB = np.array([0.0, 38.0, 37.0], dtype=np.float32)

# Radial gradient: original cx=256, cy=474, r=256 with translate(0 -218) => (256, 256, 256)
BG_RADIAL_CX = 256.0
BG_RADIAL_CY = 256.0
BG_RADIAL_R = 256.0
BG_RADIAL_STOPS: List[ColorStop] = [
    (0.30, (0x00, 0xE6, 0x98), 0.15),
    (0.56, (0x00, 0xB4, 0x7A), 0.11),
    (0.98, (0x00, 0x2D, 0x29), 0.00),
    (1.00, (0x00, 0x26, 0x25), 0.00),
]

# Shield (st0): original (153.21, 181.74) -> (358.79, 387.32) with translate(0 514) scale(1 -1)
SHIELD_GRAD_VEC: Tuple[Point, Point] = ((153.21, 332.26), (358.79, 126.68))
SHIELD_GRAD_STOPS: List[ColorStop] = [
    (0.00, (0x24, 0xEE, 0xA8), 1.0),
    (0.05, (0x21, 0xE8, 0xA4), 1.0),
    (0.47, (0x0F, 0xC1, 0x8B), 1.0),
    (0.80, (0x04, 0xA8, 0x7B), 1.0),
    (1.00, (0x00, 0xA0, 0x76), 1.0),
]

# Ha (st3): original (194.79, 187.78) -> (317.2, 310.18) with translate(0 514) scale(1 -1)
HA_GRAD_VEC: Tuple[Point, Point] = ((194.79, 326.22), (317.20, 203.82))
HA_GRAD_STOPS: List[ColorStop] = [
    (0.00, (0xE6, 0xFF, 0xF5), 1.0),
    (0.07, (0xDE, 0xFE, 0xF2), 1.0),
    (0.48, (0xB7, 0xFC, 0xE2), 1.0),
    (0.80, (0x9E, 0xFA, 0xD8), 1.0),
    (1.00, (0x96, 0xFA, 0xD5), 1.0),
]

# Exact raw path `d` attributes from HISN SVG 2.svg
DESIGNER_SHIELD_PATH_D = (
    "M307.31,122.8v24.81l-14.42-4.18v-31.97l-36.89-21.46-36.89,21.46v31.97"
    "l-14.42,4.18v-24.81l-67.01,19.41v59.86h0v29.9c0,74.66,42.32,144.56,113.21,186.97"
    "l5.11,3.06,5.11-3.06c70.89-42.41,113.21-112.31,113.21-186.97v-10.86h0v-78.9L307.31,122.8Z"
    "M354.43,231.97c0,65.8-36.68,127.74-98.43,166.76-61.75-39.02-98.43-100.96-98.43-166.76"
    "v-10.86h0v-4.09l98.43-28.51,98.43,28.51V231.97Z"
    "M354.43,196.31l-98.43-28.51-98.43,28.51v-39.15l27.23-7.89v24.81l54.2-15.7v-35.48"
    "l17-9.89,17,9.89v35.48l54.21,15.7v-24.81l27.22,7.89V196.31Z"
)

DESIGNER_HA_PATH_D = (
    "M171.37,235.01q.16,8.4,1.18,16.7l19.38-5.62c-.13-1.3-.24-2.58-.33-3.88"
    "l64.41-18.66,64.39,18.66q-.51,6.97-1.69,13.85l-62.71-18.17-62.72,18.17h0"
    "l-19.22,5.56c8.27,44.83,35.04,86.25,76.04,116.43l5.91,4.34,5.89-4.34"
    "c23.12-17.04,41.71-37.62,55.03-60.39l-19.81-5.72c-10.52,16.82-24.37,32.24-41.11,45.57"
    "-28.31-22.51-48.32-51.05-58.05-82.1l58.04-16.81,71.92,20.84h0l5.24,1.51"
    "c4.64-14.89,7.18-30.3,7.47-45.94l.14-7.62-84.76-24.54-84.79,24.54L171.37,235.01Z"
)

# Hisn Plus alternate launcher icons (2-color gradients using exact designer geometry & light vectors)
PLUS_ICONS = [
    ("ic_plus_app_emerald_fg.xml", "#FF7CF7CB", "#FF11B881", "#FFFFF0B8", "#FFDCA736"),
    ("ic_plus_app_midnight_fg.xml", "#FF8FB5FF", "#FF3563E9", "#FFEDF3FF", "#FFA8C5FF"),
    ("ic_plus_app_gold_fg.xml", "#FFFFE08A", "#FFC98A18", "#FFFFF8DF", "#FFF5C85B"),
]

TOKEN_RE = re.compile(r"[MmLlHhVvCcQqZz]|[-+]?(?:\d*\.\d+|\d+\.?)(?:[eE][-+]?\d+)?")


# ---------------------------------------------------------------------------
# SVG path parser & Bezier math
# ---------------------------------------------------------------------------
def parse_svg_path_to_subpaths(path_d: str) -> List[List[PathCmd]]:
    """Parse SVG path `d` into absolute subpaths using only M, L, C, Z.

    - Strips no-op `h0` / `v0` tokens.
    - Converts all relative commands to absolute coordinates.
    - Elevates every quadratic Bezier (`Q/q`) to its exact cubic equivalent (`C`).
    """
    tokens = TOKEN_RE.findall(path_d)
    subpaths: List[List[PathCmd]] = []
    cur_sub: List[PathCmd] = []
    idx = 0
    cmd = ""
    cx = 0.0
    cy = 0.0
    sx = 0.0
    sy = 0.0

    def is_command(tok: str) -> bool:
        return len(tok) == 1 and tok.isalpha()

    def next_float() -> float:
        nonlocal idx
        if idx >= len(tokens):
            raise ValueError(f"Unexpected end of path data after command '{cmd}'")
        val = float(tokens[idx])
        idx += 1
        return val

    while idx < len(tokens):
        if is_command(tokens[idx]):
            cmd = tokens[idx]
            idx += 1
        elif not cmd:
            raise ValueError(f"Unexpected numeric token at start of path: {tokens[idx]}")

        if cmd == "M":
            if cur_sub:
                subpaths.append(cur_sub)
                cur_sub = []
            cx, cy = next_float(), next_float()
            sx, sy = cx, cy
            cur_sub.append(("M", (cx, cy)))
            cmd = "L"  # implicit subsequent pairs are lineto
        elif cmd == "m":
            if cur_sub:
                subpaths.append(cur_sub)
                cur_sub = []
            cx += next_float()
            cy += next_float()
            sx, sy = cx, cy
            cur_sub.append(("M", (cx, cy)))
            cmd = "l"
        elif cmd == "L":
            cx, cy = next_float(), next_float()
            cur_sub.append(("L", (cx, cy)))
        elif cmd == "l":
            cx += next_float()
            cy += next_float()
            cur_sub.append(("L", (cx, cy)))
        elif cmd == "H":
            nx = next_float()
            if abs(nx - cx) > 1e-9:
                cx = nx
                cur_sub.append(("L", (cx, cy)))
        elif cmd == "h":
            dx = next_float()
            if abs(dx) > 1e-9:  # strip no-op h0
                cx += dx
                cur_sub.append(("L", (cx, cy)))
        elif cmd == "V":
            ny = next_float()
            if abs(ny - cy) > 1e-9:
                cy = ny
                cur_sub.append(("L", (cx, cy)))
        elif cmd == "v":
            dy = next_float()
            if abs(dy) > 1e-9:  # strip no-op v0
                cy += dy
                cur_sub.append(("L", (cx, cy)))
        elif cmd in ("C", "c"):
            rel = cmd == "c"
            x1, y1 = next_float(), next_float()
            x2, y2 = next_float(), next_float()
            x3, y3 = next_float(), next_float()
            if rel:
                x1 += cx
                y1 += cy
                x2 += cx
                y2 += cy
                x3 += cx
                y3 += cy
            cur_sub.append(("C", (x1, y1), (x2, y2), (x3, y3)))
            cx, cy = x3, y3
        elif cmd in ("Q", "q"):
            rel = cmd == "q"
            qx, qy = next_float(), next_float()
            x2, y2 = next_float(), next_float()
            if rel:
                qx += cx
                qy += cy
                x2 += cx
                y2 += cy
            # Exact degree elevation: quadratic (P0, Q1, P2) -> cubic (P0, CP1, CP2, P2)
            cp1 = (cx + (2.0 / 3.0) * (qx - cx), cy + (2.0 / 3.0) * (qy - cy))
            cp2 = (x2 + (2.0 / 3.0) * (qx - x2), y2 + (2.0 / 3.0) * (qy - y2))
            cur_sub.append(("C", cp1, cp2, (x2, y2)))
            cx, cy = x2, y2
        elif cmd in ("Z", "z"):
            cur_sub.append(("Z",))
            cx, cy = sx, sy
            subpaths.append(cur_sub)
            cur_sub = []
            cmd = ""
        else:
            raise ValueError(f"Unsupported SVG path command: {cmd}")

    if cur_sub:
        subpaths.append(cur_sub)

    return subpaths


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
                pts.append(eval_cubic(cur, p1, p2, p3, i / float(curve_steps)))
            cur = p3
    return pts


def polygon_signed_area(pts: Sequence[Point]) -> float:
    area = 0.0
    n = len(pts)
    for i in range(n):
        x0, y0 = pts[i]
        x1, y1 = pts[(i + 1) % n]
        area += x0 * y1 - x1 * y0
    return 0.5 * area


def compute_bounds(subpaths: Sequence[Sequence[PathCmd]]) -> Tuple[float, float, float, float]:
    xs: List[float] = []
    ys: List[float] = []
    for sp in subpaths:
        for x, y in cmds_to_polygon(sp, curve_steps=128):
            xs.append(x)
            ys.append(y)
    return min(xs), min(ys), max(xs), max(ys)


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


def rgb_to_hex(rgb: Tuple[int, int, int]) -> str:
    return f"#{rgb[0]:02X}{rgb[1]:02X}{rgb[2]:02X}"


def rgba_to_android_hex(rgb: Tuple[int, int, int], opacity: float) -> str:
    alpha = int(round(max(0.0, min(1.0, opacity)) * 255.0))
    return f"#{alpha:02X}{rgb[0]:02X}{rgb[1]:02X}{rgb[2]:02X}"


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


def compute_fit_transform(
    bounds: Tuple[float, float, float, float],
    target_cx: float,
    target_cy: float,
    target_emblem_height: float,
) -> Tuple[float, float, float]:
    """Scale and translate the emblem so its exact bounding box centers at target."""
    min_x, min_y, max_x, max_y = bounds
    design_cx = 0.5 * (min_x + max_x)
    design_cy = 0.5 * (min_y + max_y)
    design_h = max_y - min_y
    scale = target_emblem_height / design_h
    tx = target_cx - design_cx * scale
    ty = target_cy - design_cy * scale
    return scale, tx, ty


# ---------------------------------------------------------------------------
# Multi-stop gradient rasterization (exact match to SVG spec)
# ---------------------------------------------------------------------------
def eval_linear_multistop(
    xx: np.ndarray,
    yy: np.ndarray,
    vec: Tuple[Point, Point],
    stops: Sequence[ColorStop],
) -> np.ndarray:
    """Evaluate an SVG linear gradient with arbitrary stops over pixel grids."""
    (x0, y0), (x1, y1) = vec
    dx, dy = x1 - x0, y1 - y0
    l2 = dx * dx + dy * dy
    t = np.clip(((xx - x0) * dx + (yy - y0) * dy) / max(l2, 1e-6), 0.0, 1.0)

    offsets = np.array([s[0] for s in stops], dtype=np.float32)
    colors = np.array([s[1] for s in stops], dtype=np.float32)

    out = np.empty((xx.shape[0], xx.shape[1], 3), dtype=np.float32)
    for ch in range(3):
        out[:, :, ch] = np.interp(t, offsets, colors[:, ch])
    return out


def make_radial_glow_bg(size: int) -> Image.Image:
    """Render solid #002625 composited with exact designer radial glow."""
    yy, xx = np.mgrid[0:size, 0:size].astype(np.float32)
    xx += 0.5
    yy += 0.5

    cx = BG_RADIAL_CX * (size / DESIGN_VIEWBOX)
    cy = BG_RADIAL_CY * (size / DESIGN_VIEWBOX)
    radius = BG_RADIAL_R * (size / DESIGN_VIEWBOX)
    t = np.clip(np.sqrt((xx - cx) ** 2 + (yy - cy) ** 2) / max(radius, 1e-6), 0.0, 1.0)

    offsets = np.array([s[0] for s in BG_RADIAL_STOPS], dtype=np.float32)
    colors = np.array([s[1] for s in BG_RADIAL_STOPS], dtype=np.float32)
    alphas = np.array([s[2] for s in BG_RADIAL_STOPS], dtype=np.float32)

    glow_rgb = np.empty((size, size, 3), dtype=np.float32)
    for ch in range(3):
        glow_rgb[:, :, ch] = np.interp(t, offsets, colors[:, ch])
    glow_a = np.interp(t, offsets, alphas)

    comp = BG_RGB[None, None, :] * (1.0 - glow_a[:, :, None]) + glow_rgb * glow_a[:, :, None]
    rgba = np.dstack(
        [
            np.clip(np.round(comp), 0, 255).astype(np.uint8),
            np.full((size, size), 255, dtype=np.uint8),
        ]
    )
    return Image.fromarray(rgba, mode="RGBA")


def rasterize_emblem(
    width: int,
    height: int,
    shield_subpaths: Sequence[Sequence[PathCmd]],
    ha_subpaths: Sequence[Sequence[PathCmd]],
    shield_grad: Tuple[Point, Point],
    ha_grad: Tuple[Point, Point],
    ss: int = 4,
) -> Image.Image:
    """Render supersampled RGBA image from exact Bezier subpaths and 5-stop gradients."""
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

    m_shield = make_mask([shield_subpaths[0]], shield_subpaths[1:])
    m_ha = make_mask(ha_subpaths, [])

    yy, xx = np.mgrid[0:height, 0:width].astype(np.float32)
    xx += 0.5
    yy += 0.5

    c_shield = eval_linear_multistop(xx, yy, shield_grad, SHIELD_GRAD_STOPS)
    c_ha = eval_linear_multistop(xx, yy, ha_grad, HA_GRAD_STOPS)

    total_a = np.clip(m_shield + m_ha, 0.0, 1.0)
    premul_rgb = c_shield * m_shield[:, :, None] + c_ha * m_ha[:, :, None]
    safe_a = np.where(total_a > 1e-6, total_a, 1.0)
    rgb = np.where(total_a[:, :, None] > 1e-6, premul_rgb / safe_a[:, :, None], 0.0)

    out = np.zeros((height, width, 4), dtype=np.uint8)
    out[:, :, :3] = np.clip(np.round(rgb), 0, 255).astype(np.uint8)
    out[:, :, 3] = np.clip(np.round(total_a * 255.0), 0, 255).astype(np.uint8)
    return Image.fromarray(out, mode="RGBA")


def verify_shield_subpaths_evenodd(shield_subpaths: Sequence[Sequence[PathCmd]]) -> None:
    """Verify shield subpath ordering [outer, hole1, hole2] and PIL == evenOdd parity."""
    assert len(shield_subpaths) == 3, f"Expected 3 shield subpaths, got {len(shield_subpaths)}"
    areas = [abs(polygon_signed_area(cmds_to_polygon(sp))) for sp in shield_subpaths]
    signed = [polygon_signed_area(cmds_to_polygon(sp)) for sp in shield_subpaths]
    assert areas[0] > areas[1] and areas[0] > areas[2], (
        f"Outer subpath must have largest area, got {areas}"
    )

    # Check on a 256x256 grid that PIL polygon subtraction matches evenOdd parity
    size = 256
    scale = size / DESIGN_VIEWBOX
    scaled = [transform_cmds(sp, scale, 0.0, 0.0) for sp in shield_subpaths]

    canvas = Image.new("L", (size, size), 0)
    draw = ImageDraw.Draw(canvas)
    draw.polygon(cmds_to_polygon(scaled[0]), fill=255)
    for hole in scaled[1:]:
        draw.polygon(cmds_to_polygon(hole), fill=0)
    pil_sub_mask = np.array(canvas) > 127

    eo_mask = np.zeros((size, size), dtype=bool)
    for sp in scaled:
        tmp = Image.new("L", (size, size), 0)
        ImageDraw.Draw(tmp).polygon(cmds_to_polygon(sp), fill=255)
        eo_mask ^= np.array(tmp) > 127

    diff_pixels = int(np.sum(pil_sub_mask != eo_mask))
    assert diff_pixels == 0, f"PIL subtraction vs evenOdd mismatch: {diff_pixels} pixels"
    print(
        f"Verified shield subpaths [outer, hole1, hole2]: "
        f"areas={[round(a, 1) for a in areas]}, "
        f"signed={[round(s, 1) for s in signed]}, "
        f"evenOdd_diff_px={diff_pixels}"
    )


# ---------------------------------------------------------------------------
# SVG & Android VectorDrawable writers
# ---------------------------------------------------------------------------
def _svg_linear_stops(stops: Sequence[ColorStop], indent: str = "      ") -> str:
    lines = []
    for offset, rgb, opacity in stops:
        if opacity < 1.0:
            lines.append(
                f'{indent}<stop offset="{fmt_num(offset)}" '
                f'stop-color="{rgb_to_hex(rgb)}" stop-opacity="{fmt_num(opacity)}" />'
            )
        else:
            lines.append(
                f'{indent}<stop offset="{fmt_num(offset)}" stop-color="{rgb_to_hex(rgb)}" />'
            )
    return "\n".join(lines)


def _android_gradient_items(stops: Sequence[ColorStop], indent: str = "                ") -> str:
    lines = []
    for offset, rgb, opacity in stops:
        lines.append(
            f'{indent}<item android:offset="{fmt_num(offset)}" '
            f'android:color="{rgba_to_android_hex(rgb, opacity)}" />'
        )
    return "\n".join(lines)


def write_master_svg(
    out_path: Path,
    shield_subpaths: Sequence[Sequence[PathCmd]],
    ha_subpaths: Sequence[Sequence[PathCmd]],
) -> None:
    """Write 512x512 master SVG with exact designer geometry, 5-stop gradients & radial glow."""
    sg0, sg1 = SHIELD_GRAD_VEC
    hg0, hg1 = HA_GRAD_VEC

    svg = f"""<?xml version="1.0" encoding="UTF-8"?>
<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 512 512" width="512" height="512">
  <defs>
    <radialGradient id="hisnBgGlow" gradientUnits="userSpaceOnUse" cx="{fmt_num(BG_RADIAL_CX)}" cy="{fmt_num(BG_RADIAL_CY)}" r="{fmt_num(BG_RADIAL_R)}">
{_svg_linear_stops(BG_RADIAL_STOPS)}
    </radialGradient>
    <linearGradient id="hisnShieldGrad" gradientUnits="userSpaceOnUse" x1="{fmt_num(sg0[0])}" y1="{fmt_num(sg0[1])}" x2="{fmt_num(sg1[0])}" y2="{fmt_num(sg1[1])}">
{_svg_linear_stops(SHIELD_GRAD_STOPS)}
    </linearGradient>
    <linearGradient id="hisnHaGrad" gradientUnits="userSpaceOnUse" x1="{fmt_num(hg0[0])}" y1="{fmt_num(hg0[1])}" x2="{fmt_num(hg1[0])}" y2="{fmt_num(hg1[1])}">
{_svg_linear_stops(HA_GRAD_STOPS)}
    </linearGradient>
  </defs>
  <rect width="512" height="512" fill="{BG_HEX}" />
  <rect width="512" height="512" fill="url(#hisnBgGlow)" />
  <g id="hisn_emblem">
    <path
      fill="url(#hisnShieldGrad)"
      fill-rule="evenodd"
      d="{cmds_to_path_data(shield_subpaths)}" />
    <path
      fill="url(#hisnHaGrad)"
      d="{cmds_to_path_data(ha_subpaths)}" />
  </g>
</svg>
"""
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(svg, encoding="utf-8", newline="\n")


def write_launcher_background_vd(out_path: Path, size: int = 108) -> None:
    """Write 108dp x 108dp VectorDrawable matching exact designer #002625 + radial glow."""
    c = size * 0.5
    xml = f"""<?xml version="1.0" encoding="utf-8"?>
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:aapt="http://schemas.android.com/aapt"
    android:width="{size}dp"
    android:height="{size}dp"
    android:viewportWidth="{size}"
    android:viewportHeight="{size}">

    <path
        android:fillColor="{BG_ARGB}"
        android:pathData="M0,0 L{size},0 L{size},{size} L0,{size} Z" />

    <path android:pathData="M0,0 L{size},0 L{size},{size} L0,{size} Z">
        <aapt:attr name="android:fillColor">
            <gradient
                android:type="radial"
                android:centerX="{fmt_num(c)}"
                android:centerY="{fmt_num(c)}"
                android:gradientRadius="{fmt_num(c)}">
{_android_gradient_items(BG_RADIAL_STOPS)}
            </gradient>
        </aapt:attr>
    </path>
</vector>
"""
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(xml, encoding="utf-8", newline="\n")


def write_multistop_vector_drawable(
    out_path: Path,
    vp_w: int,
    vp_h: int,
    emblem_h: float,
    bounds: Tuple[float, float, float, float],
    shield_subpaths: Sequence[Sequence[PathCmd]],
    ha_subpaths: Sequence[Sequence[PathCmd]],
) -> None:
    """Write Android VectorDrawable XML with exact 5-stop <aapt:attr> linear gradients."""
    scale, tx, ty = compute_fit_transform(bounds, vp_w * 0.5, vp_h * 0.5, emblem_h)
    s_sub = [transform_cmds(sp, scale, tx, ty) for sp in shield_subpaths]
    h_sub = [transform_cmds(sp, scale, tx, ty) for sp in ha_subpaths]
    sg0, sg1 = transform_point(SHIELD_GRAD_VEC[0], scale, tx, ty), transform_point(SHIELD_GRAD_VEC[1], scale, tx, ty)
    hg0, hg1 = transform_point(HA_GRAD_VEC[0], scale, tx, ty), transform_point(HA_GRAD_VEC[1], scale, tx, ty)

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
                android:endY="{fmt_num(sg1[1])}">
{_android_gradient_items(SHIELD_GRAD_STOPS)}
            </gradient>
        </aapt:attr>
    </path>

    <path
        android:pathData="{cmds_to_path_data(h_sub)}">
        <aapt:attr name="android:fillColor">
            <gradient
                android:type="linear"
                android:startX="{fmt_num(hg0[0])}"
                android:startY="{fmt_num(hg0[1])}"
                android:endX="{fmt_num(hg1[0])}"
                android:endY="{fmt_num(hg1[1])}">
{_android_gradient_items(HA_GRAD_STOPS)}
            </gradient>
        </aapt:attr>
    </path>
</vector>
"""
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(xml, encoding="utf-8", newline="\n")


def write_twocolor_vector_drawable(
    out_path: Path,
    vp_w: int,
    vp_h: int,
    emblem_h: float,
    bounds: Tuple[float, float, float, float],
    shield_subpaths: Sequence[Sequence[PathCmd]],
    ha_subpaths: Sequence[Sequence[PathCmd]],
    shield_start: str,
    shield_end: str,
    ha_start: str,
    ha_end: str,
) -> None:
    """Write 2-color linear gradient Android VectorDrawable XML (for Hisn Plus icons)."""
    scale, tx, ty = compute_fit_transform(bounds, vp_w * 0.5, vp_h * 0.5, emblem_h)
    s_sub = [transform_cmds(sp, scale, tx, ty) for sp in shield_subpaths]
    h_sub = [transform_cmds(sp, scale, tx, ty) for sp in ha_subpaths]
    sg0, sg1 = transform_point(SHIELD_GRAD_VEC[0], scale, tx, ty), transform_point(SHIELD_GRAD_VEC[1], scale, tx, ty)
    hg0, hg1 = transform_point(HA_GRAD_VEC[0], scale, tx, ty), transform_point(HA_GRAD_VEC[1], scale, tx, ty)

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
                android:startColor="{shield_start}"
                android:endColor="{shield_end}" />
        </aapt:attr>
    </path>

    <path
        android:pathData="{cmds_to_path_data(h_sub)}">
        <aapt:attr name="android:fillColor">
            <gradient
                android:type="linear"
                android:startX="{fmt_num(hg0[0])}"
                android:startY="{fmt_num(hg0[1])}"
                android:endX="{fmt_num(hg1[0])}"
                android:endY="{fmt_num(hg1[1])}"
                android:startColor="{ha_start}"
                android:endColor="{ha_end}" />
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
    emblem_h: float,
    bounds: Tuple[float, float, float, float],
    shield_subpaths: Sequence[Sequence[PathCmd]],
    ha_subpaths: Sequence[Sequence[PathCmd]],
    fill_color: str = "#FFFFFFFF",
) -> None:
    """Write pure monochrome Android VectorDrawable XML from exact designer geometry."""
    scale, tx, ty = compute_fit_transform(bounds, vp_w * 0.5, vp_h * 0.5, emblem_h)
    s_sub = [transform_cmds(sp, scale, tx, ty) for sp in shield_subpaths]
    h_sub = [transform_cmds(sp, scale, tx, ty) for sp in ha_subpaths]

    xml = f"""<?xml version="1.0" encoding="utf-8"?>
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="{vp_w}dp"
    android:height="{vp_h}dp"
    android:viewportWidth="{vp_w}"
    android:viewportHeight="{vp_h}">

    <path
        android:fillColor="{fill_color}"
        android:fillType="evenOdd"
        android:pathData="{cmds_to_path_data(s_sub)}" />

    <path
        android:fillColor="{fill_color}"
        android:pathData="{cmds_to_path_data(h_sub)}" />
</vector>
"""
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(xml, encoding="utf-8", newline="\n")


def _render_legacy_icon(
    bg_tile: Image.Image,
    size: int,
    emblem_height_ratio: float,
    bounds: Tuple[float, float, float, float],
    shield_subpaths: Sequence[Sequence[PathCmd]],
    ha_subpaths: Sequence[Sequence[PathCmd]],
    round_mask: bool,
) -> Image.Image:
    sc, tx, ty = compute_fit_transform(bounds, size * 0.5, size * 0.5, size * emblem_height_ratio)
    scaled_shield = [transform_cmds(sp, sc, tx, ty) for sp in shield_subpaths]
    scaled_ha = [transform_cmds(sp, sc, tx, ty) for sp in ha_subpaths]
    scaled_sg = (
        transform_point(SHIELD_GRAD_VEC[0], sc, tx, ty),
        transform_point(SHIELD_GRAD_VEC[1], sc, tx, ty),
    )
    scaled_hg = (
        transform_point(HA_GRAD_VEC[0], sc, tx, ty),
        transform_point(HA_GRAD_VEC[1], sc, tx, ty),
    )
    emblem = rasterize_emblem(size, size, scaled_shield, scaled_ha, scaled_sg, scaled_hg, ss=4)
    comp = bg_tile.copy()
    comp.alpha_composite(emblem)

    mask_hi = Image.new("L", (size * 4, size * 4), 0)
    mask_draw = ImageDraw.Draw(mask_hi)
    if round_mask:
        mask_draw.ellipse([(0, 0), (size * 4 - 1, size * 4 - 1)], fill=255)
    else:
        corner_radius = max(2, int(round(size * 0.18)))
        mask_draw.rounded_rectangle(
            [(0, 0), (size * 4 - 1, size * 4 - 1)], radius=corner_radius * 4, fill=255
        )
    mask = mask_hi.resize((size, size), Image.Resampling.LANCZOS)
    out = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    out.paste(comp, (0, 0), mask=mask)
    return out


# ---------------------------------------------------------------------------
# Entrypoint
# ---------------------------------------------------------------------------
def generate_assets() -> None:
    project_root = Path(__file__).resolve().parent.parent
    art_dir = project_root / "art"
    res_dir = project_root / "app" / "src" / "main" / "res"
    drawable_dir = res_dir / "drawable"

    shield_subpaths = parse_svg_path_to_subpaths(DESIGNER_SHIELD_PATH_D)
    ha_subpaths = parse_svg_path_to_subpaths(DESIGNER_HA_PATH_D)

    verify_shield_subpaths_evenodd(shield_subpaths)

    bounds = compute_bounds(list(shield_subpaths) + list(ha_subpaths))
    min_x, min_y, max_x, max_y = bounds
    w, h = max_x - min_x, max_y - min_y
    cx, cy = 0.5 * (min_x + max_x), 0.5 * (min_y + max_y)
    print(
        f"Designer 512x512 bounds: x=[{min_x:.2f}, {max_x:.2f}] (w={w:.2f}), "
        f"y=[{min_y:.2f}, {max_y:.2f}] (h={h:.2f}), center=({cx:.2f}, {cy:.2f}), W/H={w/h:.4f}"
    )

    # 1. Master SVG (512x512)
    svg_path = art_dir / "hisn_brand_logo.svg"
    write_master_svg(svg_path, shield_subpaths, ha_subpaths)
    print(f"Saved: {svg_path}")

    # 2. High-resolution PNG (2048x2048) with exact radial glow background
    png_size = 2048
    png_scale = png_size / DESIGN_VIEWBOX
    png_shield = [transform_cmds(sp, png_scale, 0.0, 0.0) for sp in shield_subpaths]
    png_ha = [transform_cmds(sp, png_scale, 0.0, 0.0) for sp in ha_subpaths]
    png_sg = (
        transform_point(SHIELD_GRAD_VEC[0], png_scale, 0.0, 0.0),
        transform_point(SHIELD_GRAD_VEC[1], png_scale, 0.0, 0.0),
    )
    png_hg = (
        transform_point(HA_GRAD_VEC[0], png_scale, 0.0, 0.0),
        transform_point(HA_GRAD_VEC[1], png_scale, 0.0, 0.0),
    )
    emblem_2048 = rasterize_emblem(png_size, png_size, png_shield, png_ha, png_sg, png_hg, ss=2)
    bg_2048 = make_radial_glow_bg(png_size)
    bg_2048.alpha_composite(emblem_2048)
    png_path = art_dir / "hisn_brand_logo.png"
    bg_2048.convert("RGB").save(png_path, format="PNG", optimize=True)
    print(f"Saved: {png_path} ({png_size}x{png_size})")

    # 3. Android VectorDrawable: Adaptive Icon background (108dp x 108dp)
    bg_xml = drawable_dir / "ic_launcher_background.xml"
    write_launcher_background_vd(bg_xml, size=108)
    print(f"Saved: {bg_xml}")

    # 4. Android VectorDrawable: Adaptive Icon foreground (108dp x 108dp, 59dp emblem)
    fg_xml = drawable_dir / "ic_launcher_foreground.xml"
    write_multistop_vector_drawable(fg_xml, 108, 108, 59.0, bounds, shield_subpaths, ha_subpaths)
    print(f"Saved: {fg_xml}")

    # 5. Android VectorDrawable: Material You monochrome launcher icon (108dp x 108dp, 59dp emblem)
    mono_xml = drawable_dir / "ic_launcher_monochrome.xml"
    write_monochrome_vector_drawable(mono_xml, 108, 108, 59.0, bounds, shield_subpaths, ha_subpaths)
    print(f"Saved: {mono_xml}")

    # 6. Android VectorDrawable: Splash Screen logo (288dp x 288dp, 148dp emblem)
    splash_xml = drawable_dir / "ic_hisn_splash_logo.xml"
    write_multistop_vector_drawable(splash_xml, 288, 288, 148.0, bounds, shield_subpaths, ha_subpaths)
    print(f"Saved: {splash_xml}")

    # 7. Android VectorDrawable: In-app brand emblem (92dp x 120dp, 114dp emblem)
    emblem_xml = drawable_dir / "ic_hisn_shield_emblem.xml"
    write_multistop_vector_drawable(emblem_xml, 92, 120, 114.0, bounds, shield_subpaths, ha_subpaths)
    print(f"Saved: {emblem_xml}")

    # 8. Android VectorDrawable: Status bar notification icon (24dp x 24dp, 22dp emblem, 1:1 designer geometry)
    stat_xml = drawable_dir / "ic_stat_hisn.xml"
    write_monochrome_vector_drawable(stat_xml, 24, 24, 22.0, bounds, shield_subpaths, ha_subpaths)
    print(f"Saved: {stat_xml}")

    # 9. Hisn Plus alternate icon foregrounds (108dp x 108dp, 59dp emblem, designer gradient vectors)
    for filename, sh_start, sh_end, ha_start, ha_end in PLUS_ICONS:
        plus_xml = drawable_dir / filename
        write_twocolor_vector_drawable(
            plus_xml,
            108,
            108,
            59.0,
            bounds,
            shield_subpaths,
            ha_subpaths,
            sh_start,
            sh_end,
            ha_start,
            ha_end,
        )
        print(f"Saved: {plus_xml}")

    # 10. Legacy WebP Mipmaps (4x supersampled on exact #002625 + radial glow background)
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
        bg_tile = make_radial_glow_bg(size)

        # Rounded-square legacy icon (emblem height 70%, corner radius 18%)
        final_sq = _render_legacy_icon(
            bg_tile, size, 0.70, bounds, shield_subpaths, ha_subpaths, round_mask=False
        )
        sq_path = out_dir / "ic_launcher.webp"
        final_sq.save(sq_path, format="WEBP", quality=95, method=6)
        print(f"Saved: {sq_path} ({size}x{size})")

        # Circular legacy icon (emblem height 69%)
        final_rd = _render_legacy_icon(
            bg_tile, size, 0.69, bounds, shield_subpaths, ha_subpaths, round_mask=True
        )
        rd_path = out_dir / "ic_launcher_round.webp"
        final_rd.save(rd_path, format="WEBP", quality=95, method=6)
        print(f"Saved: {rd_path} ({size}x{size})")

    print("\nAll Hisn brand vector and mipmap assets generated successfully.")


if __name__ == "__main__":
    generate_assets()
