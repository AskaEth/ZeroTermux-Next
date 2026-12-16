// Transport helpers. Three channels, per the design doc:
//  - POST /api/pairing for the pairing flow (the existing REST endpoint);
//  - POST /api/tools/call + /api/tools/list for app operations, in the MCP
//    tools/call shape the backend ticket wires (JSON-RPC or the simplified
//    {ok,result,text} envelope — both unwrap the same way);
//  - GET /api/events (SSE) pushes invalidations; the page never polls;
//  - /api/terminal/{key} WebSocket carries the terminal.

import { t } from "./i18n.js";

function messageFor(kind, status) {
  if (!kind) {
    return status >= 500 ? t("err_server") : t("err_generic");
  }
  const key = `err_kind_${String(kind).toLowerCase().replace(/[^a-z0-9]+/g, "_").replace(/^_|_$/g, "")}`;
  const translated = t(key);
  return translated === key ? t("err_generic") : translated;
}

/** Raw JSON request; throws {status, kind, message} on HTTP or API errors. */
export async function apiRequest(path, options = {}) {
  let response;
  try {
    response = await fetch(path, {
      credentials: "same-origin",
      headers: {
        ...(options.body ? { "Content-Type": "application/json" } : {}),
        ...(options.headers || {}),
      },
      ...options,
    });
  } catch (_) {
    throw { network: true, status: 0, kind: null, message: t("err_network") };
  }

  const text = await response.text();
  let payload = null;
  if (text) {
    try {
      payload = JSON.parse(text);
    } catch (_) {
      payload = null;
    }
  }

  if (!response.ok) {
    const err = payload?.error || payload?.result?.error || {};
    const kind = err.kind || (payload?.error ? "internal_error" : null);
    throw {
      status: response.status,
      kind,
      detail: err,
      message: err.message || messageFor(kind, response.status),
    };
  }
  return payload;
}

/** POST /api/pairing {code} — the only non-tools/call JSON call. */
export function pair(code) {
  return apiRequest("/api/pairing", { method: "POST", body: JSON.stringify({ code }) });
}

function uploadErrorKind(status) {
  if (status === 401) return "auth.required";
  if (status === 403) return "permission_denied";
  if (status === 400 || status === 411 || status === 413 || status === 415) return "request.malformed";
  if (status === 507) return "failed.io";
  return "internal_error";
}

function uploadErrorMessage(kind, status) {
  if (kind === "permission_denied") return t("err_permission_denied");
  return messageFor(kind, status);
}

/**
 * POST /api/backups/upload — streams the raw backup File/Blob with pairing
 * credentials and returns the opaque `mcp-upload:<ticket>` path.
 */
export async function uploadBackup(file) {
  let response;
  try {
    response = await fetch("/api/backups/upload", {
      method: "POST",
      credentials: "same-origin",
      headers: { "Content-Type": "application/octet-stream" },
      body: file,
    });
  } catch (_) {
    throw { network: true, status: 0, kind: null, message: t("err_network") };
  }

  const text = await response.text();
  let payload = null;
  if (text) {
    try {
      payload = JSON.parse(text);
    } catch (_) {
      payload = null;
    }
  }

  if (!response.ok) {
    const err = payload?.error || {};
    const kind = err.kind || uploadErrorKind(response.status);
    throw {
      status: response.status,
      kind,
      detail: err,
      message: err.message || uploadErrorMessage(kind, response.status),
    };
  }

  if (typeof payload?.path !== "string" || payload.path.length === 0) {
    throw {
      status: response.status,
      kind: "internal_error",
      message: t("err_server"),
    };
  }
  return payload.path;
}

function unwrapToolPayload(payload) {
  // JSON-RPC envelope: {jsonrpc, id, result|error}
  if (payload && typeof payload === "object" && "jsonrpc" in payload) {
    if (payload.error) {
      const err = payload.error;
      const data = err.data && typeof err.data === "object" ? err.data : {};
      const kind = data.kind || (err.code === -32001 ? "permission_denied" : "internal_error");
      throw { status: 200, kind, detail: data, message: data.message || messageFor(kind, 200) };
    }
    payload = payload.result;
  }
  // Simplified envelope: {ok:false, error:{kind,message}}
  if (payload && payload.ok === false) {
    const err = payload.error || {};
    throw {
      status: 200,
      kind: err.kind || "internal_error",
      detail: err,
      message: err.message || messageFor(err.kind, 200),
    };
  }
  // MCP tools/call result: {content:[{type:"text",text}], structuredContent, isError}
  if (payload && typeof payload === "object" && ("content" in payload || "isError" in payload || "structuredContent" in payload)) {
    if (payload.isError) {
      const err = payload.structuredContent?.error || {};
      const kind = err.kind === "failed" ? `failed.${err.reason ?? "unknown"}` : err.kind || "internal_error";
      throw { status: 200, kind, detail: err, message: err.detail || messageFor(kind, 200) };
    }
    const text = (payload.content || [])
      .filter((c) => c?.type === "text")
      .map((c) => c.text)
      .join("\n");
    return { result: payload.structuredContent ?? null, text };
  }
  // {ok:true, result, text} or a bare structured payload.
  if (payload && typeof payload === "object" && "result" in payload) {
    return { result: payload.result, text: payload.text ?? "" };
  }
  return { result: payload, text: "" };
}

// The tools endpoints speak the MCP streamable-HTTP dialect the app's
// McpRequestHandler implements: a JSON-RPC 2.0 body plus the protocol headers
// (MCP-Protocol-Version, Mcp-Method, and Mcp-Name on tools/call). Tool-level
// failures come back as result.isError with structuredContent.error — never
// as JSON-RPC errors, which are reserved for malformed requests.

const MCP_VERSION = "2026-07-28";
let rpcId = 0;

function rpcCall(method, params, { name } = {}) {
  const headers = {
    "MCP-Protocol-Version": MCP_VERSION,
    "Mcp-Method": method,
  };
  if (name) headers["Mcp-Name"] = name;
  return apiRequest(`/api/${method}`, {
    method: "POST",
    headers,
    body: JSON.stringify({ jsonrpc: "2.0", id: ++rpcId, method, params }),
  });
}

/**
 * tools/call {name, arguments} → {result, text}.
 * `result` is the tool's structuredContent (the op's return value) or null for
 * text-only tools. Throws {status, kind, message} on tool or transport errors;
 * `kind` uses the McpToolError wire vocabulary ("permission_denied",
 * "not_found", "user_denied", "failed.<reason>").
 */
export async function callTool(name, args = {}) {
  const payload = await rpcCall("tools/call", { name, arguments: args }, { name });
  return unwrapToolPayload(payload);
}

/**
 * tools/list {} → array of allowed tool names for this caller. The server
 * filters the catalog by the caller's permission, so denied entries never
 * reach the page — the same list the MCP dispatcher would answer.
 */
export async function listTools() {
  const payload = await rpcCall("tools/list", {});
  const tools = payload?.result?.tools ?? payload?.tools;
  if (!Array.isArray(tools)) return [];
  return tools.map((tool) => (typeof tool === "string" ? tool : tool?.name)).filter(Boolean);
}

/**
 * Subscribe to server pushes: GET /api/events (SSE). The server sends
 * `data: {"type":"invalidate","domains":[...]}` when app state changed;
 * domains name what to refetch ("environments", "sessions", "plugins",
 * "settings", "sync", "profiles", "ssh", "ai", "access", "all").
 * Returns an unsubscribe function.
 */
export function subscribeEvents(onInvalidate) {
  if (typeof EventSource === "undefined") return () => {};
  const source = new EventSource("/api/events");
  source.onmessage = (event) => {
    let data = null;
    try {
      data = JSON.parse(event.data);
    } catch (_) {
      return;
    }
    if (data?.type === "invalidate" || Array.isArray(data?.domains)) {
      onInvalidate(data.domains || ["all"]);
    }
  };
  return () => source.close();
}
