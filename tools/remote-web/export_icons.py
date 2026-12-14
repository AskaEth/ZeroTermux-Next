#!/usr/bin/env python3
"""Export Android VectorDrawable resources as inline SVG for the web pages.

Reads app/src/main/res/drawable/*.xml and writes src/icons.gen.js, a JS module
mapping each drawable name to an SVG string. #FF333333 and opaque black fills, the
placeholders the app tints at runtime, become currentColor so CSS controls the tint; real
colors (distribution logos, the launcher art) are kept. Group transforms map
to SVG transform lists; aapt gradients become SVG linearGradients.
"""

from __future__ import annotations

import json
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
DRAWABLES = ROOT / "app" / "src" / "main" / "res" / "drawable"
OUT_FILE = Path(__file__).resolve().parent / "src" / "icons.gen.js"

ANDROID = "{http://schemas.android.com/apk/res/android}"
AAPT = "{http://schemas.android.com/aapt}"

# Fills that only stand for "tint me": the app draws these icons through Icon(), which
# replaces them with the content color. #FF333333 is this project's placeholder; opaque
# black is the one Material icons ship with (ic_cloud_upload, ic_delete and others).
TINT_PLACEHOLDERS = {"#FF333333", "#FF000000"}

_grad_counter = 0


def local(tag: str) -> str:
    return tag.rsplit("}", 1)[-1]


def color(value: str | None, *, stroke: bool = False) -> str | None:
    """Map an Android color to an SVG paint value; None means 'not specified'."""
    if value is None:
        return None
    value = value.strip().upper()
    if value in TINT_PLACEHOLDERS:
        return "currentColor"
    # Android colors are #AARRGGBB; SVG wants #RRGGBB plus a separate alpha.
    if len(value) == 9 and value.startswith("#"):
        alpha = int(value[1:3], 16) / 255
        if alpha >= 1.0:
            return "#" + value[3:]
        return "#" + value[3:]  # alpha handled via fill-opacity/stroke-opacity attrs
    return value


def color_alpha(value: str | None) -> str | None:
    if value is None:
        return None
    value = value.strip().upper()
    if len(value) == 9 and value.startswith("#"):
        alpha = int(value[1:3], 16) / 255
        if alpha < 1.0:
            return f"{alpha:.4g}"
    return None


def attr(node: ET.Element, name: str) -> str | None:
    return node.get(ANDROID + name)


def gradient_for(node: ET.Element) -> tuple[str, str] | None:
    """Find an aapt:attr gradient child; returns (paint_ref, def_svg)."""
    global _grad_counter
    for child in node:
        if local(child.tag) != "attr":
            continue
        if child.get("name") != "android:fillColor":
            continue
        for g in child:
            if local(g.tag) != "gradient" or g.get(ANDROID + "type") != "linear":
                continue
            _grad_counter += 1
            gid = f"g{_grad_counter}"
            x1 = g.get(ANDROID + "startX", "0")
            y1 = g.get(ANDROID + "startY", "0")
            x2 = g.get(ANDROID + "endX", "0")
            y2 = g.get(ANDROID + "endY", "0")
            stops = []
            for key, fallback in (("startColor", "#000000"), ("endColor", "#000000")):
                raw = g.get(ANDROID + key)
                paint = color(raw) or fallback
                alpha = color_alpha(raw)
                stop_attrs = f'stop-color="{paint}"'
                if alpha is not None:
                    stop_attrs += f' stop-opacity="{alpha}"'
                stops.append(f'<stop offset="{"0" if key == "startColor" else "1"}" {stop_attrs}/>')
            definition = (
                f'<linearGradient id="{gid}" gradientUnits="userSpaceOnUse" '
                f'x1="{x1}" y1="{y1}" x2="{x2}" y2="{y2}">'
                + "".join(stops)
                + "</linearGradient>"
            )
            return f"url(#{gid})", definition
    return None


def render_path(node: ET.Element, defs: list[str]) -> str:
    parts: list[str] = []
    path_data = attr(node, "pathData")
    if path_data:
        parts.append(f'd="{path_data}"')

    grad = gradient_for(node)
    fill = grad[0] if grad else None
    if grad:
        defs.append(grad[1])
    else:
        fill = color(attr(node, "fillColor"))

    stroke = color(attr(node, "strokeColor"), stroke=True)
    if fill is None:
        fill = "none" if stroke else "currentColor"
    parts.append(f'fill="{fill}"')

    fill_alpha = color_alpha(attr(node, "fillColor"))
    if fill_alpha is not None:
        parts.append(f'fill-opacity="{fill_alpha}"')
    fill_type = attr(node, "fillType")
    if fill_type == "evenOdd":
        parts.append('fill-rule="evenodd"')

    if stroke is not None:
        parts.append(f'stroke="{stroke}"')
        stroke_alpha = color_alpha(attr(node, "strokeColor"))
        if stroke_alpha is not None:
            parts.append(f'stroke-opacity="{stroke_alpha}"')
        stroke_width = attr(node, "strokeWidth")
        if stroke_width is not None:
            parts.append(f'stroke-width="{stroke_width}"')
        for android_name, svg_name in (
            ("strokeLineCap", "stroke-linecap"),
            ("strokeLineJoin", "stroke-linejoin"),
        ):
            value = attr(node, android_name)
            if value is not None:
                parts.append(f'{svg_name}="{value}"')
    return "<path " + " ".join(parts) + "/>"


def render_group(node: ET.Element, defs: list[str]) -> str:
    transforms: list[str] = []
    tx = attr(node, "translateX")
    ty = attr(node, "translateY")
    sx = attr(node, "scaleX")
    sy = attr(node, "scaleY")
    # These drawables never set a pivot; Android scales groups about the origin.
    scale_parts = []
    if sx is not None or sy is not None:
        scale_parts.append(f"{sx or '1'} {sy or sx or '1'}")
    if tx is not None or ty is not None:
        transforms.append(f"translate({tx or '0'} {ty or '0'})")
    if scale_parts:
        transforms.append(f"scale({' '.join(scale_parts)})")
    transform = f' transform="{" ".join(transforms)}"' if transforms else ""
    inner = "".join(render_node(child, defs) for child in node)
    return f"<g{transform}>{inner}</g>"


def render_node(node: ET.Element, defs: list[str]) -> str:
    tag = local(node.tag)
    if tag == "path":
        return render_path(node, defs)
    if tag == "group":
        return render_group(node, defs)
    if tag == "clip-path":
        # No current drawable uses clips; render children unclipped rather than drop art.
        return "".join(render_node(child, defs) for child in node)
    return ""


def vector_to_svg(path: Path) -> str | None:
    """Convert one VectorDrawable file to an SVG string; None when not a vector."""
    global _grad_counter
    _grad_counter = 0
    try:
        root = ET.parse(path).getroot()
    except ET.ParseError:
        return None
    if local(root.tag) != "vector":
        return None
    vpw = root.get(ANDROID + "viewportWidth")
    vph = root.get(ANDROID + "viewportHeight")
    if not vpw or not vph:
        return None
    defs: list[str] = []
    body = "".join(render_node(child, defs) for child in root)
    defs_svg = f"<defs>{''.join(defs)}</defs>" if defs else ""
    return (
        f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {vpw} {vph}">'
        f"{defs_svg}{body}</svg>"
    )


def main() -> int:
    icons: dict[str, str] = {}
    skipped: list[str] = []
    for xml_path in sorted(DRAWABLES.glob("*.xml")):
        svg = vector_to_svg(xml_path)
        if svg is None:
            skipped.append(xml_path.name)
            continue
        icons[xml_path.stem] = svg
    if not icons:
        print("export_icons: no vector drawables found", file=sys.stderr)
        return 1

    lines = [
        "// Generated by tools/remote-web/export_icons.py — do not edit.",
        "// Maps Android drawable names to inline SVG markup.",
        "export const ICONS = {",
    ]
    for name in sorted(icons):
        lines.append(f"  {json.dumps(name)}: {json.dumps(icons[name], ensure_ascii=False)},")
    lines.append("};")
    OUT_FILE.parent.mkdir(parents=True, exist_ok=True)
    OUT_FILE.write_text("\n".join(lines) + "\n", encoding="utf-8", newline="\n")
    print(f"export_icons: {len(icons)} icons -> {OUT_FILE}")
    if skipped:
        print(f"export_icons: skipped non-vector drawables: {', '.join(skipped)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
