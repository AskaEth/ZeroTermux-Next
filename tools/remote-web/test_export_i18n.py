#!/usr/bin/env python3
"""Unit tests for export_i18n.py: unescaping, format conversion, plurals, rendering."""

from __future__ import annotations

import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import export_i18n


class UnescapeTests(unittest.TestCase):
    def test_plain(self):
        self.assertEqual(export_i18n.unescape_android("Hello"), "Hello")

    def test_quoted_keeps_edge_spaces(self):
        self.assertEqual(export_i18n.unescape_android('" padded "'), " padded ")

    def test_unquoted_trims(self):
        self.assertEqual(export_i18n.unescape_android("  padded  "), "padded")

    def test_escapes(self):
        self.assertEqual(export_i18n.unescape_android(r"it\'s a \"test\" \\ path"), "it's a \"test\" \\ path")

    def test_newline_tab_unicode(self):
        self.assertEqual(export_i18n.unescape_android(r"a\nb\tc"), "a\nb\tc")
        self.assertEqual(export_i18n.unescape_android(r"snowman: \u2603"), "snowman: ☃")

    def test_unknown_escape_keeps_backslash(self):
        self.assertEqual(export_i18n.unescape_android(r"a\qb"), "a\\qb")


class FormatTests(unittest.TestCase):
    def test_positional(self):
        self.assertEqual(export_i18n.convert_formats("Edit %1$s now"), "Edit {1} now")
        self.assertEqual(export_i18n.convert_formats("%2$s of %1$d"), "{2} of {1}")

    def test_sequential(self):
        self.assertEqual(export_i18n.convert_formats("%s %d"), "{1} {2}")

    def test_mixed_positional_and_sequential(self):
        self.assertEqual(export_i18n.convert_formats("%1$s and %s"), "{1} and {1}")

    def test_percent_escape(self):
        self.assertEqual(export_i18n.convert_formats("100%% sure %s"), "100% sure {1}")

    def test_percent_before_format(self):
        self.assertEqual(export_i18n.convert_formats("%% %1$d%%"), "% {1}%")

    def test_lone_percent_untouched(self):
        self.assertEqual(export_i18n.convert_formats("50% off"), "50% off")


class ParseTests(unittest.TestCase):
    def write_xml(self, directory: Path, text: str) -> Path:
        path = directory / "strings.xml"
        path.write_text(text, encoding="utf-8")
        return path

    def test_strings_and_plurals(self):
        with tempfile.TemporaryDirectory() as tmp:
            xml = """<?xml version="1.0" encoding="utf-8"?>
<resources>
    <string name="plain">Hello</string>
    <string name="with_arg">Edit %1$s</string>
    <string name="app_name" translatable="false">ZeroTermux</string>
    <plurals name="count">
        <item quantity="one">%1$d item</item>
        <item quantity="other">%1$d items</item>
    </plurals>
    <plurals name="only_other">
        <item quantity="other">%d things</item>
    </plurals>
</resources>"""
            entries = export_i18n.parse_strings(self.write_xml(Path(tmp), xml))
        self.assertEqual(entries["plain"], "Hello")
        self.assertEqual(entries["with_arg"], "Edit {1}")
        self.assertEqual(entries["app_name"], "ZeroTermux")
        self.assertEqual(entries["count"], {"one": "{1} item", "other": "{1} items"})
        self.assertEqual(entries["only_other"], {"other": "{1} things"})

    def test_escapes_in_xml(self):
        with tempfile.TemporaryDirectory() as tmp:
            xml = """<?xml version="1.0" encoding="utf-8"?>
<resources>
    <string name="quoted">" spaced "</string>
    <string name="escaped">it\\'s fine</string>
    <string name="entity">fish &amp; chips &lt;ok&gt;</string>
</resources>"""
            entries = export_i18n.parse_strings(self.write_xml(Path(tmp), xml))
        self.assertEqual(entries["quoted"], " spaced ")
        self.assertEqual(entries["escaped"], "it's fine")
        self.assertEqual(entries["entity"], "fish & chips <ok>")

    def test_missing_file(self):
        self.assertEqual(export_i18n.parse_strings(Path("/nonexistent/strings.xml")), {})


class RenderTests(unittest.TestCase):
    def test_render_is_valid_js_module(self):
        entries = {"a": "x{1}", "b": {"one": "{1} s", "other": "{1} p"}}
        text = export_i18n.render_pack(entries)
        self.assertTrue(text.startswith("// Generated"))
        self.assertIn('export default {', text)
        self.assertIn('"a": "x{1}"', text)
        self.assertIn('"b": {"one": "{1} s", "other": "{1} p"}', text)
        # Every line must be parseable JSON-ish JS: check quotes are escaped.
        tricky = export_i18n.render_pack({"q": 'say "hi" \\ {2}'})
        self.assertIn('"q": "say \\"hi\\" \\\\ {2}"', tricky)


class GlossaryTests(unittest.TestCase):
    def test_reads_the_phone_glossary_in_order(self):
        source = 'x\nprivate val Glossary = listOf(\n    "发行版", "插件",\n    "配对码",\n)\nprivate val y = 1\n'
        self.assertEqual(export_i18n.parse_glossary(source), ["发行版", "插件", "配对码"])

    def test_missing_glossary_fails(self):
        with self.assertRaises(ValueError):
            export_i18n.parse_glossary("private val Other = listOf()\n")

    def test_real_glossary_exports(self):
        terms = export_i18n.parse_glossary(export_i18n.TEXT_WRAPPING.read_text(encoding="utf-8"))
        self.assertIn("插件", terms)
        rendered = export_i18n.render_glossary(terms)
        self.assertTrue(rendered.startswith("// Generated"))
        self.assertIn('"插件"', rendered)


if __name__ == "__main__":
    unittest.main()
