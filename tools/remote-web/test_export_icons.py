#!/usr/bin/env python3
"""Unit tests for export_icons.py: vector conversion, colors, transforms, gradients."""

from __future__ import annotations

import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import export_icons


def write_vector(directory: Path, name: str, body: str) -> Path:
    path = directory / f"{name}.xml"
    path.write_text(body, encoding="utf-8")
    return path


HEADER = '<?xml version="1.0" encoding="utf-8"?>\n'
NS = 'xmlns:android="http://schemas.android.com/apk/res/android"'


class VectorTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.dir = Path(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def test_simple_path(self):
        xml = f"""{HEADER}<vector {NS} android:width="24dp" android:height="24dp"
    android:viewportWidth="24" android:viewportHeight="24">
    <path android:fillColor="#FF333333" android:pathData="M4 4h16v16H4z" />
</vector>"""
        svg = export_icons.vector_to_svg(write_vector(self.dir, "ic_test", xml))
        self.assertIsNotNone(svg)
        self.assertIn('viewBox="0 0 24 24"', svg)
        self.assertIn('fill="currentColor"', svg)
        self.assertIn('d="M4 4h16v16H4z"', svg)

    def test_evenodd_and_real_color(self):
        xml = f"""{HEADER}<vector {NS} android:viewportWidth="10" android:viewportHeight="10">
    <path android:fillColor="#FFA80030" android:fillType="evenOdd" android:pathData="M0 0h10v10H0z" />
</vector>"""
        svg = export_icons.vector_to_svg(write_vector(self.dir, "logo_x", xml))
        self.assertIn('fill="#A80030"', svg)
        self.assertIn('fill-rule="evenodd"', svg)

    def test_stroke(self):
        xml = f"""{HEADER}<vector {NS} android:viewportWidth="24" android:viewportHeight="24">
    <path android:strokeColor="#FFFFFFFF" android:strokeWidth="1.7"
        android:strokeLineCap="round" android:strokeLineJoin="round" android:pathData="M0 0L24 24" />
</vector>"""
        svg = export_icons.vector_to_svg(write_vector(self.dir, "s", xml))
        self.assertIn('fill="none"', svg)
        self.assertIn('stroke="#FFFFFF"', svg)
        self.assertIn('stroke-width="1.7"', svg)
        self.assertIn('stroke-linecap="round"', svg)
        self.assertIn('stroke-linejoin="round"', svg)

    def test_group_transform(self):
        xml = f"""{HEADER}<vector {NS} android:viewportWidth="24" android:viewportHeight="24">
    <group android:translateX="1" android:translateY="2" android:scaleX="0.5" android:scaleY="0.5">
        <path android:fillColor="#FF333333" android:pathData="M0 0h1v1H0z" />
    </group>
</vector>"""
        svg = export_icons.vector_to_svg(write_vector(self.dir, "g", xml))
        self.assertIn('transform="translate(1 2) scale(0.5 0.5)"', svg)
        self.assertIn("<g", svg)

    def test_gradient(self):
        xml = f"""{HEADER}<vector {NS} xmlns:aapt="http://schemas.android.com/aapt"
    android:viewportWidth="10" android:viewportHeight="10">
    <path android:pathData="M0 0h10v10H0z">
        <aapt:attr name="android:fillColor">
            <gradient android:type="linear" android:startX="0" android:startY="0"
                android:endX="10" android:endY="10"
                android:startColor="#FFA0C597" android:endColor="#FF82B37A" />
        </aapt:attr>
    </path>
</vector>"""
        svg = export_icons.vector_to_svg(write_vector(self.dir, "grad", xml))
        self.assertIn("<defs>", svg)
        self.assertIn('fill="url(#g1)"', svg)
        self.assertIn("linearGradient", svg)
        self.assertIn('stop-color="#A0C597"', svg)
        self.assertIn('stop-color="#82B37A"', svg)

    def test_non_vector_skipped(self):
        xml = f"""{HEADER}<adaptive-icon {NS}>
    <background android:drawable="@color/ic_launcher_background"/>
</adaptive-icon>"""
        self.assertIsNone(export_icons.vector_to_svg(write_vector(self.dir, "ic_launcher", xml)))

    def test_svg_is_well_formed(self):
        xml = f"""{HEADER}<vector {NS} android:viewportWidth="24" android:viewportHeight="24">
    <group android:translateY="1"><path android:fillColor="#FF333333" android:pathData="M0 0h1v1H0z"/></group>
    <path android:fillColor="#FF000000" android:pathData="M2 2h2v2H2z"/>
</vector>"""
        svg = export_icons.vector_to_svg(write_vector(self.dir, "ok", xml))
        ET.fromstring(svg)  # raises when malformed


if __name__ == "__main__":
    unittest.main()
