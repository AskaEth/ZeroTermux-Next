#!/usr/bin/env python3
"""Device-side regression for termux-su.sh over adb.

Default mode runs unprivileged checks only: under /system/bin/sh (mksh), it exercises
app/src/main/assets/termux-su/termux-su.sh with fake su and fake root fixtures aligned
with TermuxSuScriptTest.kt, without invoking real su or requesting authorization.
Pass --probe-su explicitly to classify the device's real su; unverified, unauthorized,
manager-less, or AOSP setuid su states never pass.

Usage: python3 tools/su_check.py [--serial SERIAL] [--timeout SECONDS] [--probe-su]
Exit: 0 when all enabled checks passed, 1 on failure/unverified --probe-su, 2 on setup error.
"""

import argparse
import os
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import sys
import tempfile

ASSET = Path(__file__).resolve().parent.parent / "app/src/main/assets/termux-su/termux-su.sh"
DEVICE_TMP_TEMPLATE = "/data/local/tmp/zt-su-check.XXXXXXXXXX"
DEVICE_DIR_RE = re.compile(r"^/data/local/tmp/zt-su-check\.[A-Za-z0-9_-]{6,64}$")
ENV_DIR = "/data/user/0/dev.zerotermux/files/environments/7"
SU_ENV_PATH = "/debug_ramdisk:/sbin:/sbin/su:/su/bin:/su/xbin:/system/bin:/system/xbin"
SU_ENV = {"PATH": SU_ENV_PATH, "HOME": "/data/data/com.termux/files/home", "TERM": "xterm-256color"}
QUOTING_ARGS = ["-c", "printf '%s|' \"it's\" 'a b' '$HOME'", "", "'", "--", "-i x", "\\n"]

PROBE_SCRIPT = r"""#!/system/bin/sh
out_dir=$1
[ -d "$out_dir" ] || exit 2
fact() { printf 'FACT %s\n' "$1"; }
fact "abi=$(getprop ro.product.cpu.abi 2>/dev/null)"
fact "qemu=$(getprop ro.kernel.qemu 2>/dev/null)$(getprop ro.boot.qemu 2>/dev/null)"
fact "characteristics=$(getprop ro.build.characteristics 2>/dev/null)"
fact "sdk=$(getprop ro.build.version.sdk 2>/dev/null)"
mgrs=$(pm list packages 2>/dev/null | grep -Ei 'kernelsu|ksunext|sukisu|magisk|apatch' | sed 's/^package://' | tr '\n' ' ' | sed 's/ $//')
fact "managers=${mgrs:-none}"
spath=
OLDIFS=$IFS; IFS=:
for d in $PATH; do [ -n "$d" ] && [ -f "$d/su" ] && { spath=$d/su; break; }; done
IFS=$OLDIFS
[ -z "$spath" ] && [ -f /debug_ramdisk/su ] && spath=/debug_ramdisk/su
fact "resolved-su=${spath:-none}"
if [ -n "$spath" ]; then
	printf 'id\nexit\n' > "$out_dir/probe-stdin"
	probe_one() {
		lbl=$1; shift; out="$out_dir/probe-$lbl.out"; : > "$out"
		"$@" < "$out_dir/probe-stdin" > "$out" 2>&1 &
		pid=$!; waited=0; timedout=0
		while [ -d "/proc/$pid" ]; do
			stline=$(cat "/proc/$pid/stat" 2>/dev/null)
			case $stline in *\)*) st=${stline##*) }; st=${st%% *}; case $st in Z|X) break ;; esac ;; esac
			waited=$((waited + 1))
			if [ "$waited" -ge 25 ]; then kill -9 "$pid" 2>/dev/null; timedout=1; break; fi
			sleep 1
		done
		wait "$pid" 2>/dev/null; rc=$?; [ "$timedout" -eq 1 ] && rc=124
		grants=no; grep -q '^uid=0' "$out" && grants=yes
		fact "probe.$lbl.rc=$rc"
		fact "probe.$lbl.timeout=$timedout"
		fact "probe.$lbl.grants=$grants"
		fact "probe.$lbl.head=$(head -n 1 "$out" | tr '\n' ' ' | cut -c1-160)"
	}
	probe_one direct env "$spath"
	probe_one shell "$spath"
	probe_one aosp env "$spath" 0 id
fi
printf 'PROBE_DONE=1\n'
"""


def die(message: str, code: int = 2) -> None:
    print(message, file=sys.stderr)
    sys.exit(code)


def validate_device_dir(raw: str) -> str:
    """Accept only a single-line mktemp directory directly under /data/local/tmp."""
    lines = [line.strip() for line in raw.splitlines() if line.strip()]
    if len(lines) != 1 or not DEVICE_DIR_RE.fullmatch(lines[0]):
        raise ValueError(f"refusing unexpected device directory: {raw!r}")
    return lines[0]


def find_adb() -> str:
    adb = shutil.which("adb")
    if adb:
        return adb
    exe = "adb.exe" if os.name == "nt" else "adb"
    for var in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        root = os.environ.get(var)
        if root and (candidate := Path(root) / "platform-tools" / exe).exists():
            return str(candidate)
    die("adb not found on PATH and no ANDROID_HOME/ANDROID_SDK_ROOT platform-tools")


def parse_adb_devices(output: str) -> list[str]:
    return [
        parts[0]
        for raw in output.splitlines()
        if (line := raw.strip()) and not line.startswith("List of devices")
        and len(parts := line.split()) >= 2 and parts[1] == "device"
    ]


def resolve_serial(adb_path: str, requested: str | None) -> str:
    if requested is not None:
        return requested.strip() or die("empty --serial value")
    res = subprocess.run([adb_path, "devices"], capture_output=True, timeout=30)
    if res.returncode != 0:
        die(f"adb devices failed: {res.stderr.decode(errors='replace').strip()}")
    serials = parse_adb_devices(res.stdout.decode(errors="replace"))
    if not serials:
        die("no online adb device found")
    if len(serials) > 1:
        die(f"multiple adb devices attached ({', '.join(serials)}); pass --serial")
    return serials[0]


def adb_run(adb_path: str, serial: str, *args: str, timeout: int = 60) -> subprocess.CompletedProcess:
    if not serial or not serial.strip():
        raise ValueError("adb serial is required")
    return subprocess.run([adb_path, "-s", serial, *args], capture_output=True, timeout=timeout)


def create_device_dir(adb_path: str, serial: str) -> str:
    res = adb_run(adb_path, serial, "shell", f"mktemp -d {DEVICE_TMP_TEMPLATE}", timeout=30)
    out = res.stdout.decode(errors="replace")
    if res.returncode != 0:
        die(f"failed to create remote temp directory: {res.stderr.decode(errors='replace').strip() or out.strip()}")
    try:
        return validate_device_dir(out)
    except ValueError as exc:
        die(f"{exc} (nothing was cleaned up)")


def cleanup_device_dir(adb_path: str, serial: str, device_dir: str) -> None:
    safe_dir = validate_device_dir(device_dir)
    cmd = f"test -d {safe_dir} && test ! -L {safe_dir} && rm -rf -- {safe_dir}"
    try:
        res = adb_run(adb_path, serial, "shell", cmd, timeout=30)
    except subprocess.TimeoutExpired:
        print(f"WARN timed out cleaning up {safe_dir}", file=sys.stderr)
        return
    if res.returncode != 0:
        detail = res.stderr.decode(errors="replace").strip() or res.stdout.decode(errors="replace").strip()
        print(f"WARN failed to clean up {safe_dir}: {detail}", file=sys.stderr)


def push_file(adb_path: str, serial: str, local: Path, remote: str) -> None:
    res = adb_run(adb_path, serial, "push", str(local), remote, timeout=60)
    if res.returncode != 0:
        die(f"adb push {local} failed: {res.stderr.decode(errors='replace').strip()}")


def build_launcher_script(device_dir: str, env_dir: str = ENV_DIR, shell: str = "/system/bin/sh") -> str:
    """Build the unprivileged POSIX sh script that drives termux-su.sh with fake su/root."""
    safe_dir = validate_device_dir(device_dir)
    q = shlex.quote
    fx, work = f"{safe_dir}/fx", f"{safe_dir}/fx/work"
    q_args = " ".join(q(a) for a in QUOTING_ARGS)
    return "\n".join([
        f"#!{shell}",
        "set -u",
        f"ZT={q(safe_dir)}; FX={q(fx)}; WORK={q(work)}",
        'mkdir -p "$WORK" "$FX/cases"',
        'WORK_CANON=$(cd "$WORK" && pwd -P) || exit 2',
        'printf "%s\\n" "$WORK_CANON" > "$FX/work-canon"',
        'ENV_BIN=$(command -v env) || exit 2',
        'case $ENV_BIN in /*) ;; *) exit 2 ;; esac',
        'write_fakes() {',
        '  cdir=$1; rrc=$2; mkdir -p "$cdir"',
        f'  cat > "$cdir/fake-root" <<EOF\n#!{shell}\nprintf \'%s\\0\' "\\$@" > "$cdir/root-args"\npwd -P > "$cdir/root-cwd"\nexit "$rrc"\nEOF',
        f'  cat > "$cdir/fake-su" <<EOF\n#!{shell}\n[ "\\$#" -gt 0 ] || exit 98\nprintf \'%s\\0\' "\\$@" > "$cdir/su-args"\npwd -P > "$cdir/su-cwd"\n"$ENV_BIN" > "$cdir/su-env"\nshift \\$((\\$# - 1))\neval "\\$1"\nEOF',
        '  chmod 755 "$cdir/fake-root" "$cdir/fake-su"',
        '}',
        'run_case() {',
        '  cdir=$1; su_bin=$2; root_bin=$3; pty=$4; shift 4',
        f'  (cd "$WORK" && "$ENV_BIN" -i PATH={q(SU_ENV["PATH"])} HOME={q(SU_ENV["HOME"])} TERM={q(SU_ENV["TERM"])} PWD="$WORK" {q(shell)} "$ZT/termux-su.sh" "$su_bin" {q(env_dir)} "$pty" "$root_bin" "$@") < /dev/null > "$cdir/launch.out" 2> "$cdir/launch.err"',
        '  printf "%s\\n" "$?" > "$cdir/exit"',
        '}',
        f'write_fakes "$FX/cases/quoting" 0; run_case "$FX/cases/quoting" "$FX/cases/quoting/fake-su" "$FX/cases/quoting/fake-root" "" {q_args}',
        'write_fakes "$FX/cases/no_args" 0; run_case "$FX/cases/no_args" "$FX/cases/no_args/fake-su" "$FX/cases/no_args/fake-root" ""',
        'write_fakes "$FX/cases/exit_status" 3; run_case "$FX/cases/exit_status" "$FX/cases/exit_status/fake-su" "$FX/cases/exit_status/fake-root" "" -c true',
        'write_fakes "$FX/cases/non_tty" 0; run_case "$FX/cases/non_tty" "$FX/cases/non_tty/fake-su" "$FX/cases/non_tty/fake-root" "-i" -i',
        'mkdir -p "$FX/cases/missing_su"; run_case "$FX/cases/missing_su" "$FX/cases/missing_su/no-such-su" "$FX/cases/missing_su/fake-root" "" -c id',
        'printf "CHECK_DONE=1\\n"',
    ]) + "\n"


def _read_nul(path: Path) -> list[str]:
    data = path.read_bytes() if path.exists() else b""
    return [p.decode("utf-8", errors="surrogateescape") for p in data.split(b"\0")[:-1]] if data else []


def _read_text(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="replace").strip() if path.exists() else ""


def verify_launcher_cases(fx_dir: Path, device_dir: str, env_dir: str = ENV_DIR) -> tuple[list[tuple[str, str]], list[str]]:
    """Validate records pulled from device_dir/fx and return (checks, infos)."""
    checks: list[tuple[str, str]] = []
    infos = ["tty -i branch is not exercised by non-interactive stdin"]

    def check(ok: bool, label: str, detail: str = "") -> None:
        checks.append(("PASS" if ok else "FAIL", label if ok else f"{label} :: {detail}"))

    work_canon = _read_text(fx_dir / "work-canon")
    cases = fx_dir / "cases"

    qc = cases / "quoting"
    q_rc, q_su, q_root = _read_text(qc / "exit"), _read_nul(qc / "su-args"), _read_nul(qc / "root-args")
    q_env = dict(line.split("=", 1) for line in _read_text(qc / "su-env").splitlines() if "=" in line)
    q_su_path, q_root_path = f"{device_dir}/fx/cases/quoting/fake-su", f"{device_dir}/fx/cases/quoting/fake-root"
    want_root = ["nsexec", env_dir, work_canon, SU_ENV_PATH, q_su_path, *QUOTING_ARGS]
    check(q_rc == "0", "quoting exit status is 0", f"rc={q_rc!r} err={_read_text(qc / 'launch.err')!r}")
    check(len(q_su) == 3 and q_su[:2] == ["-p", "-c"], "su is invoked as -p -c with one command string", f"got={q_su!r}")
    check(len(q_su) == 3 and q_su[2].startswith(f"exec '{q_root_path}' 'nsexec' ") and sum(a.startswith("exec ") for a in q_su) == 1,
          "root command string execs only the named root program", f"got={q_su!r}")
    check(q_root == want_root, "root argv preserves nsexec metadata and quoted caller args", f"want={want_root!r} got={q_root!r}")
    check(_read_text(qc / "su-cwd") == work_canon and _read_text(qc / "root-cwd") == work_canon,
          "su and root inherit the canonical working directory",
          f"want={work_canon!r} su={_read_text(qc / 'su-cwd')!r} root={_read_text(qc / 'root-cwd')!r}")
    leaked = sorted(k for k in q_env if k.startswith(("ZT_", "PROOT_")))
    check(all(q_env.get(k) == v for k, v in SU_ENV.items()) and not leaked,
          "su keeps termux-tools environment without ZT_/PROOT_ leaks", f"env={q_env!r} leaked={leaked!r}")

    nc = cases / "no_args"
    want_n_root = ["nsexec", env_dir, work_canon, SU_ENV_PATH, f"{device_dir}/fx/cases/no_args/fake-su"]
    n_root = _read_nul(nc / "root-args")
    check(_read_text(nc / "exit") == "0" and n_root == want_n_root,
          "no-arg call passes only nsexec metadata and su path", f"rc={_read_text(nc / 'exit')!r} got={n_root!r}")

    ec = cases / "exit_status"
    check(_read_text(ec / "exit") == "3", "root program exit status propagates", f"got={_read_text(ec / 'exit')!r}")

    tc = cases / "non_tty"
    t_su = _read_nul(tc / "su-args")
    check(_read_text(tc / "exit") == "0" and len(t_su) == 3 and t_su[:2] == ["-p", "-c"],
          "non-tty stdin drops -i flag", f"rc={_read_text(tc / 'exit')!r} got={t_su!r}")

    mc = cases / "missing_su"
    m_rc, m_err = _read_text(mc / "exit"), _read_text(mc / "launch.err")
    check(m_rc not in ("", "0") and not (mc / "root-args").exists(),
          "missing su fails without running root program", f"rc={m_rc!r} err={m_err!r}")
    if m_err:
        infos.append(f"missing su stderr: {m_err.splitlines()[0]}")
    return checks, infos


def parse_probe_facts(output: str) -> tuple[dict[str, str], dict[str, dict[str, str]]]:
    facts: dict[str, str] = {}
    probes: dict[str, dict[str, str]] = {}
    for raw in output.splitlines():
        line = raw.strip()
        if line.startswith("FACT "):
            key, _, value = line[5:].partition("=")
            key, value = key.strip(), value.strip()
            if key.startswith("probe."):
                _, label, field = key.split(".", 2)
                probes.setdefault(label, {})[field] = value
            else:
                facts[key] = value
    return facts, probes


def classify_su_probe(facts: dict[str, str], probes: dict[str, dict[str, str]]) -> tuple[str, bool]:
    """Only a detected root manager granting direct exec counts as verified."""
    managers, resolved = facts.get("managers", "none"), facts.get("resolved-su", "none")
    direct, shell, aosp = probes.get("direct", {}), probes.get("shell", {}), probes.get("aosp", {})
    emulator = "1" in facts.get("qemu", "") or "emulator" in facts.get("characteristics", "").lower()
    if resolved == "none":
        return ("no-su-on-device" if managers == "none" else f"manager-present-but-no-su ({managers})", False)
    if direct.get("grants") == "yes":
        if managers != "none":
            return (f"root-manager-grant ({managers})", True)
        if emulator:
            return ("aosp-emulator-setuid-su (unverified: not a root manager grant)", False)
        return ("su-grants-root-without-detected-manager (unverified)", False)
    note = ("; su 0 id granted while direct exec did not" if aosp.get("grants") == "yes"
            else "; shell exec granted while direct exec did not" if shell.get("grants") == "yes" else "")
    return (f"su-present-but-not-granted-or-failing (unverified{note})", False)


def run_remote_script(adb_path: str, serial: str, script: str, marker: str, timeout: int, *args: str) -> str:
    try:
        res = adb_run(adb_path, serial, "shell", "/system/bin/sh", script, *args, timeout=timeout)
    except subprocess.TimeoutExpired:
        die(f"{Path(script).name} exceeded {timeout}s")
    out = res.stdout.decode(errors="replace") + res.stderr.decode(errors="replace")
    if marker not in out:
        die(f"{Path(script).name} did not finish (rc={res.returncode}):\n{out[-1500:]}")
    return out


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--serial", help="adb device serial (required when multiple devices are attached)")
    parser.add_argument("--timeout", type=int, default=120, help="seconds per remote script")
    parser.add_argument("--probe-su", action="store_true", help="explicitly classify real su (unverified states fail)")
    args = parser.parse_args()
    if not ASSET.exists():
        die(f"launcher asset not found: {ASSET}")
    adb_path = find_adb()
    serial = resolve_serial(adb_path, args.serial)

    with tempfile.TemporaryDirectory(prefix="zt-su-check-") as tmp:
        local_tmp = Path(tmp)
        device_dir: str | None = None
        try:
            device_dir = create_device_dir(adb_path, serial)
            check_sh = local_tmp / "check.sh"
            check_sh.write_text(build_launcher_script(device_dir), encoding="utf-8", newline="\n")
            push_file(adb_path, serial, ASSET, f"{device_dir}/termux-su.sh")
            push_file(adb_path, serial, check_sh, f"{device_dir}/check.sh")
            run_remote_script(adb_path, serial, f"{device_dir}/check.sh", "CHECK_DONE=1", args.timeout)

            pull_dir = local_tmp / "fx"
            pull_res = adb_run(adb_path, serial, "pull", f"{device_dir}/fx", str(pull_dir), timeout=60)
            if pull_res.returncode != 0:
                die(f"adb pull failed: {pull_res.stderr.decode(errors='replace').strip()}")

            checks, infos = verify_launcher_cases(pull_dir, device_dir)
            for kind, text in checks:
                print(f"{kind:4} {text}")
            for info in infos:
                print(f"INFO {info}")
            failed = sum(1 for kind, _ in checks if kind == "FAIL")

            if args.probe_su:
                probe_sh = local_tmp / "probe.sh"
                probe_sh.write_text(PROBE_SCRIPT, encoding="utf-8", newline="\n")
                push_file(adb_path, serial, probe_sh, f"{device_dir}/probe.sh")
                p_out = run_remote_script(adb_path, serial, f"{device_dir}/probe.sh", "PROBE_DONE=1",
                                          args.timeout, f"{device_dir}/fx")
                facts, probes = parse_probe_facts(p_out)
                verdict, probe_ok = classify_su_probe(facts, probes)
                print("--- su probe ---")
                for key in sorted(facts):
                    print(f"{key} = {facts[key]}")
                for label in sorted(probes):
                    f = probes[label]
                    print(f"probe {label}: rc={f.get('rc')} timeout={f.get('timeout')} grants={f.get('grants')} head={f.get('head')}")
                print(f"verdict = {verdict}")
                if not probe_ok:
                    print(f"FAIL su probe not verified :: {verdict}")
                    failed += 1
                else:
                    print(f"PASS su probe verified :: {verdict}")

            print(f"--- device={serial} failed={failed} ---")
            return 1 if failed else 0
        finally:
            if device_dir is not None:
                cleanup_device_dir(adb_path, serial, device_dir)


if __name__ == "__main__":
    sys.exit(main())
