"""Shared helper for Linux namespace regression tests of ruri."""

import os
from pathlib import Path
import subprocess
import sys
import tempfile


UNSHARE_ARGS = ("unshare", "--user", "--map-root-user", "--mount", "--pid", "--net", "--ipc",
                "--uts", "--cgroup", "--fork", "--kill-child", "--mount-proc", "--propagation", "private")

# util-linux diagnostics under LC_ALL=C that mean the runner lacks the capability;
# anything else (misspelled option, unknown failure) must fail the test.
_CAPABILITY_ERRORS = ("operation not permitted", "permission denied",
                      "function not implemented", "no space left on device")


def _net_ns() -> str:
    try:
        return os.readlink("/proc/self/ns/net")
    except OSError as e:
        raise RuntimeError("cannot read /proc/self/ns/net") from e


def require_isolated_net_namespace() -> None:
    """Inside the namespace, prove the network namespace differs from the host."""
    host = os.environ.get("ZT_HOST_NET_NS")
    if not host:
        raise RuntimeError("host network namespace id was not passed")
    if _net_ns() == host:
        raise RuntimeError("expected an isolated network namespace")


def build_ruri_and_probe(base: Path, guest_source: str) -> tuple[Path, Path]:
    """Compile ruri from the pinned upstream source and the static guest probe."""
    import upstream

    reg = upstream.find_registry("ruri")
    archive = upstream.download(
        upstream.codeload_tarball_url(upstream.github_repo(reg["source"]), reg["commit"]),
        upstream.CACHE_DIR / ("ruri-" + reg["commit"][:12] + ".tar.gz"),
        reg["tarball_sha256"],
    )
    src = upstream.extract_git_source(archive, base / "source")
    upstream.apply_patches("ruri", src)
    spec = upstream.GIT_SOURCE_BUILD["ruri"]
    binary, probe = base / "ruri", base / "probe"
    subprocess.run(["gcc", "-static", "-O2", "-w", *("-D" + d for d in spec["defines"]),
                    *sorted(src.glob("src/**/*.c")), "-o", binary], check=True)
    subprocess.run(["gcc", "-static", "-x", "c", "-", "-o", probe],
                   input=guest_source, text=True, check=True)
    return binary, probe


def run_in_isolated_namespace(script_path: Path, binary: Path, probe: Path, *, timeout: int) -> bool:
    """Probe runner namespace support with `true`, then run script --inside.

    Returns False only when the probe proves missing namespace capability;
    every other failure raises.
    """
    if sys.platform != "linux":
        print(f"SKIP: Linux namespaces unavailable on {sys.platform}")
        return False
    try:
        probe_res = subprocess.run([*UNSHARE_ARGS, "true"], capture_output=True, text=True,
                                   timeout=10, env={**os.environ, "LC_ALL": "C"})
    except FileNotFoundError:
        print("SKIP: unshare command not found on runner")
        return False
    if probe_res.returncode != 0:
        stderr = (probe_res.stderr or "").lower()
        if any(e in stderr for e in _CAPABILITY_ERRORS):
            print(f"SKIP: unprivileged namespaces unavailable ({probe_res.stderr.strip()})")
            return False
        probe_res.check_returncode()
    env = {**os.environ, "ZT_HOST_NET_NS": _net_ns()}
    subprocess.run([*UNSHARE_ARGS, sys.executable, str(script_path.resolve()), "--inside",
                    str(binary), str(probe)], check=True, timeout=timeout, env=env)
    return True


def run_ruri_namespace_test(script_path: Path, guest_source: str, *, prefix: str, timeout: int) -> None:
    """Build ruri + guest probe, then execute the namespace test."""
    with tempfile.TemporaryDirectory(prefix=prefix) as tmp:
        binary, probe = build_ruri_and_probe(Path(tmp), guest_source)
        run_in_isolated_namespace(script_path, binary, probe, timeout=timeout)
