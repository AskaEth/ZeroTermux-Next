package dev.zerotermux.mcp.data

import dev.zerotermux.mcp.McpAiChat
import dev.zerotermux.mcp.McpAiChatEntry
import dev.zerotermux.mcp.McpAiChatStep
import dev.zerotermux.mcp.McpAiCheckResult
import dev.zerotermux.mcp.McpAiConnection
import dev.zerotermux.mcp.McpAiConnectionPatch
import dev.zerotermux.mcp.McpAiSettings
import dev.zerotermux.mcp.McpAiSettingsPatch
import dev.zerotermux.mcp.McpAppSettings
import dev.zerotermux.mcp.McpCatalogEntry
import dev.zerotermux.mcp.McpCommandResult
import dev.zerotermux.mcp.McpDirectoryBind
import dev.zerotermux.mcp.McpEnvironment
import dev.zerotermux.mcp.McpEnvironmentDetails
import dev.zerotermux.mcp.McpEnvironmentEdit
import dev.zerotermux.mcp.McpEnvironmentExport
import dev.zerotermux.mcp.McpEnvironmentSpec
import dev.zerotermux.mcp.McpFileContent
import dev.zerotermux.mcp.McpFileEntry
import dev.zerotermux.mcp.McpFileWrite
import dev.zerotermux.mcp.McpKeyStroke
import dev.zerotermux.mcp.McpPlugin
import dev.zerotermux.mcp.McpPluginCatalogEntry
import dev.zerotermux.mcp.McpPluginCatalogState
import dev.zerotermux.mcp.McpPluginInstallResult
import dev.zerotermux.mcp.McpPluginRunOutcome
import dev.zerotermux.mcp.McpRuntime
import dev.zerotermux.mcp.McpRuntimeOption
import dev.zerotermux.mcp.McpRuntimeProfile
import dev.zerotermux.mcp.McpSession
import dev.zerotermux.mcp.McpSessionRef
import dev.zerotermux.mcp.McpSettingsPatch
import dev.zerotermux.mcp.McpSpecialKey
import dev.zerotermux.mcp.McpSshHost
import dev.zerotermux.mcp.McpSshSession
import dev.zerotermux.mcp.McpSyncConfiguration
import dev.zerotermux.mcp.McpSyncStatus
import dev.zerotermux.mcp.McpToolError
import dev.zerotermux.mcp.McpToolResult
import dev.zerotermux.mcp.toJson
import org.json.JSONArray
import org.json.JSONObject

// -- result -> JSON -----------------------------------------------------------
//
// Every codec puts only non-null values: JSONObject.put(key, null) removes the
// key, which is the shape callers should see for optional fields.

internal fun McpEnvironment.toJson(): JSONObject = JSONObject()
    .put("id", id)
    .put("name", name)
    .put("distribution", distribution)
    .put("runtime", runtime)
    .put("status", status)
    .put("storage", storage)
    .put("profileId", profileId)
    .put("rootfsItemId", rootfsItemId)
    .put("install", install)
    .put("failure", failure)
    .put("lastUsedAt", lastUsedAt)
    .put("sessionCount", sessionCount)

internal fun McpSessionRef.toJson(): JSONObject = JSONObject()
    .put("id", id)
    .put("number", number)
    .put("title", title)
    .put("runningProgram", runningProgram)

internal fun McpEnvironmentDetails.toJson(): JSONObject = JSONObject()
    .put("environment", environment.toJson())
    .put("declaredRuntimes", JSONArray(declaredRuntimes))
    .put("osId", osId)
    .put("osPrettyName", osPrettyName)
    .put("loginShell", loginShell)
    .put("availableShells", availableShells?.let { JSONArray(it) })
    .put("exportable", exportable)
    .put("sessions", JSONArray().also { array -> sessions.forEach { array.put(it.toJson()) } })
    .put("startedAt", startedAt)

internal fun McpRuntimeOption.toJson(): JSONObject = JSONObject()
    .put("runtime", runtime)
    .put("support", support)
    .put("managerName", managerName)
    .put("ref", ref)
    .put("name", name)
    .put("pluginName", pluginName)

internal fun McpCatalogEntry.toJson(): JSONObject = JSONObject()
    .put("id", id)
    .put("name", name)
    .put("summary", summary)
    .put("distribution", distribution)
    .put("release", release)
    .put("sizeBytes", sizeBytes)
    .put("installedSizeBytes", installedSizeBytes)
    .put("recommended", recommended)
    .put("origin", origin)

internal fun McpEnvironmentExport.toJson(): JSONObject = JSONObject()
    .put("fileName", fileName)
    .put("sizeBytes", sizeBytes)

internal fun McpSession.toJson(): JSONObject = JSONObject()
    .put("id", id)
    .put("kind", kind.wireName)
    .put("environmentId", environmentId)
    .put("sshHostId", sshHostId)
    .put("number", number)
    .put("directory", directory)
    .put("title", title)
    .put("lastCommand", lastCommand)
    .put("runningProgram", runningProgram)
    .put("exitCode", exitCode)
    .put("connection", connection)
    .put("openedAt", openedAt)
    .put("lastActiveAt", lastActiveAt)

internal fun McpCommandResult.toJson(): JSONObject = JSONObject()
    .put("exitCode", exitCode)
    .put("timedOut", timedOut)
    .put("output", JSONArray(output))

internal fun McpFileEntry.toJson(): JSONObject = JSONObject()
    .put("name", name)
    .put("path", path)
    .put("directory", directory)
    .put("sizeBytes", sizeBytes)
    .put("modifiedAt", modifiedAt)

internal fun McpFileContent.toJson(): JSONObject = when (this) {
    is McpFileContent.Text -> JSONObject()
        .put("encoding", "text")
        .put("content", text)
        .put("truncated", truncated)
        .put("sizeBytes", sizeBytes)
    is McpFileContent.Base64 -> JSONObject()
        .put("encoding", "base64")
        .put("content", data)
        .put("truncated", truncated)
        .put("sizeBytes", sizeBytes)
}

internal fun McpSshHost.toJson(): JSONObject = JSONObject()
    .put("id", id)
    .put("name", name)
    .put("address", address)
    .put("username", username)
    .put("port", port)
    .put("systemPrettyName", systemPrettyName)
    .put("lastConnectedAt", lastConnectedAt)

internal fun McpSshSession.toJson(): JSONObject = JSONObject()
    .put("sessionKey", sessionKey)
    .put("hostId", hostId)
    .put("number", number)
    .put("connection", connection)
    .put("openedAt", openedAt)

internal fun McpPlugin.toJson(): JSONObject = JSONObject()
    .put("id", id)
    .put("name", name)
    .put("version", version)
    .put("summary", summary)
    .put("enabled", enabled)
    .put("capabilities", JSONArray(capabilities))
    .put("environments", JSONArray(environments))
    .put("tampered", tampered)
    .put("outdatedSchema", outdatedSchema)
    .put("developer", developer)

internal fun McpPluginCatalogState.toJson(): JSONObject = when (this) {
    McpPluginCatalogState.Loading -> JSONObject().put("state", "loading")
    is McpPluginCatalogState.Ready -> JSONObject()
        .put("state", "ready")
        .put("entries", JSONArray().also { array -> entries.forEach { array.put(it.toJson()) } })
    McpPluginCatalogState.Unavailable -> JSONObject().put("state", "unavailable")
}

private fun McpPluginCatalogEntry.toJson(): JSONObject = JSONObject()
    .put("id", id)
    .put("name", name)
    .put("version", version)
    .put("summary", summary)
    .put("sizeBytes", sizeBytes)

internal fun McpPluginInstallResult.toJson(): JSONObject = JSONObject()
    .put("pluginId", pluginId)
    .put("name", name)
    .put("message", message)

internal fun McpPluginRunOutcome.toJson(): JSONObject = JSONObject()
    .put("status", status)
    .put("message", message)
    .put("sessionKey", sessionKey)
    .put("exitCode", exitCode)

internal fun McpSyncConfiguration.toJson(): JSONObject = JSONObject()
    .put("method", method)
    .put("address", address)
    .put("username", username)
    .put("directory", directory)
    .put("port", port)

internal fun McpSyncStatus.toJson(): JSONObject = JSONObject()
    .put("configured", configured)
    .put("running", running)
    .put("outcome", outcome)
    .put("at", at)
    .put("keysSkippedForPassphrase", keysSkippedForPassphrase)
    .put("configuration", configuration?.toJson())

internal fun McpDirectoryBind.toJson(): JSONObject = JSONObject()
    .put("host", host)
    .put("guest", guest)
    .put("readOnly", readOnly)

internal fun McpRuntimeProfile.toJson(): JSONObject = JSONObject()
    .put("id", id)
    .put("runtime", runtime)
    .put("name", name)
    .put("builtIn", builtIn)
    .put("sharedStorage", sharedStorage)
    .put("binds", JSONArray().also { array -> binds.forEach { array.put(it.toJson()) } })
    .put("dns", JSONArray(dns))
    .put("fakeRoot", fakeRoot)
    .put("isolate", isolate)
    .put("memoryLimitMb", memoryLimitMb)
    .put("cpuLimitPercent", cpuLimitPercent)
    .put("hostname", hostname)
    .put("readOnlyRoot", readOnlyRoot)

internal fun McpAppSettings.toJson(): JSONObject = JSONObject()
    .put("appearanceMode", appearanceMode)
    .put("appearanceColor", appearanceColor)
    .put("startPage", startPage)
    .put("homeShowLocal", homeShowLocal)
    .put("homeShowSsh", homeShowSsh)
    .put("homeSshFirst", homeSshFirst)
    .put("language", language)
    .put("bellVibrate", bellVibrate)
    .put("keyVibrate", keyVibrate)
    .put("gestureMode", gestureMode)
    .put("motionScale", motionScale.toDouble())

internal fun McpAiConnection.toJson(): JSONObject = JSONObject()
    .put("format", format)
    .put("address", address)
    .put("model", model)
    .put("apiKeySet", apiKeySet)
    .put("contextLength", contextLength ?: JSONObject.NULL)

internal fun McpAiSettings.toJson(): JSONObject = JSONObject()
    .put("enabled", enabled)
    .put("sendContext", sendContext)
    .put("approval", approval)
    .put("connection", connection?.toJson() ?: JSONObject.NULL)

internal fun McpAiCheckResult.toJson(): JSONObject = when (this) {
    is McpAiCheckResult.Ok -> JSONObject()
        .put("ok", true)
        .put("latencyMs", latencyMs)
    is McpAiCheckResult.Failed -> JSONObject()
        .put("ok", false)
        .put("failure", failure)
}

internal fun McpAiChatStep.toJson(): JSONObject = JSONObject()
    .put("command", command)
    .put("description", description ?: JSONObject.NULL)

internal fun McpAiChatEntry.toJson(): JSONObject = when (this) {
    is McpAiChatEntry.Human -> JSONObject()
        .put("kind", "human")
        .put("text", text)
    is McpAiChatEntry.Ai -> JSONObject()
        .put("kind", "ai")
        .put("text", text)
    is McpAiChatEntry.Command -> JSONObject()
        .put("kind", "command")
        .put("step", step.toJson())
        .put("ran", ran)
        .put("output", JSONArray(output))
    is McpAiChatEntry.Compacted -> JSONObject()
        .put("kind", "compacted")
        .put("summary", summary)
    is McpAiChatEntry.Model -> JSONObject()
        .put("kind", "model")
        .put("model", model)
    is McpAiChatEntry.Failed -> JSONObject()
        .put("kind", "failed")
        .put("failure", failure)
}

internal fun McpAiChat.toJson(): JSONObject = JSONObject()
    .put("entries", JSONArray().also { array -> entries.forEach { array.put(it.toJson()) } })
    .put("status", status)
    .put("awaiting", awaiting?.toJson() ?: JSONObject.NULL)

/** The `content`/`structuredContent`/`isError` triple of a `tools/call` result. */
internal fun McpToolResult.toCallResultJson(): JSONObject {
    val result = JSONObject().put("resultType", "complete")
    return when (this) {
        is McpToolResult.Ok -> result
            .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))
            .put("isError", false)
            .put("structuredContent", structured ?: JSONObject())
        is McpToolResult.Err -> result
            .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", errorText(error))))
            .put("isError", true)
            .put("structuredContent", JSONObject().put("error", error.toJson()))
    }
}

private fun errorText(error: McpToolError): String = when (error) {
    McpToolError.PermissionDenied -> "Permission denied"
    is McpToolError.NotFound -> "Not found: ${error.what}"
    McpToolError.UserDenied -> "The user declined the operation"
    is McpToolError.Failed -> error.detail ?: "Failed: ${error.reason.wireName}"
}

// -- arguments -> typed values -------------------------------------------------
//
// Helpers return null for "absent or wrong JSON type"; tools turn that into
// McpFailReason.InvalidArgument for required fields. Optional fields that are
// present with the wrong type fail the whole parse via [ParseFailed] — silently
// dropping a mistyped value would hide client bugs.

internal fun JSONObject.str(key: String): String? = opt(key) as? String

internal fun JSONObject.bool(key: String): Boolean? = opt(key) as? Boolean

internal fun JSONObject.lng(key: String): Long? = (opt(key) as? Number)?.toLong()

internal fun JSONObject.int(key: String): Int? = (opt(key) as? Number)?.toInt()

internal fun JSONObject.dbl(key: String): Double? = (opt(key) as? Number)?.toDouble()

internal fun JSONObject.strings(key: String): List<String>? {
    val array = opt(key) as? JSONArray ?: return null
    val out = ArrayList<String>(array.length())
    for (i in 0 until array.length()) {
        out += array.opt(i) as? String ?: return null
    }
    return out
}

internal fun JSONObject.longs(key: String): List<Long>? {
    val array = opt(key) as? JSONArray ?: return null
    val out = ArrayList<Long>(array.length())
    for (i in 0 until array.length()) {
        out += (array.opt(i) as? Number)?.toLong() ?: return null
    }
    return out
}

internal fun JSONObject.obj(key: String): JSONObject? = opt(key) as? JSONObject

private object ParseFailed : Exception()

/** Absent -> null; present with the right type -> value; present wrong type -> [ParseFailed]. */
private fun optString(args: JSONObject, key: String): String? =
    if (!args.has(key)) null else args.str(key) ?: throw ParseFailed

private fun optBool(args: JSONObject, key: String): Boolean? =
    if (!args.has(key)) null else args.bool(key) ?: throw ParseFailed

private fun optDouble(args: JSONObject, key: String): Double? =
    if (!args.has(key)) null else args.dbl(key) ?: throw ParseFailed

/** `sessions/send-keys` strokes; null when the array or any entry is malformed. */
internal fun parseKeyStrokes(value: Any?): List<McpKeyStroke>? {
    val array = value as? JSONArray ?: return null
    val out = ArrayList<McpKeyStroke>(array.length())
    for (i in 0 until array.length()) {
        val entry = array.opt(i) as? JSONObject ?: return null
        when (entry.str("type")) {
            "text" -> {
                val text = entry.str("text") ?: return null
                out += McpKeyStroke.Text(text)
            }
            "key" -> {
                val name = entry.str("key") ?: return null
                val key = McpSpecialKey.parse(name) ?: return null
                out += McpKeyStroke.Key(key)
            }
            else -> return null
        }
    }
    return out
}

/** `files/write` payload; exactly one of `text`/`base64` must be present. */
internal fun parseFileWrite(args: JSONObject): McpFileWrite? {
    val hasText = args.has("text")
    val hasBase64 = args.has("base64")
    if (hasText == hasBase64) return null
    return if (hasText) {
        args.str("text")?.let { McpFileWrite.Text(it) }
    } else {
        args.str("base64")?.let { McpFileWrite.Base64(it) }
    }
}

/** `environments/create` arguments -> spec; null when required fields are missing or mistyped. */
internal fun parseEnvironmentSpec(args: JSONObject): McpEnvironmentSpec? = try {
    val distribution = args.str("distribution")?.takeIf { it.isNotBlank() } ?: return null
    val runtimeName = optString(args, "runtime")
    val runtime = runtimeName?.let { McpRuntime.parse(it) ?: return null }
    McpEnvironmentSpec(
        distribution = distribution,
        name = optString(args, "name"),
        runtime = runtime,
        profileId = optString(args, "profileId"),
        rootfsItemId = optString(args, "rootfsItemId"),
        pluginRuntime = optString(args, "pluginRuntime"),
    )
} catch (e: ParseFailed) {
    null
}

/** `environments/edit` arguments; all fields optional, emptiness checked by the tool. */
internal fun parseEnvironmentEdit(args: JSONObject): McpEnvironmentEdit? = try {
    val runtimeName = optString(args, "runtime")
    val runtime = runtimeName?.let { McpRuntime.parse(it) ?: return null }
    McpEnvironmentEdit(
        name = optString(args, "name"),
        runtime = runtime,
        profileId = optString(args, "profileId"),
    )
} catch (e: ParseFailed) {
    null
}

/** `profiles/save` profile object; null when required fields are missing or mistyped. */
internal fun parseRuntimeProfile(value: JSONObject): McpRuntimeProfile? {
    val id = value.str("id") ?: return null
    val runtimeName = value.str("runtime") ?: return null
    val runtime = McpRuntime.parse(runtimeName)?.wireName ?: return null
    val bindsValue = value.opt("binds") as? JSONArray ?: return null
    val binds = ArrayList<McpDirectoryBind>(bindsValue.length())
    for (i in 0 until bindsValue.length()) {
        val entry = bindsValue.opt(i) as? JSONObject ?: return null
        val host = entry.str("host") ?: return null
        val guest = entry.str("guest") ?: return null
        val readOnly = entry.bool("readOnly") ?: return null
        binds += McpDirectoryBind(host = host, guest = guest, readOnly = readOnly)
    }
    val dns = value.strings("dns") ?: return null
    return McpRuntimeProfile(
        id = id,
        runtime = runtime,
        name = value.str("name"),
        builtIn = value.bool("builtIn") ?: return null,
        sharedStorage = value.bool("sharedStorage") ?: return null,
        binds = binds,
        dns = dns,
        fakeRoot = value.bool("fakeRoot") ?: return null,
        isolate = value.bool("isolate") ?: return null,
        memoryLimitMb = value.int("memoryLimitMb"),
        cpuLimitPercent = value.int("cpuLimitPercent"),
        hostname = value.str("hostname"),
        readOnlyRoot = value.bool("readOnlyRoot") ?: return null,
    )
}

/** `settings/modify` patch; a present-but-mistyped field fails the whole parse. */
internal fun parseSettingsPatch(args: JSONObject): McpSettingsPatch? = try {
    McpSettingsPatch(
        appearanceMode = optString(args, "appearanceMode"),
        appearanceColor = optString(args, "appearanceColor"),
        startPage = optString(args, "startPage"),
        homeShowLocal = optBool(args, "homeShowLocal"),
        homeShowSsh = optBool(args, "homeShowSsh"),
        homeSshFirst = optBool(args, "homeSshFirst"),
        language = optString(args, "language"),
        bellVibrate = optBool(args, "bellVibrate"),
        keyVibrate = optBool(args, "keyVibrate"),
        gestureMode = optBool(args, "gestureMode"),
        motionScale = optDouble(args, "motionScale")?.toFloat(),
    )
} catch (e: ParseFailed) {
    null
}

/** Parses an AI connection patch or override object; mistyped fields fail the parse. */
internal fun parseAiConnectionPatch(obj: JSONObject, topLevelApiKey: String? = null): McpAiConnectionPatch? = try {
    val contextLengthSet = obj.has("contextLength")
    val contextLength = if (!contextLengthSet || obj.isNull("contextLength")) {
        null
    } else {
        obj.int("contextLength") ?: throw ParseFailed
    }
    McpAiConnectionPatch(
        format = optString(obj, "format"),
        address = optString(obj, "address"),
        model = optString(obj, "model"),
        apiKey = optString(obj, "apiKey") ?: topLevelApiKey,
        contextLength = contextLength,
        contextLengthSet = contextLengthSet,
    )
} catch (e: ParseFailed) {
    null
}

/** `ai/modify` patch; a present-but-mistyped field fails the whole parse. */
internal fun parseAiSettingsPatch(args: JSONObject): McpAiSettingsPatch? = try {
    val hasConnection = args.has("connection")
    val clearConnection = hasConnection && args.isNull("connection")
    val connection = if (!hasConnection || clearConnection) {
        null
    } else {
        val connObj = args.obj("connection") ?: throw ParseFailed
        parseAiConnectionPatch(connObj) ?: throw ParseFailed
    }
    McpAiSettingsPatch(
        enabled = optBool(args, "enabled"),
        sendContext = optBool(args, "sendContext"),
        approval = optString(args, "approval"),
        connection = connection,
        clearConnection = clearConnection,
    )
} catch (e: ParseFailed) {
    null
}
