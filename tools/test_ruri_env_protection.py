"""Linux regression test for .rurienv read-only private bind protection.

Run: python3 tools/test_ruri_env_protection.py

Requires util-linux user namespaces, git, GCC and static libc. No phone, su,
Android SDK or real shared storage. Uses a disposable tmpfs only.
"""

import fcntl
import os
from pathlib import Path
import struct
import subprocess
import sys
import tempfile


FS_IOC_GETFLAGS = 0x80086601
FS_IMMUTABLE_FL = 0x00000010

GUEST = r"""
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

#include <sys/statvfs.h>

static int verify_protected(void) {
    if (access("/.rurienv", R_OK) != 0) {
        fprintf(stderr, "cannot read /.rurienv: %s\n", strerror(errno));
        return 1;
    }
    int fd = open("/.rurienv", O_WRONLY);
    if (fd >= 0) {
        close(fd);
        fprintf(stderr, "/.rurienv is unexpectedly writable\n");
        return 2;
    }
    if (errno != EROFS) {
        fprintf(stderr, "expected EROFS on write, got %d (%s)\n", errno, strerror(errno));
        return 3;
    }
    if (unlink("/.rurienv") == 0) {
        fprintf(stderr, "unlinked /.rurienv inside guest\n");
        return 4;
    }
    if (errno != EBUSY && errno != EROFS) {
        fprintf(stderr, "expected EBUSY/EROFS on unlink, got %d (%s)\n", errno, strerror(errno));
        return 5;
    }
    if (rename("/.rurienv", "/.rurienv.hacked") == 0) {
        fprintf(stderr, "renamed /.rurienv inside guest\n");
        return 6;
    }
    if (errno != EBUSY && errno != EROFS) {
        fprintf(stderr, "expected EBUSY/EROFS on rename, got %d (%s)\n", errno, strerror(errno));
        return 7;
    }
    struct statvfs fs;
    if (statvfs("/.rurienv", &fs) || !(fs.f_flag & ST_RDONLY)) {
        fprintf(stderr, "/.rurienv is not a read-only mount in the guest\n");
        return 8;
    }
    return 0;
}

int main(int argc, char **argv) {
    if (argc > 1 && access("/shared/marker", R_OK)) return 10;
    if (argc > 2) {
        if (access("/plugin/script", R_OK)) return 11;
        int fd = open("/plugin/script", O_WRONLY);
        if (fd >= 0 || errno != EROFS) return 12;
        if (access("/plugin-data/request", R_OK)) return 13;
        if (creat("/plugin-data/result", 0600) < 0) return 14;
    }
    int rc = verify_protected();
    if (rc != 0) {
        return rc;
    }
    puts("guest-protected");
    fflush(stdout);
    if (getchar() != 'x') {
        return 9;
    }
    // Re-verify before exit so concurrent sessions cannot detach an older instance's bind mount.
    return verify_protected();
}
"""


def require(ok, reason):
    if not ok:
        raise RuntimeError(reason)


def check_parent_no_rurienv_mount(root):
    rurienv = str(root / ".rurienv")
    for line in Path("/proc/self/mountinfo").read_text().splitlines():
        target = line.split()[4]
        require(target != rurienv, f".rurienv mount leaked to host namespace: {target}")


def check_not_immutable(path):
    fd = os.open(path, os.O_RDONLY)
    try:
        buf = bytearray(8)
        try:
            fcntl.ioctl(fd, FS_IOC_GETFLAGS, buf)
        except OSError:
            return
        flags = struct.unpack("i", buf[:4])[0]
        require((flags & FS_IMMUTABLE_FL) == 0, ".rurienv unexpectedly has FS_IMMUTABLE_FL")
    finally:
        os.close(fd)


def run_guest_session(args, root, hold_open=True):
    proc = subprocess.Popen(args, stdin=subprocess.PIPE, stdout=subprocess.PIPE)
    try:
        line = proc.stdout.readline()
        require(line == b"guest-protected\n", f"guest protection check failed: {line!r}")
        check_parent_no_rurienv_mount(root)
        check_not_immutable(root / ".rurienv")
        if not hold_open:
            proc.communicate(b"x", timeout=5)
            require(proc.returncode == 0, f"guest exited with {proc.returncode}")
            return None
        return proc
    except Exception:
        proc.kill()
        proc.wait(timeout=5)
        raise


def finish_guest(proc):
    try:
        proc.communicate(b"x", timeout=5)
        require(proc.returncode == 0, f"guest exited with {proc.returncode}")
    except Exception:
        proc.kill()
        proc.wait(timeout=5)
        raise


def check_in_namespace(engine, probe):
    require(os.getpid() == 1 and os.getuid() == 0, "expected fresh PID and user namespace")
    files = [Path(p).read_bytes() for p in [engine, probe]]
    subprocess.run(["mount", "-t", "tmpfs", "-o", "size=32m", "tmpfs", "/tmp"], check=True)
    os.chdir("/tmp")

    # 1. Plain chroot: first launch, concurrent session, host-side unlink (pm clear simulation).
    root = Path("/tmp/plain/rootfs")
    root.mkdir(parents=True)
    Path("engine").write_bytes(files[0])
    Path("engine").chmod(0o700)
    (root / "probe").write_bytes(files[1])
    (root / "probe").chmod(0o700)

    flags = [arg for controller in ("cpuset", "pids", "io", "freezer", "memory", "cpupercent")
             for arg in ("--set-flag", f"no_{controller}_cgroup")]
    plain_args = ["./engine", *flags, str(root), "/probe"]
    p1 = run_guest_session(plain_args, root, hold_open=True)
    try:
        run_guest_session(plain_args, root, hold_open=False)
    finally:
        finish_guest(p1)
    check_parent_no_rurienv_mount(root)
    require((root / ".rurienv").is_file(), "expected .rurienv on host")
    (root / ".rurienv").unlink()

    # 2. Symlink safety: a pre-existing symlink at .rurienv must not be followed on write.
    decoy = Path("/tmp/decoy")
    decoy.write_text("keep-me")
    (root / ".rurienv").symlink_to(decoy)
    rejected = subprocess.run(plain_args, input=b"x", capture_output=True, timeout=8)
    require(rejected.returncode != 0 and b"not a regular file" in rejected.stderr,
            "a symlink in place of the tracking record must prevent launch")
    require(decoy.read_text() == "keep-me", "ruri followed .rurienv symlink on write")
    require((root / ".rurienv").is_symlink(), "unexpected change to the rejected record")
    (root / ".rurienv").unlink()

    # 3. Unshare (-u): first launch + join_ns reuse + ruri -U cleanup.
    uroot = Path("/tmp/unshare/rootfs")
    uroot.mkdir(parents=True)
    (uroot / "probe").write_bytes(files[1])
    (uroot / "probe").chmod(0o700)
    for source, name in (("shared", "marker"), ("plugin", "script"), ("plugin-data", "request")):
        Path(source).mkdir()
        Path(source, name).touch()
    common = ["./engine", "-u", *flags, "-m", "BIND:/tmp/shared", "/shared"]
    unshare_args = [*common, str(uroot), "/probe", "shared"]
    u1 = run_guest_session(unshare_args, uroot, hold_open=True)
    try:
        joined = [*common, "-M", "BIND:/tmp/plugin", "/plugin",
                  "-m", "BIND:/tmp/plugin-data", "/plugin-data", str(uroot), "/probe", "shared", "plugin"]
        run_guest_session(joined, uroot, hold_open=False)
        require(Path("plugin-data/result").exists(), "joined data bind did not receive output")
        for item in ("shared/marker", "plugin/script", "plugin-data/result"):
            require(not (uroot / item).exists(), f"guest binding visible from parent: {item}")
    finally:
        finish_guest(u1)
    subprocess.run(["./engine", "-U", str(uroot)], check=True)
    require(not (uroot / ".rurienv").exists(), "ruri -U did not remove .rurienv")
    check_parent_no_rurienv_mount(uroot)
    print("PASS: .rurienv protected in plain chroot and -u, and removable by host")


def main():
    import upstream

    reg = upstream.find_registry("ruri")
    archive = upstream.download(
        upstream.codeload_tarball_url(upstream.github_repo(reg["source"]), reg["commit"]),
        upstream.CACHE_DIR / ("ruri-" + reg["commit"][:12] + ".tar.gz"),
        reg["tarball_sha256"],
    )
    with tempfile.TemporaryDirectory(prefix="zt-ruri-env-test-") as tmp:
        base = Path(tmp)
        src = upstream.extract_git_source(archive, base / "source")
        upstream.apply_patches("ruri", src)
        spec = upstream.GIT_SOURCE_BUILD["ruri"]
        binary, probe = base / "ruri", base / "probe"
        subprocess.run(["gcc", "-static", "-O2", "-w", *["-D" + d for d in spec["defines"]],
                        *sorted(src.glob("src/**/*.c")), "-o", binary], check=True)
        subprocess.run(["gcc", "-static", "-x", "c", "-", "-o", probe],
                       input=GUEST, text=True, check=True)
        subprocess.run(["unshare", "--user", "--map-root-user", "--mount", "--pid", "--net", "--ipc", "--uts", "--cgroup",
                        "--fork", "--kill-child", "--mount-proc", "--propagation", "private",
                        sys.executable, Path(__file__).resolve(), "--inside", binary, probe],
                       check=True, timeout=30)


if __name__ == "__main__":
    if len(sys.argv) == 4 and sys.argv[1] == "--inside":
        check_in_namespace(sys.argv[2], sys.argv[3])
    elif len(sys.argv) == 1:
        main()
    else:
        raise SystemExit("run without arguments")
