#!/usr/bin/env python3
"""Tests for the deb materialization in tools/upstream.py.

Covers materialize_deb_dep() keeping the lib<name>.so alias and the
versioned libraries in build/<name>-deps/<arch>/ consistent with the
pinned deb across version upgrades and downgrades. Nothing here touches
the network: the deb bytes are assembled in memory and download() is
stubbed to write them out.
"""

import io
import sys
import tarfile
import tempfile
import unittest
from pathlib import Path
from unittest import mock

TOOLS_DIR = Path(__file__).resolve().parent
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

import upstream  # noqa: E402

PREFIX = "data/data/com.termux/files/usr/"


def make_deb(files):
    """Assemble a minimal .deb: an ar archive holding one data.tar.gz."""
    tar_buffer = io.BytesIO()
    with tarfile.open(fileobj=tar_buffer, mode="w:gz") as tar:
        for rel, content in files.items():
            info = tarfile.TarInfo(PREFIX + rel)
            info.size = len(content)
            info.type = tarfile.REGTYPE
            tar.addfile(info, io.BytesIO(content))
    tar_body = tar_buffer.getvalue()

    def ar_member(name, body):
        header = (
            name.encode().ljust(16)
            + b"0".ljust(12)
            + b"0".ljust(6)
            + b"0".ljust(6)
            + b"100644".ljust(8)
            + str(len(body)).encode().ljust(10)
            + b"`\n"
        )
        return header + body + (b"\n" if len(body) % 2 else b"")

    return (
        b"!<arch>\n"
        + ar_member("debian-binary", b"2.0\n")
        + ar_member("data.tar.gz", tar_body)
    )


class MaterializeDebDepTest(unittest.TestCase):
    def _registry(self, version):
        return {
            "name": "libtalloc",
            "kind": "termux-package",
            "files": {
                "aarch64": {
                    "url": f"https://example.invalid/libtalloc_{version}_aarch64.deb",
                    "sha256": "0" * 64,
                }
            },
        }

    def _materialize(self, tmp_path, version, deb_body):
        """Run materialize_deb_dep() for [version] with [deb_body] as its deb."""
        root = tmp_path / "root"
        cache = tmp_path / "cache"
        cache.mkdir(parents=True, exist_ok=True)

        def fake_download(url, dest, expected_sha256):
            dest.parent.mkdir(parents=True, exist_ok=True)
            dest.write_bytes(deb_body)
            return dest

        with mock.patch.object(upstream, "ROOT", root):
            with mock.patch.object(upstream, "CACHE_DIR", cache):
                with mock.patch.object(
                    upstream, "find_registry", return_value=self._registry(version)
                ):
                    with mock.patch.object(upstream, "download", side_effect=fake_download):
                        return upstream.materialize_deb_dep("libtalloc", "aarch64")

    def _libdir(self, dest):
        return dest / "lib"

    def test_upgrade_replaces_alias_and_drops_stale_library(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            deb_old = make_deb({
                "lib/libtalloc.so.2.5.0": b"lib-2.5.0",
                "include/talloc.h": b"header-2.5.0",
            })
            deb_new = make_deb({
                "lib/libtalloc.so.2.6.0": b"lib-2.6.0",
                "include/talloc.h": b"header-2.6.0",
            })

            dest = self._materialize(tmp_path, "2.5.0", deb_old)
            libdir = self._libdir(dest)
            self.assertEqual((libdir / "libtalloc.so").read_bytes(), b"lib-2.5.0")

            dest = self._materialize(tmp_path, "2.6.0", deb_new)
            libdir = self._libdir(dest)
            # The alias must follow the pinned version, not the stale copy.
            self.assertEqual((libdir / "libtalloc.so").read_bytes(), b"lib-2.6.0")
            self.assertEqual(
                (libdir / "libtalloc.so.2.6.0").read_bytes(), b"lib-2.6.0"
            )
            self.assertFalse((libdir / "libtalloc.so.2.5.0").exists())
            self.assertEqual(
                (dest / "include" / "talloc.h").read_bytes(), b"header-2.6.0"
            )

    def test_downgrade_replaces_alias_and_drops_stale_library(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            deb_old = make_deb({
                "lib/libtalloc.so.2.5.0": b"lib-2.5.0",
                "include/talloc.h": b"header-2.5.0",
            })
            deb_new = make_deb({
                "lib/libtalloc.so.2.6.0": b"lib-2.6.0",
                "include/talloc.h": b"header-2.6.0",
            })

            self._materialize(tmp_path, "2.6.0", deb_new)
            dest = self._materialize(tmp_path, "2.5.0", deb_old)
            libdir = self._libdir(dest)
            self.assertEqual((libdir / "libtalloc.so").read_bytes(), b"lib-2.5.0")
            self.assertEqual(
                (libdir / "libtalloc.so.2.5.0").read_bytes(), b"lib-2.5.0"
            )
            self.assertFalse((libdir / "libtalloc.so.2.6.0").exists())

    def test_nested_library_is_left_alone(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            deb = make_deb({
                "lib/libtalloc.so.2.6.0": b"current",
                "lib/plugins/libexample.so.1": b"nested",
            })

            dest = self._materialize(tmp_path, "2.6.0", deb)
            libdir = self._libdir(dest)
            self.assertEqual((libdir / "libtalloc.so").read_bytes(), b"current")
            # A versioned library below lib/ is not a top-level alias
            # candidate: it must be extracted as is, never followed.
            self.assertEqual(
                (libdir / "plugins" / "libexample.so.1").read_bytes(), b"nested"
            )
            self.assertFalse((libdir / "libexample.so").exists())
            self.assertFalse((libdir / "libexample.so.1").exists())

    def test_unrelated_files_in_libdir_survive(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            deb_old = make_deb({
                "lib/libtalloc.so.2.5.0": b"lib-2.5.0",
            })
            deb_new = make_deb({
                "lib/libtalloc.so.2.6.0": b"lib-2.6.0",
            })

            dest = self._materialize(tmp_path, "2.5.0", deb_old)
            libdir = self._libdir(dest)
            # A file that is not a versioned libtalloc must be left alone.
            (libdir / "libtalloc.pc").write_bytes(b"pc")
            (libdir / "other.so.9").write_bytes(b"other")

            dest = self._materialize(tmp_path, "2.6.0", deb_new)
            libdir = self._libdir(dest)
            self.assertEqual((libdir / "libtalloc.so").read_bytes(), b"lib-2.6.0")
            self.assertEqual((libdir / "libtalloc.pc").read_bytes(), b"pc")
            self.assertEqual((libdir / "other.so.9").read_bytes(), b"other")


if __name__ == "__main__":
    unittest.main()
