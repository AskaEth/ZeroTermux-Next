"""Linux regression test for chroot binds. Run python3 tools/test_ruri_mounts.py.

Requires util-linux user namespaces, git, GCC and static libc. No phone, su,
Android SDK or real shared storage. Only a marker in a disposable tmpfs.
"""

import os
from pathlib import Path
import subprocess
import sys
import tempfile


GUEST = r"""
#include <stdio.h>
#include <unistd.h>

int main(void) {
    if (access("/guest-only", F_OK) || access("/sdcard/marker", F_OK)) return 1;
    puts("guest-ready");
    fflush(stdout);
    return getchar() == 'x' ? 0 : 2;
}
"""


def require(ok, reason):
    if not ok:
        raise RuntimeError(reason)


def check_parent(root):
    # st_dev and symlink checks both miss a same-filesystem bind.
    require(not (root / "sdcard/marker").exists(), "shared file visible below app data")
    for line in Path("/proc/self/mountinfo").read_text().splitlines():
        target = line.split()[4]
        require(target != str(root) and not target.startswith(str(root) + "/"),
                f"chroot mount leaked to parent: {target}")


def check_in_namespace(engine, probe):
    require(os.getpid() == 1 and os.getuid() == 0, "expected a fresh PID and user namespace")
    require(Path("/proc/self/uid_map").read_text().split()[2:] == ["1"], "expected one mapped UID")
    files = [Path(p).read_bytes() for p in [engine, probe]]
    subprocess.run(["mount", "-t", "tmpfs", "-o", "size=32m", "tmpfs", "/tmp"], check=True)
    os.chdir("/tmp")
    root = Path("/tmp/app/rootfs")
    (root / "sdcard").mkdir(parents=True)
    (root / "guest-only").touch()
    Path("shared").mkdir()
    Path("shared/marker").touch()
    for path, data in zip([Path("engine"), root / "probe"], files):
        path.write_bytes(data)
        path.chmod(0o700)
    subprocess.run(["mount", "--bind", "app", "app"], check=True)
    subprocess.run(["mount", "--make-shared", "app"], check=True)
    # Plain chroot, with the normal -m code but no /dev, /sys or /proc setup.
    args = ["./engine", "-j", "--set-flag", "no_cgroup",
            "-m", "BIND:/tmp/shared", "/sdcard", str(root), "/probe"]
    with subprocess.Popen(args, stdin=subprocess.PIPE, stdout=subprocess.PIPE) as child:
        try:
            require(child.stdout.readline() == b"guest-ready\n", "guest could not read the bind")
            check_parent(root)
        finally:
            child.communicate(b"x", timeout=5)
        require(child.returncode == 0, "guest did not exit normally")
    check_parent(root)
    print("PASS: guest read the marker, no mounts in parent during or after the session")


def main():
    import upstream

    reg = upstream.find_registry("ruri")
    archive = upstream.download(
        upstream.codeload_tarball_url(upstream.github_repo(reg["source"]), reg["commit"]),
        upstream.CACHE_DIR / ("ruri-" + reg["commit"][:12] + ".tar.gz"),
        reg["tarball_sha256"],
    )
    with tempfile.TemporaryDirectory(prefix="zt-ruri-test-") as tmp:
        base = Path(tmp)
        src = upstream.extract_git_source(archive, base / "source")
        upstream.apply_patches("ruri", src)
        spec = upstream.GIT_SOURCE_BUILD["ruri"]
        binary, probe = base / "ruri", base / "probe"
        subprocess.run(["gcc", "-static", "-O2", "-w", *["-D" + d for d in spec["defines"]],
                        *sorted(src.glob("src/**/*.c")), "-o", binary], check=True)
        subprocess.run(["gcc", "-static", "-x", "c", "-", "-o", probe],
                       input=GUEST, text=True, check=True)
        subprocess.run(["unshare", "--user", "--map-root-user", "--mount", "--pid",
                        "--fork", "--kill-child", "--mount-proc", "--propagation", "private",
                        sys.executable, Path(__file__).resolve(), "--inside", binary, probe],
                       check=True, timeout=20)


if __name__ == "__main__":
    if len(sys.argv) == 4 and sys.argv[1] == "--inside":
        check_in_namespace(sys.argv[2], sys.argv[3])
    elif len(sys.argv) == 1:
        main()
    else:
        raise SystemExit("run without arguments")
