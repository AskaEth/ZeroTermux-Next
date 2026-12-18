package dev.zerotermux.mcp.data

import dev.zerotermux.access.AccessLevel
import dev.zerotermux.access.AccessTarget
import dev.zerotermux.access.AccessZone
import dev.zerotermux.mcp.McpCaller
import dev.zerotermux.mcp.McpCommandSource
import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpFileContent
import dev.zerotermux.mcp.McpFileWrite
import dev.zerotermux.mcp.McpImportSource
import dev.zerotermux.mcp.McpKeyStroke
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpPendingConfirmation
import dev.zerotermux.mcp.McpPluginCatalogState
import dev.zerotermux.mcp.McpProgressSink
import dev.zerotermux.mcp.McpSession
import dev.zerotermux.mcp.McpSpecialKey
import dev.zerotermux.mcp.McpSshHostDraft
import dev.zerotermux.mcp.McpSshKeyDraft
import dev.zerotermux.mcp.McpToolError
import dev.zerotermux.mcp.McpToolResult
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject

/**
 * Everything one `tools/call` needs besides the request itself: who is calling,
 * which backend answers, the parsed `arguments` object, and the progress sink
 * the request's `progressToken` opened (null for plain JSON replies).
 */
internal class McpToolContext(
    val caller: McpCaller,
    val backend: McpBackend,
    val args: JSONObject,
    val progress: McpProgressSink?,
)

/**
 * One callable tool. [zone]/[level] are the permission gate the dispatcher
 * checks before [call] runs; [target] derives the object scope check from the
 * arguments — it may resolve sessions through the backend, so it is suspend.
 * A target of [AccessTarget.None] means the operation is not bound to one
 * object (lists, creates, settings-wide changes).
 */
internal class McpTool(
    val name: String,
    val title: String,
    val description: String,
    val zone: AccessZone,
    val level: AccessLevel,
    val inputSchema: JSONObject,
    /** Tool annotations (`readOnlyHint` etc.) for `tools/list`, or null. */
    val annotations: JSONObject?,
    /**
     * Derives the permission target; null means the target could not be resolved
     * (e.g. the session list failed), which the dispatcher answers as an error —
     * an unverifiable target must never degrade to "unscoped".
     */
    val target: suspend (McpToolContext) -> AccessTarget? = { AccessTarget.None },
    val call: suspend (McpToolContext) -> McpToolResult,
)

// -- shared helpers ------------------------------------------------------------

private fun obj(vararg pairs: Pair<String, Any>): JSONObject {
    val out = JSONObject()
    pairs.forEach { (key, value) -> out.put(key, value) }
    return out
}

private fun prop(type: String, description: String, vararg extra: Pair<String, Any>): JSONObject =
    obj("type" to type, "description" to description, *extra)

private fun schema(required: List<String>, vararg props: Pair<String, JSONObject>): JSONObject =
    JSONObject()
        .put("type", "object")
        .put("properties", JSONObject().also { p -> props.forEach { (k, v) -> p.put(k, v) } })
        .put("required", JSONArray(required))
        .put("additionalProperties", false)

private fun ann(
    readOnly: Boolean = false,
    destructive: Boolean = false,
    idempotent: Boolean = false,
    openWorld: Boolean = false,
): JSONObject = obj(
    "readOnlyHint" to readOnly,
    "destructiveHint" to destructive,
    "idempotentHint" to idempotent,
    "openWorldHint" to openWorld,
)

private val READ = ann(readOnly = true, idempotent = true)

private fun invalid(detail: String) =
    McpToolResult.Err(McpToolError.Failed(McpFailReason.InvalidArgument, detail))

private fun <T> McpOpResult<T>.toResult(
    text: (T) -> String,
    structured: (T) -> JSONObject? = { null },
): McpToolResult = when (this) {
    is McpOpResult.Ok -> McpToolResult.Ok(text(value), structured(value))
    is McpOpResult.Failed -> McpToolResult.Err(error)
}

private fun <T> McpOpResult<List<T>>.toScopedListResult(
    ctx: McpToolContext,
    noun: String,
    key: String,
    target: (T) -> AccessTarget,
    toJson: (T) -> JSONObject,
): McpToolResult = when (this) {
    is McpOpResult.Ok -> {
        val visible = value.filter { ctx.caller.effectivePermission.allowsTarget(target(it)) }
        McpToolResult.Ok(
            text = "${visible.size} $noun",
            structured = JSONObject().put(key, JSONArray().also { a -> visible.forEach { a.put(toJson(it)) } }),
        )
    }
    is McpOpResult.Failed -> McpToolResult.Err(error)
}

private fun McpOpResult<Unit>.done(text: String): McpToolResult = when (this) {
    is McpOpResult.Ok -> McpToolResult.Ok(text)
    is McpOpResult.Failed -> McpToolResult.Err(error)
}

private fun envIdProp() = prop("integer", "Environment id, as reported by environments/list.")
private fun sessionIdProp() = prop("string", "Session key, as reported by sessions/list.")

/** The session a `sessionId` argument names, or null when unknown or unlistable. */
private suspend fun McpToolContext.sessionByKey(key: String): McpSession? =
    when (val result = backend.sessions.list()) {
        is McpOpResult.Ok -> result.value.firstOrNull { it.id == key }
        is McpOpResult.Failed -> null
    }

/**
 * Target lambda shared by the object-bound `sessions/` tools. A session that
 * does not exist resolves to [AccessTarget.None] — the call then fails with
 * NotFound inside the operation; a session list that cannot be read resolves to
 * null so the dispatcher fails closed instead of skipping the scope check.
 */
private suspend fun McpToolContext.sessionTarget(args: JSONObject): AccessTarget? {
    val key = args.str("sessionId") ?: return AccessTarget.None
    return when (val result = backend.sessions.list()) {
        is McpOpResult.Ok -> result.value.firstOrNull { it.id == key }?.target ?: AccessTarget.None
        is McpOpResult.Failed -> null
    }
}

private suspend fun McpToolContext.confirmCommand(sessionKey: String, command: String): Boolean {
    if (!caller.effectivePermission.needsConfirmation(command)) return true
    val session = sessionByKey(sessionKey)
    return backend.confirmations.request(
        McpPendingConfirmation(
            id = McpConfirmationGate.newId(),
            serviceId = caller.service.id,
            serviceName = caller.service.name,
            sessionKey = sessionKey,
            environmentId = session?.environmentId,
            command = command,
            createdAt = System.currentTimeMillis(),
        ),
    )
}

private val pendingSendKeyBuffers: MutableMap<McpConfirmationGate, ConcurrentHashMap<String, String>> =
    Collections.synchronizedMap(WeakHashMap())

private fun sendKeyBuffersFor(gate: McpConfirmationGate): ConcurrentHashMap<String, String> =
    synchronized(pendingSendKeyBuffers) {
        pendingSendKeyBuffers.getOrPut(gate) { ConcurrentHashMap() }
    }

private data class SendKeysPlan(
    val submitted: List<String>,
    val nextBuffer: String,
)

private fun planSendKeys(existingBuffer: String, strokes: List<McpKeyStroke>): SendKeysPlan {
    val line = StringBuilder(existingBuffer)
    val submitted = mutableListOf<String>()
    for (stroke in strokes) {
        when (stroke) {
            is McpKeyStroke.Text -> {
                val text = stroke.text
                var i = 0
                var sawControlInStroke = false
                while (i < text.length) {
                    val cp = text.codePointAt(i)
                    val charCount = Character.charCount(cp)
                    if (cp == '\r'.code || cp == '\n'.code) {
                        if (cp == '\r'.code && i + charCount < text.length && text.codePointAt(i + charCount) == '\n'.code) {
                            i += charCount
                        }
                        submitted += line.toString()
                        line.clear()
                        sawControlInStroke = false
                    } else {
                        line.appendCodePoint(cp)
                        if (Character.getType(cp) == Character.CONTROL.toInt()) {
                            sawControlInStroke = true
                        }
                    }
                    i += charCount
                }
                if (sawControlInStroke) {
                    submitted += line.toString()
                    line.clear()
                }
            }
            is McpKeyStroke.Key -> when (stroke.key) {
                McpSpecialKey.Enter -> {
                    submitted += line.toString()
                    line.clear()
                }
                McpSpecialKey.Backspace -> {
                    if (line.isNotEmpty()) {
                        val lastStart = line.offsetByCodePoints(line.length, -1)
                        line.delete(lastStart, line.length)
                    }
                }
                McpSpecialKey.CtrlC, McpSpecialKey.CtrlD, McpSpecialKey.CtrlZ -> {
                    line.clear()
                }
                else -> Unit
            }
        }
    }
    return SendKeysPlan(submitted = submitted, nextBuffer = line.toString())
}

private suspend fun McpToolContext.sendKeysCall(): McpToolResult {
    val key = args.str("sessionId")?.takeIf { it.isNotBlank() }
        ?: return invalid("sessionId is required")
    val strokes = parseKeyStrokes(args.opt("keys"))
        ?.takeIf { it.isNotEmpty() }
        ?: return invalid("keys must be a non-empty array of strokes")
    val buffers = sendKeyBuffersFor(backend.confirmations)
    val existing = buffers[key].orEmpty()
    val plan = planSendKeys(existing, strokes)
    if (plan.submitted.any { caller.effectivePermission.needsConfirmation(it) }) {
        val pendingCommand = plan.submitted.joinToString("\n")
        if (!confirmCommand(key, pendingCommand)) {
            return McpToolResult.Err(McpToolError.UserDenied)
        }
    }
    val result = backend.sessions.sendKeys(key, strokes)
    if (result is McpOpResult.Ok) {
        if (plan.nextBuffer.isEmpty()) buffers.remove(key) else buffers[key] = plan.nextBuffer
    }
    return result.done("Sent ${strokes.size} strokes")
}

private suspend fun McpToolContext.runCommandCall(): McpToolResult {
    val key = args.str("sessionId")?.takeIf { it.isNotBlank() }
        ?: return invalid("sessionId is required")
    val command = args.str("command")?.takeIf { it.isNotBlank() }
        ?: return invalid("command is required")
    val timeoutSeconds = if (args.has("timeoutSeconds")) {
        args.int("timeoutSeconds")?.takeIf { it in 1..3600 }
            ?: return invalid("timeoutSeconds must be an integer between 1 and 3600")
    } else {
        DEFAULT_COMMAND_TIMEOUT_SECONDS
    }
    if (!confirmCommand(key, command)) return McpToolResult.Err(McpToolError.UserDenied)
    return backend.sessions
        .runCommand(
            sessionKey = key,
            command = command,
            timeoutMs = timeoutSeconds * 1000L,
            source = McpCommandSource(caller.service.id, caller.service.name),
            progress = progress,
        )
        .toResult(
            text = { result ->
                when {
                    result.timedOut -> "Command timed out"
                    result.exitCode != null -> "Command finished with exit code ${result.exitCode}"
                    else -> "Command finished"
                }
            },
            structured = { it.toJson() },
        )
}

private const val DEFAULT_COMMAND_TIMEOUT_SECONDS = 300

// -- the catalog ----------------------------------------------------------------

/**
 * The built-in tool catalog, in deterministic order: environments, sessions,
 * files, ssh, plugins, sync, profiles, settings. Every entry declares its
 * [AccessZone]/[AccessLevel] gate and how its [AccessTarget] is derived; the
 * dispatcher filters `tools/list` per caller and re-checks `tools/call`.
 */
internal object McpToolCatalog {

    val all: List<McpTool> = listOf(
        // -- environments ------------------------------------------------------
        McpTool(
            name = "environments/list",
            title = "List environments",
            description = "Lists every Linux environment on the device with its status.",
            zone = AccessZone.Environments,
            level = AccessLevel.ReadOnly,
            inputSchema = schema(emptyList()),
            annotations = READ,
            call = { ctx ->
                ctx.backend.environments.list().toScopedListResult(
                    ctx = ctx,
                    noun = "environments",
                    key = "environments",
                    target = { AccessTarget.Environment(it.id) },
                    toJson = { it.toJson() },
                )
            },
        ),
        McpTool(
            name = "environments/details",
            title = "Environment details",
            description = "Shows one environment's full state: runtimes, shell, sessions, install state.",
            zone = AccessZone.Environments,
            level = AccessLevel.ReadOnly,
            inputSchema = schema(listOf("environmentId"), "environmentId" to envIdProp()),
            annotations = READ,
            target = { ctx -> ctx.args.lng("environmentId")?.let { AccessTarget.Environment(it) } ?: AccessTarget.None },
            call = { ctx ->
                val id = ctx.args.lng("environmentId") ?: return@McpTool invalid("environmentId is required")
                ctx.backend.environments.details(id).toResult(
                    text = { it.environment.name },
                    structured = { it.toJson() },
                )
            },
        ),
        McpTool(
            name = "environments/catalog",
            title = "Rootfs catalog",
            description = "Lists the downloadable rootfs entries the environment creation screen offers.",
            zone = AccessZone.Environments,
            level = AccessLevel.ReadOnly,
            inputSchema = schema(emptyList()),
            annotations = ann(readOnly = true, idempotent = true, openWorld = true),
            call = { ctx ->
                ctx.backend.environments.catalog().toResult(
                    text = { list -> "${list.size} catalog entries" },
                    structured = { list ->
                        JSONObject().put("entries", JSONArray().also { a -> list.forEach { a.put(it.toJson()) } })
                    },
                )
            },
        ),
        McpTool(
            name = "environments/runtimes",
            title = "Runtime choices",
            description = "Lists the built-in and plugin-provided runtime choices environment creation offers on this device.",
            zone = AccessZone.Environments,
            level = AccessLevel.ReadOnly,
            inputSchema = schema(emptyList()),
            annotations = READ,
            call = { ctx ->
                ctx.backend.environments.runtimes().toResult(
                    text = { list -> "${list.size} runtime choices" },
                    structured = { list ->
                        JSONObject().put("runtimes", JSONArray().also { a -> list.forEach { a.put(it.toJson()) } })
                    },
                )
            },
        ),
        McpTool(
            name = "environments/create",
            title = "Create environment",
            description = "Creates an environment record for a distribution. Installing its rootfs is a separate step.",
            zone = AccessZone.Environments,
            level = AccessLevel.Operate,
            inputSchema = schema(
                listOf("distribution"),
                "distribution" to prop("string", "Distribution id, e.g. \"debian\" or \"termux\"."),
                "name" to prop("string", "Display name; defaults to the distribution label."),
                "runtime" to prop("string", "Runtime to run under.", "enum" to JSONArray(listOf("avf", "proot", "chroot-ng", "chroot", "termux", "plugin"))),
                "profileId" to prop("string", "Runtime profile id; defaults to the runtime's built-in profile."),
                "rootfsItemId" to prop("string", "Catalog entry to install from; omit for the default source."),
                "pluginRuntime" to prop("string", "Plugin runtime reference from environments/runtimes, as <plugin id>/<runtime id>."),
            ),
            annotations = ann(idempotent = false, openWorld = true),
            call = { ctx ->
                val spec = parseEnvironmentSpec(ctx.args)
                    ?: return@McpTool invalid("distribution is required; runtime must be a known runtime name")
                ctx.backend.environments.create(spec).toResult(
                    text = { "Created environment $it" },
                    structured = { JSONObject().put("environmentId", it) },
                )
            },
        ),
        McpTool(
            name = "environments/start",
            title = "Start environment",
            description = "Starts an environment's runtime so sessions can run in it.",
            zone = AccessZone.Environments,
            level = AccessLevel.Operate,
            inputSchema = schema(listOf("environmentId"), "environmentId" to envIdProp()),
            annotations = ann(openWorld = false),
            target = { ctx -> ctx.args.lng("environmentId")?.let { AccessTarget.Environment(it) } ?: AccessTarget.None },
            call = { ctx ->
                val id = ctx.args.lng("environmentId") ?: return@McpTool invalid("environmentId is required")
                ctx.backend.environments.start(id).done("Started")
            },
        ),
        McpTool(
            name = "environments/stop",
            title = "Stop environment",
            description = "Stops an environment's runtime and ends its sessions.",
            zone = AccessZone.Environments,
            level = AccessLevel.Operate,
            inputSchema = schema(listOf("environmentId"), "environmentId" to envIdProp()),
            annotations = ann(idempotent = true),
            target = { ctx -> ctx.args.lng("environmentId")?.let { AccessTarget.Environment(it) } ?: AccessTarget.None },
            call = { ctx ->
                val id = ctx.args.lng("environmentId") ?: return@McpTool invalid("environmentId is required")
                ctx.backend.environments.stop(id).done("Stopped")
            },
        ),
        McpTool(
            name = "environments/repair",
            title = "Repair environment",
            description = "Retries a failed or interrupted environment setup or install.",
            zone = AccessZone.Environments,
            level = AccessLevel.Operate,
            inputSchema = schema(listOf("environmentId"), "environmentId" to envIdProp()),
            annotations = ann(),
            target = { ctx -> ctx.args.lng("environmentId")?.let { AccessTarget.Environment(it) } ?: AccessTarget.None },
            call = { ctx ->
                val id = ctx.args.lng("environmentId") ?: return@McpTool invalid("environmentId is required")
                ctx.backend.environments.repair(id).done("Repair started")
            },
        ),
        McpTool(
            name = "environments/install",
            title = "Install rootfs",
            description = "Downloads and installs the environment's pending rootfs.",
            zone = AccessZone.Environments,
            level = AccessLevel.Operate,
            inputSchema = schema(listOf("environmentId"), "environmentId" to envIdProp()),
            annotations = ann(openWorld = true),
            target = { ctx -> ctx.args.lng("environmentId")?.let { AccessTarget.Environment(it) } ?: AccessTarget.None },
            call = { ctx ->
                val id = ctx.args.lng("environmentId") ?: return@McpTool invalid("environmentId is required")
                ctx.backend.environments.install(id).done("Install started")
            },
        ),
        McpTool(
            name = "environments/cancel-install",
            title = "Cancel install",
            description = "Cancels the environment's in-flight rootfs download or install.",
            zone = AccessZone.Environments,
            level = AccessLevel.Operate,
            inputSchema = schema(listOf("environmentId"), "environmentId" to envIdProp()),
            annotations = ann(idempotent = true),
            target = { ctx -> ctx.args.lng("environmentId")?.let { AccessTarget.Environment(it) } ?: AccessTarget.None },
            call = { ctx ->
                val id = ctx.args.lng("environmentId") ?: return@McpTool invalid("environmentId is required")
                ctx.backend.environments.cancelInstall(id).done("Install cancelled")
            },
        ),
        McpTool(
            name = "environments/edit",
            title = "Edit environment",
            description = "Changes an environment's name, runtime or runtime profile. At least one field is required.",
            zone = AccessZone.Environments,
            level = AccessLevel.Operate,
            inputSchema = schema(
                listOf("environmentId"),
                "environmentId" to envIdProp(),
                "name" to prop("string", "New display name."),
                "runtime" to prop("string", "New runtime.", "enum" to JSONArray(listOf("avf", "proot", "chroot-ng", "chroot", "termux", "plugin"))),
                "profileId" to prop("string", "New runtime profile id; empty string clears the choice."),
            ),
            annotations = ann(idempotent = true),
            target = { ctx -> ctx.args.lng("environmentId")?.let { AccessTarget.Environment(it) } ?: AccessTarget.None },
            call = { ctx ->
                val id = ctx.args.lng("environmentId") ?: return@McpTool invalid("environmentId is required")
                val edit = parseEnvironmentEdit(ctx.args) ?: return@McpTool invalid("runtime must be a known runtime name")
                if (edit.name == null && edit.runtime == null && edit.profileId == null) {
                    return@McpTool invalid("nothing to change: pass name, runtime or profileId")
                }
                ctx.backend.environments.edit(id, edit).done("Updated")
            },
        ),
        McpTool(
            name = "environments/export",
            title = "Export environment",
            description = "Packs an environment into a temporary backup file and returns a one-time download ticket in fileName for GET /mcp/backups/download (or GET /api/backups/download) with Authorization: Bearer <fileName>; deleted after the HTTP response completes or after 30 minutes.",
            zone = AccessZone.Environments,
            level = AccessLevel.Manage,
            inputSchema = schema(listOf("environmentId"), "environmentId" to envIdProp()),
            annotations = ann(openWorld = false),
            target = { ctx -> ctx.args.lng("environmentId")?.let { AccessTarget.Environment(it) } ?: AccessTarget.None },
            call = { ctx ->
                val id = ctx.args.lng("environmentId") ?: return@McpTool invalid("environmentId is required")
                ctx.backend.environments.export(id, ctx.progress).toResult(
                    text = { "Exported ${it.fileName} (${it.sizeBytes} bytes)" },
                    structured = { it.toJson() },
                )
            },
        ),
        McpTool(
            name = "environments/import",
            title = "Import backup",
            description = "Imports a backup archive into a new environment from an app-storage path or an opaque mcp-upload:<ticket> returned by POST /mcp/<service>/backups/upload (or POST /api/backups/upload).",
            zone = AccessZone.Environments,
            level = AccessLevel.Manage,
            inputSchema = schema(
                listOf("path"),
                "path" to prop("string", "Path inside app storage or an opaque mcp-upload:<ticket> returned by the backup upload endpoint."),
                "name" to prop("string", "Display name for the imported environment; defaults to the archive's own name."),
            ),
            annotations = ann(openWorld = false),
            call = { ctx ->
                val path = ctx.args.str("path")?.takeIf { it.isNotBlank() }
                    ?: return@McpTool invalid("path is required")
                val name = ctx.args.str("name")?.takeIf { it.isNotBlank() }
                ctx.backend.environments.import(McpImportSource(path, name), ctx.progress).toResult(
                    text = { "Imported environment $it" },
                    structured = { JSONObject().put("environmentId", it) },
                )
            },
        ),
        McpTool(
            name = "environments/clone",
            title = "Clone environment",
            description = "Duplicates an environment's files and settings under a new id.",
            zone = AccessZone.Environments,
            level = AccessLevel.Operate,
            inputSchema = schema(
                listOf("environmentId"),
                "environmentId" to envIdProp(),
                "name" to prop("string", "Name for the clone; defaults to the source name plus a suffix."),
            ),
            annotations = ann(openWorld = false),
            target = { ctx -> ctx.args.lng("environmentId")?.let { AccessTarget.Environment(it) } ?: AccessTarget.None },
            call = { ctx ->
                val id = ctx.args.lng("environmentId") ?: return@McpTool invalid("environmentId is required")
                ctx.backend.environments.clone(id, ctx.args.str("name")).toResult(
                    text = { "Cloned environment $it" },
                    structured = { JSONObject().put("environmentId", it) },
                )
            },
        ),
        McpTool(
            name = "environments/delete",
            title = "Delete environment",
            description = "Deletes an environment and its files. This cannot be undone.",
            zone = AccessZone.Environments,
            level = AccessLevel.Manage,
            inputSchema = schema(listOf("environmentId"), "environmentId" to envIdProp()),
            annotations = ann(destructive = true),
            target = { ctx -> ctx.args.lng("environmentId")?.let { AccessTarget.Environment(it) } ?: AccessTarget.None },
            call = { ctx ->
                val id = ctx.args.lng("environmentId") ?: return@McpTool invalid("environmentId is required")
                ctx.backend.environments.delete(id).done("Deleted")
            },
        ),
        McpTool(
            name = "environments/delete-all",
            title = "Delete environments",
            description = "Deletes several environments at once. Every id must be inside the caller's scope.",
            zone = AccessZone.Environments,
            level = AccessLevel.Manage,
            inputSchema = schema(
                listOf("environmentIds"),
                "environmentIds" to prop("array", "Environment ids to delete.", "items" to obj("type" to "integer"), "minItems" to 1),
            ),
            annotations = ann(destructive = true),
            call = { ctx ->
                val ids = ctx.args.longs("environmentIds")?.takeIf { it.isNotEmpty() }
                    ?: return@McpTool invalid("environmentIds must be a non-empty array")
                // Every id is scope-checked before anything is deleted.
                val denied = ids.any { id -> !ctx.caller.effectivePermission.allowsTarget(AccessTarget.Environment(id)) }
                if (denied) return@McpTool McpToolResult.Err(McpToolError.PermissionDenied)
                ctx.backend.environments.deleteAll(ids.toSet()).done("Deleted ${ids.size} environments")
            },
        ),

        // -- sessions ------------------------------------------------------------
        McpTool(
            name = "sessions/list",
            title = "List sessions",
            description = "Lists every open terminal session, local environments and SSH hosts alike.",
            zone = AccessZone.Sessions,
            level = AccessLevel.ReadOnly,
            inputSchema = schema(emptyList()),
            annotations = READ,
            call = { ctx ->
                ctx.backend.sessions.list().toScopedListResult(
                    ctx = ctx,
                    noun = "sessions",
                    key = "sessions",
                    target = { it.target },
                    toJson = { it.toJson() },
                )
            },
        ),
        McpTool(
            name = "sessions/new",
            title = "New session",
            description = "Opens a new terminal session in an environment.",
            zone = AccessZone.Sessions,
            level = AccessLevel.Operate,
            inputSchema = schema(
                listOf("environmentId"),
                "environmentId" to envIdProp(),
                "title" to prop("string", "Session title shown on its tab."),
            ),
            annotations = ann(openWorld = false),
            target = { ctx -> ctx.args.lng("environmentId")?.let { AccessTarget.Environment(it) } ?: AccessTarget.None },
            call = { ctx ->
                val id = ctx.args.lng("environmentId") ?: return@McpTool invalid("environmentId is required")
                ctx.backend.sessions.open(id, ctx.args.str("title")).toResult(
                    text = { "Opened session ${it.id}" },
                    structured = { it.toJson() },
                )
            },
        ),
        McpTool(
            name = "sessions/close",
            title = "Close session",
            description = "Closes a terminal session and ends its process.",
            zone = AccessZone.Sessions,
            level = AccessLevel.Operate,
            inputSchema = schema(listOf("sessionId"), "sessionId" to sessionIdProp()),
            annotations = ann(),
            target = { ctx -> ctx.sessionTarget(ctx.args) },
            call = { ctx ->
                val key = ctx.args.str("sessionId")?.takeIf { it.isNotBlank() }
                    ?: return@McpTool invalid("sessionId is required")
                ctx.backend.sessions.close(key).done("Closed")
            },
        ),
        McpTool(
            name = "sessions/screen",
            title = "Session screen",
            description = "Reads the text currently visible in a session's terminal.",
            zone = AccessZone.Sessions,
            level = AccessLevel.ReadOnly,
            inputSchema = schema(
                listOf("sessionId"),
                "sessionId" to sessionIdProp(),
                "lines" to prop("integer", "Keep only the last N lines; omit for the whole screen."),
            ),
            annotations = READ,
            target = { ctx -> ctx.sessionTarget(ctx.args) },
            call = { ctx ->
                val key = ctx.args.str("sessionId")?.takeIf { it.isNotBlank() }
                    ?: return@McpTool invalid("sessionId is required")
                val lines = if (ctx.args.has("lines")) {
                    ctx.args.int("lines")?.takeIf { it in 1..10000 }
                        ?: return@McpTool invalid("lines must be an integer between 1 and 10000")
                } else {
                    null
                }
                ctx.backend.sessions.screen(key).toResult(
                    text = { text ->
                        if (lines == null) text else text.lines().takeLast(lines).joinToString("\n")
                    },
                    structured = { JSONObject().put("text", it) },
                )
            },
        ),
        McpTool(
            name = "sessions/send-keys",
            title = "Send keys",
            description = "Types text and special keys into a session's terminal. Submitting input (enter, newlines or control characters) goes through the service's command confirmation gate.",
            zone = AccessZone.Sessions,
            level = AccessLevel.Operate,
            inputSchema = schema(
                listOf("sessionId", "keys"),
                "sessionId" to sessionIdProp(),
                "keys" to prop(
                    "array",
                    "Strokes in order: {\"type\":\"text\",\"text\":\"...\"} or {\"type\":\"key\",\"key\":\"enter\"}.",
                    "items" to obj(
                        "type" to "object",
                        "properties" to obj(
                            "type" to prop("string", "Stroke kind."),
                            "text" to prop("string", "Literal text for type=text."),
                            "key" to prop("string", "Key name for type=key.", "enum" to JSONArray(listOf("enter", "escape", "tab", "backspace", "delete", "up", "down", "left", "right", "page-up", "page-down", "home", "end", "ctrl-c", "ctrl-d", "ctrl-z", "ctrl-l"))),
                        ),
                    ),
                    "minItems" to 1,
                ),
            ),
            annotations = ann(openWorld = true),
            target = { ctx -> ctx.sessionTarget(ctx.args) },
            call = { ctx -> ctx.sendKeysCall() },
        ),
        McpTool(
            name = "sessions/run-command",
            title = "Run command",
            description = "Runs a shell command in a session and waits for it to finish, returning its output and exit code. Commands may require the person's confirmation depending on the service's approval setting.",
            zone = AccessZone.Sessions,
            level = AccessLevel.Operate,
            inputSchema = schema(
                listOf("sessionId", "command"),
                "sessionId" to sessionIdProp(),
                "command" to prop("string", "The shell command line to run."),
                "timeoutSeconds" to prop("integer", "Wait limit in seconds, 1-3600; default 300."),
            ),
            annotations = ann(openWorld = true),
            target = { ctx -> ctx.sessionTarget(ctx.args) },
            call = { ctx -> ctx.runCommandCall() },
        ),

        // -- files ------------------------------------------------------------------
        McpTool(
            name = "files/list",
            title = "List files",
            description = "Lists one directory inside an environment's home directory.",
            zone = AccessZone.Files,
            level = AccessLevel.ReadOnly,
            inputSchema = schema(
                listOf("environmentId"),
                "environmentId" to envIdProp(),
                "path" to prop("string", "Directory path relative to the environment home; omit or \".\" for home."),
            ),
            annotations = READ,
            target = { ctx -> ctx.args.lng("environmentId")?.let { AccessTarget.Environment(it) } ?: AccessTarget.None },
            call = { ctx ->
                val id = ctx.args.lng("environmentId") ?: return@McpTool invalid("environmentId is required")
                val path = ctx.args.str("path") ?: ""
                ctx.backend.files.list(id, path).toResult(
                    text = { list -> "${list.size} entries" },
                    structured = { list ->
                        JSONObject().put("entries", JSONArray().also { a -> list.forEach { a.put(it.toJson()) } })
                    },
                )
            },
        ),
        McpTool(
            name = "files/read",
            title = "Read file",
            description = "Reads a file inside an environment's home directory as UTF-8 text or Base64.",
            zone = AccessZone.Files,
            level = AccessLevel.ReadOnly,
            inputSchema = schema(
                listOf("environmentId", "path"),
                "environmentId" to envIdProp(),
                "path" to prop("string", "File path relative to the environment home."),
                "maxBytes" to prop("integer", "Read cap in bytes; default 1048576."),
            ),
            annotations = READ,
            target = { ctx -> ctx.args.lng("environmentId")?.let { AccessTarget.Environment(it) } ?: AccessTarget.None },
            call = { ctx ->
                val id = ctx.args.lng("environmentId") ?: return@McpTool invalid("environmentId is required")
                val path = ctx.args.str("path")?.takeIf { it.isNotBlank() }
                    ?: return@McpTool invalid("path is required")
                val maxBytes = if (ctx.args.has("maxBytes")) {
                    ctx.args.int("maxBytes")?.takeIf { it in 1..16 * 1024 * 1024 }
                        ?: return@McpTool invalid("maxBytes must be between 1 and 16777216")
                } else {
                    DEFAULT_READ_MAX_BYTES
                }
                ctx.backend.files.read(id, path, maxBytes).toResult(
                    text = { content ->
                        when (content) {
                            is McpFileContent.Text -> content.text
                            is McpFileContent.Base64 ->
                                "Binary file, ${content.sizeBytes} bytes (base64 in structuredContent)"
                        }
                    },
                    structured = { it.toJson() },
                )
            },
        ),
        McpTool(
            name = "files/write",
            title = "Write file",
            description = "Writes a file inside an environment's home directory, as text or Base64.",
            zone = AccessZone.Files,
            level = AccessLevel.Operate,
            inputSchema = schema(
                listOf("environmentId", "path"),
                "environmentId" to envIdProp(),
                "path" to prop("string", "File path relative to the environment home; parent directories are created."),
                "text" to prop("string", "UTF-8 content. Exactly one of text/base64."),
                "base64" to prop("string", "Base64-encoded bytes. Exactly one of text/base64."),
            ),
            annotations = ann(idempotent = true),
            target = { ctx -> ctx.args.lng("environmentId")?.let { AccessTarget.Environment(it) } ?: AccessTarget.None },
            call = { ctx ->
                val id = ctx.args.lng("environmentId") ?: return@McpTool invalid("environmentId is required")
                val path = ctx.args.str("path")?.takeIf { it.isNotBlank() }
                    ?: return@McpTool invalid("path is required")
                val content = when {
                    ctx.args.has("text") && !ctx.args.has("base64") ->
                        ctx.args.str("text")?.let { McpFileWrite.Text(it) }
                    ctx.args.has("base64") && !ctx.args.has("text") ->
                        ctx.args.str("base64")?.let { McpFileWrite.Base64(it) }
                    else -> null
                } ?: return@McpTool invalid("pass exactly one of text or base64")
                ctx.backend.files.write(id, path, content).done("Wrote $path")
            },
        ),
        McpTool(
            name = "files/delete",
            title = "Delete file",
            description = "Deletes a file or directory inside an environment's home directory.",
            zone = AccessZone.Files,
            level = AccessLevel.Manage,
            inputSchema = schema(
                listOf("environmentId", "path"),
                "environmentId" to envIdProp(),
                "path" to prop("string", "Path relative to the environment home; \"\" or \".\" is not allowed."),
                "recursive" to prop("boolean", "Required to delete a non-empty directory."),
            ),
            annotations = ann(destructive = true),
            target = { ctx -> ctx.args.lng("environmentId")?.let { AccessTarget.Environment(it) } ?: AccessTarget.None },
            call = { ctx ->
                val id = ctx.args.lng("environmentId") ?: return@McpTool invalid("environmentId is required")
                val path = ctx.args.str("path")?.takeIf { it.isNotBlank() }
                    ?: return@McpTool invalid("path is required")
                val recursive = ctx.args.bool("recursive") ?: false
                ctx.backend.files.delete(id, path, recursive).done("Deleted $path")
            },
        ),

        // -- ssh ---------------------------------------------------------------------
        McpTool(
            name = "ssh/list",
            title = "List SSH hosts",
            description = "Lists the saved SSH hosts the app knows, including example entries.",
            zone = AccessZone.Ssh,
            level = AccessLevel.ReadOnly,
            inputSchema = schema(emptyList()),
            annotations = READ,
            call = { ctx ->
                ctx.backend.ssh.listHosts().toScopedListResult(
                    ctx = ctx,
                    noun = "hosts",
                    key = "hosts",
                    target = { AccessTarget.SshHost(it.id) },
                    toJson = { it.toJson() },
                )
            },
        ),
        McpTool(
            name = "ssh/connect",
            title = "Connect SSH host",
            description = "Opens a shell session on an SSH host without user interaction; interactive sign-in steps report NeedsAuth.",
            zone = AccessZone.Ssh,
            level = AccessLevel.Operate,
            inputSchema = schema(listOf("hostId"), "hostId" to prop("string", "SSH host id, as reported by ssh/list.")),
            annotations = ann(openWorld = true),
            target = { ctx -> ctx.args.str("hostId")?.let { AccessTarget.SshHost(it) } ?: AccessTarget.None },
            call = { ctx ->
                val hostId = ctx.args.str("hostId")?.takeIf { it.isNotBlank() }
                    ?: return@McpTool invalid("hostId is required")
                ctx.backend.ssh.connect(hostId).toResult(
                    text = { "Opened SSH session ${it.sessionKey}" },
                    structured = { it.toJson() },
                )
            },
        ),
        McpTool(
            name = "ssh/save",
            title = "Save SSH host",
            description = "Creates or updates a saved SSH host, including its authentication method (password or key).",
            zone = AccessZone.Ssh,
            level = AccessLevel.Operate,
            inputSchema = schema(
                listOf("address", "username"),
                "id" to prop("string", "Existing host id to update; omit to create a new host."),
                "name" to prop("string", "Display name; defaults to the host address when blank."),
                "address" to prop("string", "Host name or IP address."),
                "username" to prop("string", "SSH login username."),
                "port" to prop("integer", "TCP port between 1 and 65535; defaults to 22."),
                "authMethod" to prop("string", "Sign-in method: \"password\" (default) or \"key\"."),
                "keyId" to prop("string", "Saved SSH key id when authMethod is \"key\"."),
            ),
            annotations = ann(idempotent = true),
            target = { ctx ->
                ctx.args.str("id")?.takeIf { it.isNotBlank() }?.let { AccessTarget.SshHost(it) }
                    ?: AccessTarget.None
            },
            call = { ctx ->
                val address = ctx.args.str("address")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: return@McpTool invalid("address is required")
                val username = ctx.args.str("username")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: return@McpTool invalid("username is required")
                val port = if (ctx.args.has("port") && !ctx.args.isNull("port")) {
                    val raw = ctx.args.opt("port") as? Number
                        ?: return@McpTool invalid("port must be an integer between 1 and 65535")
                    val asInt = raw.toInt()
                    if (raw.toDouble() != asInt.toDouble() || asInt !in 1..65535) {
                        return@McpTool invalid("port must be an integer between 1 and 65535")
                    }
                    asInt
                } else {
                    22
                }
                val authMethod = ctx.args.str("authMethod")?.trim()?.takeIf { it.isNotEmpty() } ?: "password"
                val keyId = ctx.args.str("keyId")?.trim()?.takeIf { it.isNotEmpty() }
                val draft = McpSshHostDraft(
                    id = ctx.args.str("id")?.trim()?.takeIf { it.isNotEmpty() },
                    name = ctx.args.str("name")?.trim(),
                    address = address,
                    username = username,
                    port = port,
                    authMethod = authMethod,
                    keyId = keyId,
                )
                ctx.backend.ssh.saveHost(draft).toResult(
                    text = { "Saved SSH host ${it.id}" },
                    structured = { it.toJson() },
                )
            },
        ),
        McpTool(
            name = "ssh/delete",
            title = "Delete SSH host",
            description = "Deletes a saved SSH host, closes its live sessions and forgets any cached credentials.",
            zone = AccessZone.Ssh,
            level = AccessLevel.Manage,
            inputSchema = schema(
                listOf("hostId"),
                "hostId" to prop("string", "SSH host id, as reported by ssh/list."),
            ),
            annotations = ann(destructive = true),
            target = { ctx -> ctx.args.str("hostId")?.takeIf { it.isNotBlank() }?.let { AccessTarget.SshHost(it) } ?: AccessTarget.None },
            call = { ctx ->
                val hostId = ctx.args.str("hostId")?.takeIf { it.isNotBlank() }
                    ?: return@McpTool invalid("hostId is required")
                ctx.backend.ssh.deleteHost(hostId).done("Deleted SSH host $hostId")
            },
        ),
        McpTool(
            name = "ssh/keys",
            title = "List SSH keys",
            description = "Lists saved SSH keys (public key, fingerprint and usage); private keys never leave the device.",
            zone = AccessZone.Ssh,
            level = AccessLevel.ReadOnly,
            inputSchema = schema(emptyList()),
            annotations = READ,
            call = { ctx ->
                ctx.backend.ssh.listKeys().toResult(
                    text = { list -> "${list.size} keys" },
                    structured = { list ->
                        JSONObject().put("keys", JSONArray().also { a -> list.forEach { a.put(it.toJson()) } })
                    },
                )
            },
        ),
        McpTool(
            name = "ssh/save-key",
            title = "Save SSH key",
            description = "Generates, imports or renames an SSH key on the device; private material never leaves the device.",
            zone = AccessZone.Ssh,
            level = AccessLevel.Operate,
            inputSchema = schema(
                listOf("name"),
                "id" to prop("string", "Existing key id to rename; omit to generate or import a new key."),
                "name" to prop("string", "Display name for the key."),
                "type" to prop("string", "Key algorithm when generating: \"ed25519\" (default), \"ecdsa-p384\" or \"rsa\"."),
                "privateKey" to prop("string", "OpenSSH or PEM private key text to import; omit to generate a new key pair."),
                "passphrase" to prop("string", "Optional passphrase protecting the private key."),
            ),
            annotations = ann(),
            call = { ctx ->
                val name = ctx.args.str("name")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: return@McpTool invalid("name is required")
                val draft = McpSshKeyDraft(
                    id = ctx.args.str("id")?.trim()?.takeIf { it.isNotEmpty() },
                    name = name,
                    type = ctx.args.str("type")?.trim()?.takeIf { it.isNotEmpty() },
                    privateKey = ctx.args.str("privateKey")?.takeIf { it.isNotEmpty() },
                    passphrase = ctx.args.str("passphrase"),
                )
                ctx.backend.ssh.saveKey(draft).toResult(
                    text = { "Saved SSH key ${it.id}" },
                    structured = { it.toJson() },
                )
            },
        ),
        McpTool(
            name = "ssh/delete-key",
            title = "Delete SSH key",
            description = "Deletes a saved SSH key and clears key references from hosts that used it.",
            zone = AccessZone.Ssh,
            level = AccessLevel.Manage,
            inputSchema = schema(
                listOf("keyId"),
                "keyId" to prop("string", "SSH key id, as reported by ssh/keys."),
            ),
            annotations = ann(destructive = true),
            call = { ctx ->
                val keyId = ctx.args.str("keyId")?.takeIf { it.isNotBlank() }
                    ?: return@McpTool invalid("keyId is required")
                ctx.backend.ssh.deleteKey(keyId).done("Deleted SSH key $keyId")
            },
        ),

        // -- plugins -------------------------------------------------------------------
        McpTool(
            name = "plugins/list",
            title = "List plugins",
            description = "Lists installed plugins with enabled state and integrity flags.",
            zone = AccessZone.Plugins,
            level = AccessLevel.ReadOnly,
            inputSchema = schema(emptyList()),
            annotations = READ,
            call = { ctx ->
                ctx.backend.plugins.list().toResult(
                    text = { list -> "${list.size} plugins" },
                    structured = { list ->
                        JSONObject().put("plugins", JSONArray().also { a -> list.forEach { a.put(it.toJson()) } })
                    },
                )
            },
        ),
        McpTool(
            name = "plugins/catalog",
            title = "Plugin catalog",
            description = "Lists the plugins offered by the download catalog.",
            zone = AccessZone.Plugins,
            level = AccessLevel.ReadOnly,
            inputSchema = schema(emptyList()),
            annotations = ann(readOnly = true, idempotent = true, openWorld = true),
            call = { ctx ->
                ctx.backend.plugins.catalog().toResult(
                    text = { state ->
                        when (state) {
                            is McpPluginCatalogState.Ready -> "Catalog ready (${state.entries.size} entries)"
                            McpPluginCatalogState.Loading -> "Catalog loading"
                            McpPluginCatalogState.Unavailable -> "Catalog unavailable"
                        }
                    },
                    structured = { it.toJson() },
                )
            },
        ),
        McpTool(
            name = "plugins/install",
            title = "Install plugin",
            description = "Downloads and installs a plugin from the catalog.",
            zone = AccessZone.Plugins,
            level = AccessLevel.Operate,
            inputSchema = schema(listOf("pluginId"), "pluginId" to prop("string", "Catalog plugin id, as reported by plugins/catalog.")),
            annotations = ann(openWorld = true),
            call = { ctx ->
                val pluginId = ctx.args.str("pluginId")?.takeIf { it.isNotBlank() }
                    ?: return@McpTool invalid("pluginId is required")
                ctx.backend.plugins.install(pluginId, ctx.progress).toResult(
                    text = { it.message ?: "Installed ${it.name ?: it.pluginId ?: pluginId}" },
                    structured = { it.toJson() },
                )
            },
        ),
        McpTool(
            name = "plugins/set-enabled",
            title = "Enable or disable plugin",
            description = "Turns an installed plugin on or off.",
            zone = AccessZone.Plugins,
            level = AccessLevel.Operate,
            inputSchema = schema(
                listOf("pluginId", "enabled"),
                "pluginId" to prop("string", "Installed plugin id."),
                "enabled" to prop("boolean", "Whether the plugin should be enabled."),
            ),
            annotations = ann(idempotent = true),
            call = { ctx ->
                val pluginId = ctx.args.str("pluginId")?.takeIf { it.isNotBlank() }
                    ?: return@McpTool invalid("pluginId is required")
                val enabled = ctx.args.bool("enabled") ?: return@McpTool invalid("enabled is required")
                ctx.backend.plugins.setEnabled(pluginId, enabled).done(if (enabled) "Enabled" else "Disabled")
            },
        ),
        McpTool(
            name = "plugins/uninstall",
            title = "Uninstall plugin",
            description = "Removes an installed plugin and its data.",
            zone = AccessZone.Plugins,
            level = AccessLevel.Manage,
            inputSchema = schema(listOf("pluginId"), "pluginId" to prop("string", "Installed plugin id.")),
            annotations = ann(destructive = true),
            call = { ctx ->
                val pluginId = ctx.args.str("pluginId")?.takeIf { it.isNotBlank() }
                    ?: return@McpTool invalid("pluginId is required")
                ctx.backend.plugins.uninstall(pluginId).done("Uninstalled")
            },
        ),
        McpTool(
            name = "plugins/run",
            title = "Run plugin contribution",
            description = "Runs one of an installed plugin's contributions — a terminal action, environment action or panel — inside an environment.",
            zone = AccessZone.Plugins,
            level = AccessLevel.Operate,
            inputSchema = schema(
                listOf("pluginId", "contributionId", "environmentId"),
                "pluginId" to prop("string", "Installed plugin id."),
                "contributionId" to prop("string", "Contribution id declared in the plugin manifest."),
                "environmentId" to envIdProp(),
                "values" to prop("object", "Field values for a panel or parameters for an action."),
            ),
            annotations = ann(openWorld = true),
            target = { ctx -> ctx.args.lng("environmentId")?.let { AccessTarget.Environment(it) } ?: AccessTarget.None },
            call = { ctx ->
                val pluginId = ctx.args.str("pluginId")?.takeIf { it.isNotBlank() }
                    ?: return@McpTool invalid("pluginId is required")
                val contributionId = ctx.args.str("contributionId")?.takeIf { it.isNotBlank() }
                    ?: return@McpTool invalid("contributionId is required")
                val environmentId = ctx.args.lng("environmentId")
                    ?: return@McpTool invalid("environmentId is required")
                ctx.backend.plugins.run(
                    pluginId = pluginId,
                    contributionId = contributionId,
                    environmentId = environmentId,
                    values = ctx.args.obj("values"),
                    progress = ctx.progress,
                ).toResult(
                    text = { it.message ?: "Plugin run ${it.status}" },
                    structured = { it.toJson() },
                )
            },
        ),
        McpTool(
            name = "plugins/contributions",
            title = "Plugin UI contributions",
            description = "Lists enabled plugin UI contributions: pages, panels, key layouts, color schemes and terminal actions.",
            zone = AccessZone.Plugins,
            level = AccessLevel.ReadOnly,
            inputSchema = schema(emptyList()),
            annotations = READ,
            call = { ctx ->
                ctx.backend.plugins.contributions().toResult(
                    text = { c ->
                        "${c.pages.size} pages, ${c.panels.size} panels, ${c.terminalActions.size} terminal actions"
                    },
                    structured = { it.toJson() },
                )
            },
        ),
        McpTool(
            name = "plugins/ui-open",
            title = "Open plugin UI",
            description = "Opens a plugin page or panel inside an environment and returns its component tree and initial state.",
            zone = AccessZone.Plugins,
            level = AccessLevel.ReadOnly,
            inputSchema = schema(
                listOf("pluginId", "targetId", "environmentId"),
                "pluginId" to prop("string", "Installed plugin id."),
                "targetId" to prop("string", "Page or panel id declared in the plugin manifest."),
                "environmentId" to envIdProp(),
            ),
            annotations = ann(readOnly = true, openWorld = true),
            target = { ctx -> ctx.args.lng("environmentId")?.let { AccessTarget.Environment(it) } ?: AccessTarget.None },
            call = { ctx ->
                val pluginId = ctx.args.str("pluginId")?.takeIf { it.isNotBlank() }
                    ?: return@McpTool invalid("pluginId is required")
                val targetId = ctx.args.str("targetId")?.takeIf { it.isNotBlank() }
                    ?: return@McpTool invalid("targetId is required")
                val environmentId = ctx.args.lng("environmentId")
                    ?: return@McpTool invalid("environmentId is required")
                ctx.backend.plugins.uiOpen(
                    pluginId = pluginId,
                    targetId = targetId,
                    environmentId = environmentId,
                ).toResult(
                    text = { it.message ?: it.title ?: "Opened $targetId" },
                    structured = { it.toJson() },
                )
            },
        ),
        McpTool(
            name = "plugins/ui-submit",
            title = "Submit plugin UI",
            description = "Submits a component event on a plugin page or panel inside an environment.",
            zone = AccessZone.Plugins,
            level = AccessLevel.Operate,
            inputSchema = schema(
                listOf("pluginId", "targetId", "environmentId", "component"),
                "pluginId" to prop("string", "Installed plugin id."),
                "targetId" to prop("string", "Page or panel id declared in the plugin manifest."),
                "environmentId" to envIdProp(),
                "component" to prop("string", "Component id that triggered the submit."),
                "values" to prop("object", "Current component values keyed by component id."),
                "rowId" to prop("string", "Tapped list row id when a list row triggered the submit."),
            ),
            annotations = ann(openWorld = true),
            target = { ctx -> ctx.args.lng("environmentId")?.let { AccessTarget.Environment(it) } ?: AccessTarget.None },
            call = { ctx ->
                val pluginId = ctx.args.str("pluginId")?.takeIf { it.isNotBlank() }
                    ?: return@McpTool invalid("pluginId is required")
                val targetId = ctx.args.str("targetId")?.takeIf { it.isNotBlank() }
                    ?: return@McpTool invalid("targetId is required")
                val environmentId = ctx.args.lng("environmentId")
                    ?: return@McpTool invalid("environmentId is required")
                val component = ctx.args.str("component")?.takeIf { it.isNotBlank() }
                    ?: return@McpTool invalid("component is required")
                ctx.backend.plugins.uiSubmit(
                    pluginId = pluginId,
                    targetId = targetId,
                    environmentId = environmentId,
                    component = component,
                    values = ctx.args.obj("values"),
                    rowId = ctx.args.str("rowId")?.takeIf { it.isNotBlank() },
                    progress = ctx.progress,
                ).toResult(
                    text = { it.message ?: if (it.ok) "Submitted $component" else "Plugin UI submit failed" },
                    structured = { it.toJson() },
                )
            },
        ),

        // -- sync ----------------------------------------------------------------------
        McpTool(
            name = "sync/status",
            title = "Sync status",
            description = "Reports the sync configuration state and the last run's outcome.",
            zone = AccessZone.Sync,
            level = AccessLevel.ReadOnly,
            inputSchema = schema(emptyList()),
            annotations = READ,
            call = { ctx ->
                ctx.backend.sync.status().toResult(
                    text = { status ->
                        when {
                            !status.configured -> "Sync is not configured"
                            status.running -> "Sync is running"
                            else -> "Sync ${status.outcome ?: "idle"}"
                        }
                    },
                    structured = { it.toJson() },
                )
            },
        ),
        McpTool(
            name = "sync/run",
            title = "Sync now",
            description = "Starts a sync pass and waits for it to settle.",
            zone = AccessZone.Sync,
            level = AccessLevel.Operate,
            inputSchema = schema(emptyList()),
            annotations = ann(openWorld = true),
            call = { ctx ->
                ctx.backend.sync.syncNow().toResult(
                    text = { status -> "Sync ${status.outcome ?: "finished"}" },
                    structured = { it.toJson() },
                )
            },
        ),
        McpTool(
            name = "sync/settings",
            title = "Read sync settings",
            description = "Reports non-secret sync settings and credential-presence flags; never returns saved passwords, tokens or passphrases.",
            zone = AccessZone.Settings,
            level = AccessLevel.ReadOnly,
            inputSchema = schema(emptyList()),
            annotations = READ,
            call = { ctx ->
                ctx.backend.sync.settings().toResult(
                    text = { settings ->
                        if (settings.configured) "Sync configured (${settings.method})" else "Sync is not configured"
                    },
                    structured = { it.toJson() },
                )
            },
        ),
        McpTool(
            name = "sync/configure",
            title = "Configure sync",
            description = "Updates sync destination settings and seals any provided credentials on the device. Omitting a secret leaves it unchanged; passing \"\" clears it. Setting a sync passphrase requires at least 8 characters and verifies against remote keys.",
            zone = AccessZone.Settings,
            level = AccessLevel.Operate,
            inputSchema = schema(
                emptyList(),
                "method" to prop("string", "Sync method: \"webdav\", \"workers\" or \"sftp\"."),
                "address" to prop("string", "HTTPS URL (WebDAV/Workers) or hostname (SFTP)."),
                "username" to prop("string", "Username (required for SFTP, optional for WebDAV)."),
                "directory" to prop("string", "Remote directory (WebDAV or SFTP)."),
                "port" to prop("integer", "SFTP port (1-65535, default 22)."),
                "authMethod" to prop("string", "SFTP authentication: \"password\" or \"key\"."),
                "keyId" to prop("string", "SSH key id when SFTP authMethod is \"key\", or null to clear."),
                "autoSync" to prop("boolean", "Enable or disable automatic sync."),
                "webdavPassword" to prop("string", "New WebDAV password to seal, or \"\" / null to clear."),
                "workersToken" to prop("string", "New Workers API token to seal, or \"\" / null to clear."),
                "passphrase" to prop("string", "New key-sync passphrase (at least 8 characters), or \"\" / null to disable key sync."),
                "currentPassphrase" to prop("string", "Existing key-sync passphrase when re-sealing remote keys to a new passphrase."),
            ),
            annotations = ann(idempotent = true),
            call = { ctx ->
                val patch = parseSyncConfigurePatch(ctx.args)
                    ?: return@McpTool invalid("a sync setting has the wrong type")
                if (patch.isEmpty) {
                    return@McpTool invalid("nothing to change: pass at least one sync setting")
                }
                ctx.backend.sync.configure(patch).toResult(
                    text = { settings ->
                        if (settings.configured) "Sync settings updated (${settings.method})" else "Sync settings updated"
                    },
                    structured = { it.toJson() },
                )
            },
        ),

        // -- runtime profiles -------------------------------------------------------------
        McpTool(
            name = "profiles/list",
            title = "List runtime profiles",
            description = "Lists the runtime profiles environments can run under. sharedStorageReadable is false while a PRoot or chroot-ng profile cannot read the phone's storage (All files access not granted): its sharedStorage switch and binds from phone storage are then left out of launches.",
            zone = AccessZone.RuntimeProfiles,
            level = AccessLevel.ReadOnly,
            inputSchema = schema(emptyList()),
            annotations = READ,
            call = { ctx ->
                ctx.backend.profiles.list().toResult(
                    text = { list -> "${list.size} profiles" },
                    structured = { list ->
                        JSONObject().put("profiles", JSONArray().also { a -> list.forEach { a.put(it.toJson()) } })
                    },
                )
            },
        ),
        McpTool(
            name = "profiles/save",
            title = "Save runtime profile",
            description = "Creates or updates a runtime profile and returns the saved profile. Built-in default profiles can be edited (their id and runtime stay fixed). Omit or leave id blank to create a new profile with a generated id.",
            zone = AccessZone.RuntimeProfiles,
            level = AccessLevel.Operate,
            inputSchema = schema(
                listOf("profile"),
                "profile" to prop("object", "The complete profile: runtime, binds, dns and the rest of the profiles/list shape; omit id to create a new profile."),
            ),
            annotations = ann(idempotent = true),
            call = { ctx ->
                val profileJson = ctx.args.obj("profile") ?: return@McpTool invalid("profile is required")
                val profile = parseRuntimeProfile(profileJson) ?: return@McpTool invalid("profile is malformed")
                ctx.backend.profiles.save(profile).toResult(
                    text = { saved -> "Saved profile ${saved.id}" },
                    structured = { saved -> JSONObject().put("profile", saved.toJson()) },
                )
            },
        ),
        McpTool(
            name = "profiles/delete",
            title = "Delete runtime profile",
            description = "Deletes a custom runtime profile and returns environments using it to their runtime's default. Built-in default profiles cannot be deleted.",
            zone = AccessZone.RuntimeProfiles,
            level = AccessLevel.Manage,
            inputSchema = schema(
                listOf("profileId"),
                "profileId" to prop("string", "Profile id, as reported by profiles/list."),
            ),
            annotations = ann(destructive = true),
            call = { ctx ->
                val profileId = ctx.args.str("profileId")?.takeIf { it.isNotBlank() }
                    ?: return@McpTool invalid("profileId is required")
                ctx.backend.profiles.delete(profileId).done("Deleted profile $profileId")
            },
        ),

        // -- settings ---------------------------------------------------------------------
        McpTool(
            name = "settings/read",
            title = "Read settings",
            description = "Reports the app settings external services may change.",
            zone = AccessZone.Settings,
            level = AccessLevel.ReadOnly,
            inputSchema = schema(emptyList()),
            annotations = READ,
            call = { ctx ->
                ctx.backend.settings.read().toResult(
                    text = { "Settings read" },
                    structured = { it.toJson() },
                )
            },
        ),
        McpTool(
            name = "settings/modify",
            title = "Modify settings",
            description = "Changes app settings. Only the fields passed are touched; secrets are never part of settings.",
            zone = AccessZone.Settings,
            level = AccessLevel.Manage,
            inputSchema = schema(
                emptyList(),
                "appearanceMode" to prop("string", "\"system\", \"light\" or \"dark\"."),
                "appearanceColor" to prop("string", "\"system\", \"blue\", \"green\" or \"terracotta\"."),
                "startPage" to prop("string", "\"environments\", \"sessions\" or \"plugins\"."),
                "homeShowLocal" to prop("boolean", "Show local environments on the home page."),
                "homeShowSsh" to prop("boolean", "Show SSH hosts on the home page."),
                "homeSshFirst" to prop("boolean", "List SSH hosts before local environments."),
                "language" to prop("string", "BCP-47 language tag or \"system\"."),
                "bellVibrate" to prop("boolean", "Vibrate on the terminal bell."),
                "keyVibrate" to prop("boolean", "Vibrate on key presses."),
                "gestureMode" to prop("boolean", "Gesture navigation mode."),
                "motionScale" to prop("number", "Motion scale factor."),
            ),
            annotations = ann(idempotent = true),
            call = { ctx ->
                val patch = parseSettingsPatch(ctx.args) ?: return@McpTool invalid("a settings field has the wrong type")
                if (patch.isEmpty) return@McpTool invalid("nothing to change: pass at least one setting")
                ctx.backend.settings.modify(patch).toResult(
                    text = { "Settings updated" },
                    structured = { it.toJson() },
                )
            },
        ),

        // -- access -----------------------------------------------------------------------
        McpTool(
            name = "access/templates",
            title = "List access templates",
            description = "Lists built-in and user permission templates.",
            zone = AccessZone.Settings,
            level = AccessLevel.ReadOnly,
            inputSchema = schema(emptyList()),
            annotations = READ,
            call = { ctx ->
                ctx.backend.access.listTemplates().toResult(
                    text = { list -> "${list.size} templates" },
                    structured = { list ->
                        JSONObject().put("templates", JSONArray().also { a -> list.forEach { a.put(it.toJson()) } })
                    },
                )
            },
        ),
        McpTool(
            name = "access/templates/save",
            title = "Save access template",
            description = "Creates or updates a user permission template. Built-in templates cannot be modified.",
            zone = AccessZone.Settings,
            level = AccessLevel.Operate,
            inputSchema = schema(
                listOf("template"),
                "template" to prop("object", "The template object: id, name and permission."),
            ),
            annotations = ann(idempotent = true),
            call = { ctx ->
                val templateJson = ctx.args.obj("template") ?: return@McpTool invalid("template is required")
                val template = parseAccessTemplate(templateJson) ?: return@McpTool invalid("template is malformed")
                ctx.backend.access.saveTemplate(template).toResult(
                    text = { saved -> "Saved template ${saved.id}" },
                    structured = { saved -> JSONObject().put("template", saved.toJson()) },
                )
            },
        ),
        McpTool(
            name = "access/templates/delete",
            title = "Delete access template",
            description = "Deletes a user permission template. Built-in templates cannot be deleted.",
            zone = AccessZone.Settings,
            level = AccessLevel.Manage,
            inputSchema = schema(
                listOf("templateId"),
                "templateId" to prop("string", "Template id, as reported by access/templates."),
            ),
            annotations = ann(destructive = true),
            call = { ctx ->
                val templateId = ctx.args.str("templateId")?.takeIf { it.isNotBlank() }
                    ?: return@McpTool invalid("templateId is required")
                ctx.backend.access.deleteTemplate(templateId).done("Deleted template $templateId")
            },
        ),
        McpTool(
            name = "access/services",
            title = "List MCP services",
            description = "Lists configured MCP services without exposing access tokens.",
            zone = AccessZone.Settings,
            level = AccessLevel.ReadOnly,
            inputSchema = schema(emptyList()),
            annotations = READ,
            call = { ctx ->
                ctx.backend.access.listServices().toResult(
                    text = { list -> "${list.size} services" },
                    structured = { list ->
                        JSONObject().put("services", JSONArray().also { a -> list.forEach { a.put(it.toJson()) } })
                    },
                )
            },
        ),
        McpTool(
            name = "access/services/permission",
            title = "Update MCP service permission",
            description = "Changes an MCP service's permission template or custom policy. Granting full access is forbidden.",
            zone = AccessZone.Settings,
            level = AccessLevel.Operate,
            inputSchema = schema(
                listOf("serviceId", "permission"),
                "serviceId" to prop("string", "Service id, as reported by access/services."),
                "permission" to prop("object", "Template reference ({templateId}) or custom permission object."),
            ),
            annotations = ann(idempotent = true),
            call = { ctx ->
                val serviceId = ctx.args.str("serviceId")?.takeIf { it.isNotBlank() }
                    ?: return@McpTool invalid("serviceId is required")
                val permJson = ctx.args.obj("permission") ?: return@McpTool invalid("permission is required")
                val permission = parseServicePermission(permJson)
                    ?: return@McpTool invalid("permission is malformed")
                ctx.backend.access.updateServicePermission(serviceId, permission)
                    .done("Updated permission for service $serviceId")
            },
        ),
        McpTool(
            name = "access/info",
            title = "Read remote access info",
            description = "Reports remote access status, port, TLS certificate metadata and paired browsers.",
            zone = AccessZone.Settings,
            level = AccessLevel.ReadOnly,
            inputSchema = schema(emptyList()),
            annotations = READ,
            call = { ctx ->
                ctx.backend.access.accessInfo().toResult(
                    text = { info -> if (info.enabled) "Remote access enabled on port ${info.port}" else "Remote access disabled" },
                    structured = { info -> info.toJson() },
                )
            },
        ),
        // -- ai ---------------------------------------------------------------------------
        McpTool(
            name = "ai/read",
            title = "Read AI settings",
            description = "Reports the AI assistant settings and whether an API key is stored; never exposes the key itself.",
            zone = AccessZone.Settings,
            level = AccessLevel.ReadOnly,
            inputSchema = schema(emptyList()),
            annotations = READ,
            call = { ctx ->
                ctx.backend.ai.read().toResult(
                    text = { settings -> if (settings.enabled) "AI enabled" else "AI disabled" },
                    structured = { it.toJson() },
                )
            },
        ),
        McpTool(
            name = "ai/modify",
            title = "Modify AI settings",
            description = "Updates AI assistant settings or connection. Passing an API key writes it to the keystore without ever returning it; passing connection: null removes the saved connection and key.",
            zone = AccessZone.Settings,
            level = AccessLevel.Operate,
            inputSchema = schema(
                emptyList(),
                "enabled" to prop("boolean", "Enable or disable the AI assistant."),
                "sendContext" to prop("boolean", "Include environment system and distribution in AI requests."),
                "approval" to prop("string", "\"read-only\", \"every\" or \"none\"."),
                "connection" to prop("object", "Connection fields to update (format, address, model, apiKey, contextLength), or null to remove."),
            ),
            annotations = ann(idempotent = true),
            call = { ctx ->
                val patch = parseAiSettingsPatch(ctx.args) ?: return@McpTool invalid("an AI setting has the wrong type")
                if (patch.isEmpty) return@McpTool invalid("nothing to change: pass at least one AI setting")
                ctx.backend.ai.modify(patch).toResult(
                    text = { "AI settings updated" },
                    structured = { it.toJson() },
                )
            },
        ),
        McpTool(
            name = "ai/check",
            title = "Check AI connection",
            description = "Tests the saved or supplied AI connection against the provider's models endpoint.",
            zone = AccessZone.Settings,
            level = AccessLevel.ReadOnly,
            inputSchema = schema(
                emptyList(),
                "connection" to prop("object", "Optional connection override (format, address, model, apiKey)."),
                "apiKey" to prop("string", "Optional API key override for testing an unsaved key."),
            ),
            annotations = READ,
            call = { ctx ->
                val conn = parseOptionalAiConnection(ctx.args)
                    ?: return@McpTool invalid("connection or apiKey has a mistyped field")
                ctx.backend.ai.check(conn.value).toResult(
                    text = { res ->
                        when (res) {
                            is dev.zerotermux.mcp.McpAiCheckResult.Ok -> "Reachable (${res.latencyMs} ms)"
                            is dev.zerotermux.mcp.McpAiCheckResult.Failed -> "Failed: ${res.failure}"
                        }
                    },
                    structured = { it.toJson() },
                )
            },
        ),
        McpTool(
            name = "ai/models",
            title = "List AI models",
            description = "Lists model ids from the saved or supplied AI connection.",
            zone = AccessZone.Settings,
            level = AccessLevel.ReadOnly,
            inputSchema = schema(
                emptyList(),
                "connection" to prop("object", "Optional connection override (format, address, apiKey)."),
                "apiKey" to prop("string", "Optional API key override."),
            ),
            annotations = READ,
            call = { ctx ->
                val conn = parseOptionalAiConnection(ctx.args)
                    ?: return@McpTool invalid("connection or apiKey has a mistyped field")
                ctx.backend.ai.models(conn.value).toResult(
                    text = { models -> "${models.size} models" },
                    structured = { models -> JSONObject().put("models", JSONArray(models)) },
                )
            },
        ),
        McpTool(
            name = "ai/chat-history",
            title = "Read session AI chat",
            description = "Returns the session's current AI conversation history and status.",
            zone = AccessZone.Sessions,
            level = AccessLevel.ReadOnly,
            inputSchema = schema(
                listOf("sessionId"),
                "sessionId" to sessionIdProp(),
            ),
            annotations = READ,
            target = { ctx -> ctx.sessionTarget(ctx.args) },
            call = { ctx ->
                val sessionId = ctx.args.str("sessionId")?.takeIf { it.isNotBlank() }
                    ?: return@McpTool invalid("sessionId is required")
                ctx.backend.ai.chatHistory(sessionId).toResult(
                    text = { chat -> "AI chat (${chat.status})" },
                    structured = { it.toJson() },
                )
            },
        ),
        McpTool(
            name = "ai/chat-send",
            title = "Send AI chat message",
            description = "Sends a prompt to the AI assistant inside a terminal session and waits for the turn to pause or settle.",
            zone = AccessZone.Sessions,
            level = AccessLevel.Operate,
            inputSchema = schema(
                listOf("sessionId", "text"),
                "sessionId" to sessionIdProp(),
                "text" to prop("string", "Prompt or task for the AI assistant."),
            ),
            annotations = ann(openWorld = true),
            target = { ctx -> ctx.sessionTarget(ctx.args) },
            call = { ctx ->
                val sessionId = ctx.args.str("sessionId")?.takeIf { it.isNotBlank() }
                    ?: return@McpTool invalid("sessionId is required")
                val text = ctx.args.str("text")?.takeIf { it.isNotBlank() }
                    ?: return@McpTool invalid("text is required")
                ctx.backend.ai.chatSend(sessionId, text).toResult(
                    text = { chat -> "AI chat (${chat.status})" },
                    structured = { it.toJson() },
                )
            },
        ),
        McpTool(
            name = "ai/chat-answer",
            title = "Answer AI command confirmation",
            description = "Approves or skips the pending command confirmation in a session's AI chat.",
            zone = AccessZone.Sessions,
            level = AccessLevel.Operate,
            inputSchema = schema(
                listOf("sessionId", "approved"),
                "sessionId" to sessionIdProp(),
                "approved" to prop("boolean", "True to run the pending command, false to skip it."),
            ),
            annotations = ann(openWorld = true),
            target = { ctx -> ctx.sessionTarget(ctx.args) },
            call = { ctx ->
                val sessionId = ctx.args.str("sessionId")?.takeIf { it.isNotBlank() }
                    ?: return@McpTool invalid("sessionId is required")
                val approved = ctx.args.bool("approved")
                    ?: return@McpTool invalid("approved is required")
                ctx.backend.ai.chatAnswer(sessionId, approved).toResult(
                    text = { chat -> "AI chat (${chat.status})" },
                    structured = { it.toJson() },
                )
            },
        ),
    )

    private const val DEFAULT_READ_MAX_BYTES = 1_048_576

    private class OptionalAiConnection(val value: dev.zerotermux.mcp.McpAiConnectionPatch?)

    private fun parseOptionalAiConnection(args: JSONObject): OptionalAiConnection? {
        val topApiKey = if (args.has("apiKey") && !args.isNull("apiKey")) {
            args.str("apiKey") ?: return null
        } else {
            null
        }
        val patch = if (args.has("connection") && !args.isNull("connection")) {
            val obj = args.obj("connection") ?: return null
            parseAiConnectionPatch(obj, topApiKey) ?: return null
        } else if (topApiKey != null) {
            dev.zerotermux.mcp.McpAiConnectionPatch(apiKey = topApiKey)
        } else {
            null
        }
        return OptionalAiConnection(patch)
    }

    private fun parseSyncConfigurePatch(args: JSONObject): dev.zerotermux.mcp.McpSyncConfigurePatch? {
        fun optStr(key: String): String? = if (!args.has(key) || args.isNull(key)) null else args.str(key)
        fun badStr(key: String): Boolean = args.has(key) && !args.isNull(key) && args.str(key) == null

        if (badStr("method") || badStr("address") || badStr("username") || badStr("directory") ||
            badStr("authMethod") || badStr("keyId") || badStr("webdavPassword") ||
            badStr("workersToken") || badStr("passphrase") || badStr("currentPassphrase")
        ) {
            return null
        }

        val port = if (args.has("port") && !args.isNull("port")) {
            val number = args.opt("port") as? Number ?: return null
            val asDouble = number.toDouble()
            if (asDouble != asDouble.toInt().toDouble()) return null
            asDouble.toInt()
        } else {
            null
        }
        val autoSync = if (args.has("autoSync") && !args.isNull("autoSync")) {
            args.bool("autoSync") ?: return null
        } else {
            null
        }

        val keyIdSet = args.has("keyId")
        val webdavPasswordSet = args.has("webdavPassword")
        val workersTokenSet = args.has("workersToken")
        val passphraseSet = args.has("passphrase")

        return dev.zerotermux.mcp.McpSyncConfigurePatch(
            method = optStr("method"),
            address = optStr("address"),
            username = optStr("username"),
            directory = optStr("directory"),
            port = port,
            authMethod = optStr("authMethod"),
            keyId = if (keyIdSet) optStr("keyId").orEmpty() else null,
            keyIdSet = keyIdSet,
            autoSync = autoSync,
            webdavPassword = if (webdavPasswordSet) optStr("webdavPassword").orEmpty() else null,
            webdavPasswordSet = webdavPasswordSet,
            workersToken = if (workersTokenSet) optStr("workersToken").orEmpty() else null,
            workersTokenSet = workersTokenSet,
            passphrase = if (passphraseSet) optStr("passphrase").orEmpty() else null,
            passphraseSet = passphraseSet,
            currentPassphrase = optStr("currentPassphrase"),
        )
    }
}
