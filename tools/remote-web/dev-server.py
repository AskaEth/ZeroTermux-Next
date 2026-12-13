#!/usr/bin/env python3
"""本地静态文件与模拟 API 开发服务器，用于在没有 Android 服务端时预览与测试远程网页。"""

from __future__ import annotations

import argparse
import json
import mimetypes
import os
import time
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlparse


def now_ms() -> int:
    return int(time.time() * 1000)


class MockState:
    def __init__(self, paired: bool = True, scenario: str = "normal") -> None:
        self.paired = paired
        self.scenario = scenario
        self.attempts_left = 5
        self.valid_code = "123456"
        t = now_ms()
        self.environments = [
            {
                "id": 1,
                "name": "Debian 13",
                "distribution": "Debian",
                "runtime": "PRoot",
                "status": "Running",
                "storage": "1.8 GB",
                "startedAt": t - 1800_000,
                "lastUsedAt": t - 30_000,
                "failure": None,
                "install": None,
                "filesReady": True,
            },
            {
                "id": 2,
                "name": "Ubuntu 24.04",
                "distribution": "Ubuntu",
                "runtime": "chroot",
                "status": "Stopped",
                "storage": "2.4 GB",
                "startedAt": None,
                "lastUsedAt": t - 86_400_000,
                "failure": None,
                "install": None,
                "filesReady": True,
            },
            {
                "id": 3,
                "name": "alpine-ci",
                "distribution": "Alpine",
                "runtime": "chroot-ng",
                "status": "Failed",
                "storage": "312 MB",
                "startedAt": None,
                "lastUsedAt": t - 7_200_000,
                "failure": "RuntimeCheck",
                "install": None,
                "filesReady": True,
            },
            {
                "id": 4,
                "name": "Arch Linux",
                "distribution": "Arch",
                "runtime": "PRoot",
                "status": "Stopped",
                "storage": "420 MB",
                "startedAt": None,
                "lastUsedAt": None,
                "failure": None,
                "install": {"state": "Installing", "phase": "unpack"},
                "filesReady": False,
            },
        ]
        self.sessions = [
            {
                "id": 101,
                "environmentId": 1,
                "number": 1,
                "directory": "/root/projects/app",
                "title": "htop",
                "lastCommand": "htop",
                "lastActiveAt": t - 20_000,
                "runningProgram": "htop",
                "exitCode": None,
            },
            {
                "id": 102,
                "environmentId": 1,
                "number": 2,
                "directory": "/root",
                "title": None,
                "lastCommand": "apt update",
                "lastActiveAt": t - 300_000,
                "runningProgram": None,
                "exitCode": None,
            },
        ]
        self.next_session_id = 103

    def find_env(self, env_id: int) -> dict | None:
        return next((e for e in self.environments if e["id"] == env_id), None)

    def find_session(self, session_id: int) -> dict | None:
        return next((s for s in self.sessions if s["id"] == session_id), None)


def make_handler(assets_dir: Path, state: MockState):
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, format: str, *args) -> None:
            pass

        def send_json(self, status: int, payload: dict, headers: dict[str, str] | None = None) -> None:
            raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.send_header("Cache-Control", "no-store")
            if headers:
                for k, v in headers.items():
                    self.send_header(k, v)
            self.end_headers()
            self.wfile.write(raw)

        def send_error_kind(self, status: int, kind: str, **extra) -> None:
            err = {"kind": kind, **extra}
            self.send_json(status, {"error": err})

        def read_json_body(self) -> dict | None:
            length = int(self.headers.get("Content-Length", "0"))
            if length <= 0:
                return None
            raw = self.rfile.read(length)
            try:
                return json.loads(raw.decode("utf-8"))
            except (UnicodeDecodeError, json.JSONDecodeError):
                return None

        def check_auth(self) -> bool:
            cookie = self.headers.get("Cookie", "")
            auth = self.headers.get("Authorization", "")
            if "zt_remote=dev-token" in cookie or auth == "Bearer dev-token":
                return True
            if state.paired:
                return True
            self.send_error_kind(401, "auth.required")
            return False

        def do_GET(self) -> None:
            parsed = urlparse(self.path)
            path = parsed.path

            if path == "/api/environments":
                if not self.check_auth():
                    return
                if state.scenario == "no_env_perm":
                    self.send_error_kind(403, "permission.denied")
                    return
                self.send_json(200, {"environments": state.environments})
                return

            if path.startswith("/api/environments/"):
                if not self.check_auth():
                    return
                try:
                    env_id = int(path.split("/")[3])
                except (IndexError, ValueError):
                    self.send_error_kind(404, "not_found")
                    return
                env = state.find_env(env_id)
                if not env:
                    self.send_error_kind(404, "not_found")
                    return
                self.send_json(200, env)
                return

            if path == "/api/sessions":
                if not self.check_auth():
                    return
                if state.scenario == "readonly":
                    self.send_json(200, {"sessions": state.sessions})
                    return
                if state.scenario == "no_session_perm":
                    self.send_error_kind(403, "permission.denied")
                    return
                self.send_json(200, {"sessions": state.sessions})
                return

            if path.startswith("/api/sessions/"):
                if not self.check_auth():
                    return
                try:
                    sid = int(path.split("/")[3])
                except (IndexError, ValueError):
                    self.send_error_kind(404, "not_found")
                    return
                sess = state.find_session(sid)
                if not sess:
                    self.send_error_kind(404, "not_found")
                    return
                self.send_json(200, sess)
                return

            if path.startswith("/api/"):
                self.send_error_kind(404, "not_found")
                return

            # 静态资源服务
            rel = "index.html" if path == "/" else path.lstrip("/")
            target = (assets_dir / rel).resolve()
            try:
                target.relative_to(assets_dir.resolve())
            except ValueError:
                self.send_error_kind(404, "not_found")
                return
            if not target.is_file():
                self.send_error_kind(404, "not_found")
                return
            data = target.read_bytes()
            ctype, _ = mimetypes.guess_type(str(target))
            if target.suffix in (".html", ".css", ".js", ".mjs", ".json", ".txt"):
                base = {
                    ".html": "text/html",
                    ".css": "text/css",
                    ".js": "application/javascript",
                    ".mjs": "application/javascript",
                    ".json": "application/json",
                    ".txt": "text/plain",
                }[target.suffix]
                ctype = f"{base}; charset=utf-8"
            elif target.suffix == ".svg":
                ctype = "image/svg+xml"
            elif target.suffix == ".woff2":
                ctype = "font/woff2"
            elif not ctype:
                ctype = "application/octet-stream"
            self.send_response(HTTPStatus.OK)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def do_POST(self) -> None:
            parsed = urlparse(self.path)
            path = parsed.path

            if path == "/api/pairing":
                if state.paired:
                    self.send_error_kind(409, "pairing.already_paired")
                    return
                body = self.read_json_body()
                if not body or not isinstance(body.get("code"), str) or not body["code"].strip():
                    self.send_error_kind(400, "request.malformed")
                    return
                code = body["code"].strip()
                if code == state.valid_code:
                    state.paired = True
                    self.send_json(
                        200,
                        {
                            "credential": "dev-token",
                            "browser": {
                                "id": "dev-browser",
                                "name": "Chromium on Windows",
                                "pairedAt": now_ms(),
                                "lastAccessAt": None,
                            },
                        },
                        headers={"Set-Cookie": "zt_remote=dev-token; Path=/; SameSite=Strict"},
                    )
                    return
                state.attempts_left = max(0, state.attempts_left - 1)
                self.send_error_kind(400, "pairing.wrong_code", attemptsLeft=state.attempts_left)
                return

            if not self.check_auth():
                return

            if path.startswith("/api/environments/") and (path.endswith("/start") or path.endswith("/stop")):
                if state.scenario == "readonly":
                    self.send_error_kind(403, "permission.denied")
                    return
                parts = path.split("/")
                try:
                    env_id = int(parts[3])
                except (IndexError, ValueError):
                    self.send_error_kind(404, "not_found")
                    return
                env = state.find_env(env_id)
                if not env:
                    self.send_error_kind(404, "not_found")
                    return
                if parts[4] == "start":
                    if not env["filesReady"]:
                        self.send_error_kind(409, "environment.not_running")
                        return
                    env["status"] = "Running"
                    env["startedAt"] = now_ms()
                    env["failure"] = None
                else:
                    env["status"] = "Stopped"
                    env["startedAt"] = None
                    state.sessions = [s for s in state.sessions if s["environmentId"] != env_id]
                self.send_json(200, env)
                return

            if path == "/api/sessions":
                if state.scenario == "readonly":
                    self.send_error_kind(403, "permission.denied")
                    return
                body = self.read_json_body()
                if not body or not isinstance(body.get("environmentId"), int):
                    self.send_error_kind(400, "request.malformed")
                    return
                env = state.find_env(body["environmentId"])
                if not env:
                    self.send_error_kind(404, "not_found")
                    return
                if env["status"] != "Running" or not env["filesReady"]:
                    self.send_error_kind(409, "environment.not_running")
                    return
                use_new = bool(body.get("new", False))
                existing = [s for s in state.sessions if s["environmentId"] == env["id"]]
                if not use_new and existing:
                    self.send_json(200, {"session": existing[0]})
                    return
                sess = {
                    "id": state.next_session_id,
                    "environmentId": env["id"],
                    "number": len(existing) + 1,
                    "directory": "/root",
                    "title": None,
                    "lastCommand": None,
                    "lastActiveAt": now_ms(),
                    "runningProgram": "bash",
                    "exitCode": None,
                }
                state.next_session_id += 1
                state.sessions.append(sess)
                self.send_json(200, {"session": sess})
                return

            self.send_error_kind(404, "not_found")

    return Handler


def main() -> None:
    parser = argparse.ArgumentParser(description="ZeroTermux Remote Web local dev server")
    parser.add_argument("--port", type=int, default=8765)
    parser.add_argument("--unpaired", action="store_true", help="Start in unpaired state (code: 123456)")
    parser.add_argument(
        "--scenario",
        choices=["normal", "readonly", "no_env_perm", "no_session_perm"],
        default="normal",
    )
    args = parser.parse_args()

    repo_root = Path(__file__).resolve().parents[2]
    assets_dir = repo_root / "app" / "src" / "main" / "assets" / "remote"
    if not (assets_dir / "index.html").is_file():
        raise SystemExit(f"Missing built assets in {assets_dir}. Run `npm run build` first.")

    state = MockState(paired=not args.unpaired, scenario=args.scenario)
    server = ThreadingHTTPServer(("127.0.0.1", args.port), make_handler(assets_dir, state))
    print(f"Serving {assets_dir} on http://127.0.0.1:{args.port} (paired={state.paired}, scenario={state.scenario})")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
