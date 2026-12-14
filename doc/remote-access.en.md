[中文](remote-access.md)

# Remote web access API

This document specifies the remote web access interface: a browser connects over HTTPS to ZeroTermux‑Next on the phone, pairs once, then uses environments and terminals within its permission. The implementation splits in two: the `remote/` package is the transport-independent core (pairing, certificates, request handler), while the HTTP/HTTPS server and WebSocket framing live in a separate server single; the web page is built against this document.

Remote access has a single entry point: HTTPS. Certificates are managed on the phone's settings page — generated on device (a non-exportable Android Keystore key plus a self-signed certificate) or uploaded (PEM chain plus private key, or PKCS#12). The API deliberately has no endpoints for deleting environments, exporting backups, or changing settings; those stay on the phone.

## Authentication

After pairing, the browser holds a random credential (256 bits, base64url); the server stores only its SHA-256 digest. The credential travels either way:

- Cookie `zt_remote`: `Path=/; HttpOnly; Secure; SameSite=Strict`, issued by the pairing endpoint, session-scoped.
- `Authorization: Bearer <credential>` header: for clients that do not keep cookies.

A missing or unknown credential gets `401` on every endpoint except the pairing page and pairing endpoint. Each authenticated request refreshes the browser's last-access time.

## Pairing

The phone starts pairing to get a six-digit code, valid for five minutes: a code pairs exactly one browser, regenerating retires the old code, and five wrong submissions retire the current one. The flow:

1. The browser opens `https://<phone address>:<port>/` and gets the pairing page (plain HTML+JS, no external resources). An already-paired browser sees "already paired" and a link to the environment list on this page.
2. The user opens the pairing dialog on the phone and enters the code the browser submitted.
3. The browser `POST`s the code to `/api/pairing` and receives the credential (once, in the response body and as `Set-Cookie`).

Pairing outcomes:

| Situation | HTTP | `error.kind` |
| --- | --- | --- |
| Wrong code (attempts remain) | 400 | `pairing.wrong_code`, with `attemptsLeft` |
| Code older than five minutes | 400 | `pairing.expired` |
| No usable code (never started, consumed, locked, cancelled) | 400 | `pairing.unavailable` |
| Browser already holds a valid credential | 409 | `pairing.already_paired` |

A successful pairing response:

```json
{"credential": "...", "browser": {"id": "...", "name": "Chrome on Android", "pairedAt": 1760000000000, "lastAccessAt": null}}
```

`browser.name` is derived from the User-Agent (browser family and OS, e.g. "Chrome on Android"); the raw UA is never echoed back.

## Permissions

Every endpoint is checked against the remote access entry's current permission (the same `access` model MCP services use: a level per functional zone plus object scopes, including "full access"). The permission template is resolved on each request, so template edits apply immediately; a deleted template reference denies everything. Unpaired requests can only reach the pairing page and pairing endpoint. List endpoints filter items by object scope; single-object endpoints return `403` rather than `404` when the object is out of scope, so existence does not leak.

| Endpoint | Zone | Level | Object scope |
| --- | --- | --- | --- |
| `GET /api/environments`, `GET /api/environments/{id}` | Environments | ReadOnly | the environment |
| `POST /api/environments/{id}/start`, `/stop` | Environments | Operate | the environment |
| `GET /api/sessions`, `GET /api/sessions/{id}` | Sessions | ReadOnly | the session's environment |
| `POST /api/sessions` | Sessions | Operate | the target environment |
| `WS /api/terminal/{sessionId}` | Sessions | Operate | the session's environment |

## REST endpoints

All responses are `application/json; charset=utf-8`. Errors share one envelope:

```json
{"error": {"kind": "<kind>", ...}}
```

`error.kind` values: `auth.required` (401), `permission.denied` (403), `not_found` (404), `method.not_allowed` (405), `request.malformed` (400, body is not the JSON shape the endpoint takes), `pairing.*` (see the table above), `environment.not_running` (409, the environment cannot host a session: not running or files unfinished), `session.unavailable` (503, the session or its environment vanished before attach), `internal_error` (500, unexpected server or static asset read failure). Non-numeric path parameters count as `not_found`.

### `GET /api/environments`

The environment list, filtered by permission scope. Response `{"environments": [<environment>, ...]}`.

Environment object fields:

| Field | Type | Meaning |
| --- | --- | --- |
| `id` | number | environment id |
| `name` | string | display name (custom name, else distribution label) |
| `distribution` | string | e.g. `Debian` |
| `runtime` | string | e.g. `PRoot` |
| `status` | string | `Running`, `Stopped`, `Ready`, `Starting`, `Failed` |
| `storage` | string | used storage, preformatted, e.g. `12.4 GB` |
| `startedAt` | number\|null | last start time (epoch millis) |
| `lastUsedAt` | number\|null | last terminal activity |
| `failure` | string\|null | failure kind: `RuntimeCheck`, `InstallNoNetwork`, `InstallDownload`, `InstallVerify`, `InstallSpace`, `InstallFiles`, `PluginUnavailable`, `PluginScript`, `Storage`, `DeleteSessions`, `DeleteMounts`, `DeleteFiles` |
| `install` | object\|null | file-install progress `{"state": "Installing"\|"Interrupted"\|"Failed", "phase": "download"\|"unpack"\|"setup"\|null}`; null when there is no install or it finished |
| `filesReady` | boolean | whether the environment's files are on the device — false means Start cannot succeed; the page should disable it |

### `GET /api/environments/{id}`

One environment, same fields; `404` when missing.

### `POST /api/environments/{id}/start`, `POST /api/environments/{id}/stop`

Start or stop an environment (stopping ends its sessions). Response `200` plus the environment object (starting is asynchronous; the status may still be `Starting`); `404` when the environment does not exist.

### `GET /api/sessions`

The terminal session list, filtered by permission scope. Response `{"sessions": [<session>, ...]}`.

Session object fields:

| Field | Type | Meaning |
| --- | --- | --- |
| `id` | number | session id |
| `environmentId` | number | owning environment |
| `number` | number | session number |
| `directory` | string | working directory |
| `title` | string\|null | session title |
| `lastCommand` | string\|null | most recent command |
| `lastActiveAt` | number | last activity time |
| `runningProgram` | string\|null | a foreground program still running, e.g. an editor or a service |
| `exitCode` | number\|null | process exit code; null while running |

### `POST /api/sessions`

Open a terminal session. Body `{"environmentId": <id>, "new": <bool>}`: `new` defaults to false and takes the environment's current session (creating one when none is open); `new: true` always creates. Response `200 {"session": <session>}`; `409 environment.not_running` when the environment cannot host a session, `404` when it does not exist.

### `GET /api/sessions/{id}`

One session, same fields; `404` when missing.

### `WS /api/terminal/{sessionId}`

WebSocket upgrade that attaches a terminal. The handshake requires `Origin` to equal `https://{Host}` — the page's own origin, port included — and answers `403` otherwise; authentication and permission then run before the handshake: `401` unauthenticated, `403` no permission, `404` session missing, `503 session.unavailable` when the backend cannot attach. After a successful upgrade the message protocol below applies.

## WebSocket terminal protocol

Once `/api/terminal/{sessionId}` upgrades to WebSocket:

- **Server → client, binary frames**: raw terminal output bytes. Right after connect the server sends the snapshot — the byte sequence that lets a fresh xterm-compatible terminal restore the current screen (cursor, colors, modes and scrollback) — then live output seamlessly; nothing repeats or is lost between snapshot and live output. Binary frames may be split arbitrarily; receivers concatenate in arrival order.
- **Server → client, text frames (JSON)**:
  - `{"type":"attached","sessionId":<id>,"snapshotComplete":<bool>}`: sent once after the snapshot binary frames and before live output. `snapshotComplete` false means the snapshot starts mid-retained-buffer and earlier state may be missing.
  - `{"type":"exit","status":<code>}`: the program exited, with its exit code.
  - `{"type":"end","reason":"session_ended"|"overflowed"}`: the output stream ended. `overflowed` means this client consumed too slowly and was dropped from the buffer; other clients are unaffected.
- **Client → server, text frames (JSON)**:
  - `{"type":"input","data":"<base64>"}`: bytes written to the program.
  - `{"type":"resize","columns":<n>,"rows":<n>}`: terminal size in character cells (pixel sizes do not apply on the web). Currently recorded only; the size-negotiation policy is decided separately.
- **Client → server, close frame**: detaches the observer; the server emits its end semantics once buffered output drains.

All writes go through the session's single ordered write path, interleaving safely with input from the app UI and AI.

## Transport limits

The MCP and remote-access listeners share the same HTTP implementation and limits:

- Authentication completes from the request headers before the body is read; an unauthenticated request body is capped at 64 KiB (pairing fits), an authenticated one at 8 MiB, and `413` past either.
- The request head and body share a 30-second deadline: stalling or trickling bytes gets the connection closed when the budget runs out.
- At most 8 concurrent connections per source address, 64 in total; excess connections are closed on accept.

The MCP endpoint speaks plaintext HTTP: anyone who can sniff packets on the same Wi-Fi can read the access token, and the token is the service's whole permission. Remote access only speaks HTTPS and is not affected by this.

## Certificates and trust

A self-signed certificate triggers a browser warning; the pairing flow asks the user to compare the SHA-256 fingerprint shown on the phone (`CertificateMetadata.fingerprint`, colon-separated uppercase hex) before continuing. Regenerating the certificate replaces only the certificate, not pairing — paired browsers must re-trust the new fingerprint. Uploaded certificates import as PEM (certificate chain, leaf first, plus a PKCS#8/PKCS#1/SEC1 private key) or PKCS#12 (with password); import validates key-to-certificate match and the validity window, and the private key is sealed — never stored in plaintext.

## Web pages

The web UI source lives in `tools/remote-web/`, and its pre-built static bundle ships in `app/src/main/assets/remote/`. `remote/data/RemoteAssets.kt` serves these files with strict path normalization inside `assets/remote/` (`/` maps to `index.html`; `/api/` paths are excluded).

- **Pages**:
  - **Pairing**: shown when unpaired; submits the six-digit code shown on the phone and polls pairing status so a paired browser enters the environment list automatically.
  - **Environments**: lists name, distribution, runtime, status, storage, install phase, and failure reason; Start and Stop follow permissions (`filesReady === false` omits Start).
  - **Sessions**: groups sessions by environment with working directory, last command, running program, and activity time, plus New session and Open terminal actions.
  - **Web terminal**: built on xterm.js 5.5 and `@xterm/addon-fit`, speaking the WebSocket terminal protocol above with automatic resize frames, exit/end notices, and reconnect support.
  - **Licenses**: the footer credits the PurevEP / PureLXC / PureVM projects for the UI styles and links to the bundled MIT (xterm.js) and MPL-2.0 (PureLXC styles) license texts.
- **Language and theme**: follows the browser language (Simplified Chinese for `zh*`, English otherwise) and the system light/dark preference; API errors map from `error.kind` to localized copy without exposing error codes.
- **Style attribution**: base layout, tokens, and component styles are reused from the PurevEP / PureLXC / PureVM projects (MPL-2.0); the terminal uses xterm.js (MIT).
- **Regenerating assets**: run `npm install && npm run build` inside `tools/remote-web/` (bundled with esbuild) to regenerate `app/src/main/assets/remote/`. Gradle does not invoke Node during Android builds.
