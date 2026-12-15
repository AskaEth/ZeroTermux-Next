#!/usr/bin/env python3
"""Tests for tools/upstream.py apply_patches inside an outer git repository."""

import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

TOOLS_DIR = Path(__file__).resolve().parent
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

import upstream  # noqa: E402


class ApplyPatchesTest(unittest.TestCase):
    def _init_outer_repo(self, repo_dir: Path) -> Path:
        repo_dir.mkdir(parents=True, exist_ok=True)
        subprocess.run(
            ["git", "init"],
            cwd=repo_dir,
            check=True,
            capture_output=True,
            text=True,
        )
        src_dir = repo_dir / "build" / "src"
        (src_dir / "lib").mkdir(parents=True, exist_ok=True)
        (src_dir / "lib" / "f.txt").write_text("old\n", encoding="utf-8", newline="\n")
        return src_dir

    def test_apply_patches_modifies_file_inside_outer_git_repo(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            src_dir = self._init_outer_repo(tmp_path / "repo")
            patch_dir = tmp_path / "patches" / "demo"
            patch_dir.mkdir(parents=True, exist_ok=True)
            (patch_dir / "0001-update.patch").write_text(
                "diff --git a/lib/f.txt b/lib/f.txt\n"
                "--- a/lib/f.txt\n"
                "+++ b/lib/f.txt\n"
                "@@ -1 +1 @@\n"
                "-old\n"
                "+new\n",
                encoding="utf-8",
                newline="\n",
            )

            with mock.patch.object(upstream, "PATCHES_DIR", tmp_path / "patches"):
                upstream.apply_patches("demo", src_dir)

            self.assertEqual(
                (src_dir / "lib" / "f.txt").read_text(encoding="utf-8"),
                "new\n",
            )

    def test_apply_patches_fails_when_patch_does_not_apply(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            src_dir = self._init_outer_repo(tmp_path / "repo")
            patch_dir = tmp_path / "patches" / "demo"
            patch_dir.mkdir(parents=True, exist_ok=True)
            (patch_dir / "0001-mismatch.patch").write_text(
                "diff --git a/lib/f.txt b/lib/f.txt\n"
                "--- a/lib/f.txt\n"
                "+++ b/lib/f.txt\n"
                "@@ -1 +1 @@\n"
                "-nonexistent\n"
                "+new\n",
                encoding="utf-8",
                newline="\n",
            )

            with mock.patch.object(upstream, "PATCHES_DIR", tmp_path / "patches"):
                with self.assertRaises(upstream.UpstreamError) as ctx:
                    upstream.apply_patches("demo", src_dir)

            self.assertIn("0001-mismatch.patch", str(ctx.exception))

    def test_apply_patches_fails_when_reverse_check_fails(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            src_dir = self._init_outer_repo(tmp_path / "repo")
            patch_dir = tmp_path / "patches" / "demo"
            patch_dir.mkdir(parents=True, exist_ok=True)
            (patch_dir / "0001-noop.patch").write_text(
                "diff --git a/lib/f.txt b/lib/f.txt\n"
                "--- a/lib/f.txt\n"
                "+++ b/lib/f.txt\n"
                "@@ -1 +1 @@\n"
                "-old\n"
                "+new\n",
                encoding="utf-8",
                newline="\n",
            )

            # Simulate git apply silently exiting 0 without changing the file.
            fake_apply = subprocess.CompletedProcess(
                args=["git", "apply"], returncode=0, stdout="", stderr=""
            )
            fake_reverse = subprocess.CompletedProcess(
                args=["git", "apply", "--check", "--reverse"],
                returncode=1,
                stdout="",
                stderr="error: patch does not apply",
            )
            with mock.patch.object(upstream, "PATCHES_DIR", tmp_path / "patches"):
                with mock.patch.object(
                    upstream.subprocess,
                    "run",
                    side_effect=[fake_apply, fake_reverse],
                ):
                    with self.assertRaises(upstream.UpstreamError) as ctx:
                        upstream.apply_patches("demo", src_dir)

            self.assertIn("0001-noop.patch", str(ctx.exception))


if __name__ == "__main__":
    unittest.main()
