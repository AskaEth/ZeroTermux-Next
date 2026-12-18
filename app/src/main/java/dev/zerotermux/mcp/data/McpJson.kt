package dev.zerotermux.mcp.data

import dev.zerotermux.mcp.McpAccessInfo
import dev.zerotermux.mcp.McpAccessPermission
import dev.zerotermux.mcp.McpAccessTemplate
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
import dev.zerotermux.mcp.McpPairedBrowserInfo
import dev.zerotermux.mcp.McpPlugin
import dev.zerotermux.mcp.McpPluginCatalogEntry
import dev.zerotermux.mcp.McpPluginCatalogState
import dev.zerotermux.mcp.McpPluginColorScheme
import dev.zerotermux.mcp.McpPluginContributions
import dev.zerotermux.mcp.McpPluginInstallResult
import dev.zerotermux.mcp.McpPluginKeyLayout
import dev.zerotermux.mcp.McpPluginRunOutcome
import dev.zerotermux.mcp.McpRemoteCertificateInfo
import dev.zerotermux.mcp.McpPluginTerminalAction
import dev.zerotermux.mcp.McpPluginTerminalColors
import dev.zerotermux.mcp.McpPluginUiOpenResult
import dev.zerotermux.mcp.McpPluginUiSubmitResult
import dev.zerotermux.mcp.McpPluginUiSummary
import dev.zerotermux.mcp.McpRuntime
import dev.zerotermux.mcp.McpRuntimeOption
import dev.zerotermux.mcp.McpRuntimeProfile
import dev.zerotermux.mcp.McpServiceInfo
import dev.zerotermux.mcp.McpServicePermission
import dev.zerotermux.mcp.McpSession
import dev.zerotermux.mcp.McpSessionRef
import dev.zerotermux.mcp.McpSettingsPatch
import dev.zerotermux.mcp.McpSpecialKey
import dev.zerotermux.mcp.McpSshHost
import dev.zerotermux.mcp.McpSshKey
import dev.zerotermux.mcp.McpSshSession
import dev.zerotermux.mcp.McpSyncConfiguration
import dev.zerotermux.mcp.McpSyncSettings
import dev.zerotermux.mcp.McpSyncStatus
import dev.zerotermux.mcp.McpToolError
import dev.zerotermux.mcp.McpToolResult
import dev.zerotermux.mcp.toJson
import org.json.JSONArray
import org.json.JSONObject
import dev.zerotermux.mcp.McpAiChat
import dev.zerotermux.mcp.McpAiChatEntry
import dev.zerotermux.mcp.McpAiChatStep
import dev.zerotermux.mcp.McpAiCheckResult
import dev.zerotermux.mcp.McpAiConnection
import dev.zerotermux.mcp.McpAiConnectionPatch
import dev.zerotermux.mcp.McpAiSettings
import dev.zerotermux.mcp.McpAiSettingsPatch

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
    .put("authMethod", authMethod)
    .put("keyId", keyId)
    .put("systemPrettyName", systemPrettyName)
    .put("lastConnectedAt", lastConnectedAt)

internal fun McpSshKey.toJson(): JSONObject = JSONObject()
    .put("id", id)
    .put("name", name)
    .put("type", type)
    .put("origin", origin)
    .put("hasPassphrase", hasPassphrase)
    .put("publicKey", publicKey)
    .put("fingerprint", fingerprint)
    .put("usedBy", JSONArray(usedBy))
    .put("createdAt", createdAt)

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

internal fun McpPluginContributions.toJson(): JSONObject = JSONObject()
    .put("pages", JSONArray().also { a -> pages.forEach { a.put(it.toJson()) } })
    .put("panels", JSONArray().also { a -> panels.forEach { a.put(it.toJson()) } })
    .put("keyLayouts", JSONArray().also { a -> keyLayouts.forEach { a.put(it.toJson()) } })
    .put("colorSchemes", JSONArray().also { a -> colorSchemes.forEach { a.put(it.toJson()) } })
    .put("terminalActions", JSONArray().also { a -> terminalActions.forEach { a.put(it.toJson()) } })

private fun McpPluginUiSummary.toJson(): JSONObject = JSONObject()
    .put("pluginId", pluginId)
    .put("id", id)
    .put("title", title)
    .put("info", info)

private fun McpPluginKeyLayout.toJson(): JSONObject = JSONObject()
    .put("pluginId", pluginId)
    .put("key", key)
    .put("name", name)
    .put("rows", JSONArray().also { outer ->
        rows.forEach { row -> outer.put(JSONArray(row)) }
    })

private fun McpPluginTerminalColors.toJson(): JSONObject = JSONObject()
    .put("foreground", foreground)
    .put("background", background)
    .put("cursor", cursor)
    .put("ansi", JSONArray(ansi))

private fun McpPluginColorScheme.toJson(): JSONObject = JSONObject()
    .put("pluginId", pluginId)
    .put("key", key)
    .put("name", name)
    .put("colors", colors.toJson())

private fun McpPluginTerminalAction.toJson(): JSONObject = JSONObject()
    .put("pluginId", pluginId)
    .put("pluginName", pluginName)
    .put("id", id)
    .put("title", title)

internal fun McpPluginUiOpenResult.toJson(): JSONObject = JSONObject()
    .put("title", title)
    .put("info", info)
    .put("components", components)
    .put("values", values)
    .put("items", items)
    .put("options", options)
    .put("status", status)
    .put("progress", progress)
    .put("message", message)

internal fun McpPluginUiSubmitResult.toJson(): JSONObject = JSONObject()
    .put("ok", ok)
    .put("message", message)
    .put("updates", updates)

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

internal fun McpSyncSettings.toJson(): JSONObject = JSONObject()
    .put("configured", configured)
    .put("method", method ?: JSONObject.NULL)
    .put("address", address ?: JSONObject.NULL)
    .put("username", username ?: JSONObject.NULL)
    .put("directory", directory ?: JSONObject.NULL)
    .put("port", port ?: JSONObject.NULL)
    .put("authMethod", authMethod ?: JSONObject.NULL)
    .put("keyId", keyId ?: JSONObject.NULL)
    .put("autoSync", autoSync)
    .put("keySyncEnabled", keySyncEnabled)
    .put("webdavPasswordSet", webdavPasswordSet)
    .put("webdavPasswordUnreadable", webdavPasswordUnreadable)
    .put("workersTokenSet", workersTokenSet)
    .put("workersTokenUnreadable", workersTokenUnreadable)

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
    .put("sharedStorageReadable", sharedStorageReadable)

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
    val id = if (!value.has("id") || value.isNull("id")) {
        ""
    } else {
        value.str("id") ?: return null
    }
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
    val builtIn = if (!value.has("builtIn") || value.isNull("builtIn")) {
        false
    } else {
        value.bool("builtIn") ?: return null
    }
    return McpRuntimeProfile(
        id = id,
        runtime = runtime,
        name = value.str("name"),
        builtIn = builtIn,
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

internal fun McpAccessPermission.toJson(): JSONObject = JSONObject()
    .put("fullAccess", fullAccess)
    .put("zones", JSONObject().also { obj -> zones.forEach { (k, v) -> obj.put(k, v) } })
    .put("environments", environments?.let { JSONArray(it) } ?: "all")
    .put("sshHosts", sshHosts?.let { JSONArray(it) } ?: "all")
    .put("approval", approval)

internal fun McpAccessTemplate.toJson(): JSONObject = JSONObject()
    .put("id", id)
    .put("builtin", builtin)
    .put("name", name ?: JSONObject.NULL)
    .put("permission", permission.toJson())

internal fun McpServicePermission.toJson(): JSONObject = when (this) {
    is McpServicePermission.TemplateRef -> JSONObject()
        .put("templateId", templateId)
        .apply { if (basedOnName != null) put("basedOnName", basedOnName) }
    is McpServicePermission.Custom -> permission.toJson()
        .apply {
            if (basedOnTemplateId != null) put("basedOnTemplateId", basedOnTemplateId)
            if (basedOnName != null) put("basedOnName", basedOnName)
        }
}

internal fun McpServiceInfo.toJson(): JSONObject = JSONObject()
    .put("id", id)
    .put("name", name)
    .put("pathSegment", pathSegment)
    .put("disabled", disabled)
    .put("tokenStatus", tokenStatus)
    .put("permission", permission.toJson())

internal fun McpRemoteCertificateInfo.toJson(): JSONObject = JSONObject()
    .put("fingerprint", fingerprint)
    .put("subject", subject)
    .put("issuer", issuer)
    .put("notBefore", notBefore)
    .put("notAfter", notAfter)

internal fun McpPairedBrowserInfo.toJson(): JSONObject = JSONObject()
    .put("id", id)
    .put("name", name)
    .put("pairedAt", pairedAt)
    .put("lastAccessAt", lastAccessAt ?: JSONObject.NULL)

internal fun McpAccessInfo.toJson(): JSONObject = JSONObject()
    .put("enabled", enabled)
    .put("port", port)
    .put("certificateSource", certificateSource)
    .put("certificate", certificate?.toJson() ?: JSONObject.NULL)
    .put("pairedBrowsers", JSONArray().also { arr -> pairedBrowsers.forEach { arr.put(it.toJson()) } })

/** `access/templates/save` and `access/services/permission` permission object. */
internal fun parseAccessPermission(value: JSONObject): McpAccessPermission? {
    val fullAccess = if (!value.has("fullAccess") || value.isNull("fullAccess")) {
        false
    } else {
        value.bool("fullAccess") ?: return null
    }
    val zones = LinkedHashMap<String, String>()
    if (value.has("zones") && !value.isNull("zones")) {
        val zonesObj = value.obj("zones") ?: return null
        val keys = zonesObj.keys()
        while (keys.hasNext()) {
            val zone = keys.next()
            val level = zonesObj.str(zone) ?: return null
            zones[zone] = level
        }
    }
    val environments: List<Long>? = if (!value.has("environments") || value.isNull("environments")) {
        null
    } else {
        when (val raw = value.opt("environments")) {
            "all" -> null
            is JSONArray -> value.longs("environments") ?: return null
            else -> return null
        }
    }
    val sshHosts: List<String>? = if (!value.has("sshHosts") || value.isNull("sshHosts")) {
        null
    } else {
        when (val raw = value.opt("sshHosts")) {
            "all" -> null
            is JSONArray -> value.strings("sshHosts") ?: return null
            else -> return null
        }
    }
    val approval = if (!value.has("approval") || value.isNull("approval")) {
        "read-only"
    } else {
        value.str("approval") ?: return null
    }
    return McpAccessPermission(
        fullAccess = fullAccess,
        zones = zones,
        environments = environments,
        sshHosts = sshHosts,
        approval = approval,
    )
}

/** `access/templates/save` template object. */
internal fun parseAccessTemplate(value: JSONObject): McpAccessTemplate? {
    val id = if (!value.has("id") || value.isNull("id")) "" else value.str("id") ?: return null
    val builtin = if (!value.has("builtin") || value.isNull("builtin")) false else value.bool("builtin") ?: return null
    val name = if (!value.has("name") || value.isNull("name")) null else value.str("name") ?: return null
    val permObj = value.obj("permission") ?: return null
    val permission = parseAccessPermission(permObj) ?: return null
    return McpAccessTemplate(
        id = id,
        builtin = builtin,
        name = name,
        permission = permission,
    )
}

/** `access/services/permission` permission payload: either a template ref or a custom set. */
internal fun parseServicePermission(value: JSONObject): McpServicePermission? {
    val templateId = if (!value.has("templateId") || value.isNull("templateId")) {
        null
    } else {
        value.str("templateId") ?: return null
    }
    val basedOnName = if (!value.has("basedOnName") || value.isNull("basedOnName")) {
        null
    } else {
        value.str("basedOnName") ?: return null
    }
    if (!templateId.isNullOrBlank()) {
        return McpServicePermission.TemplateRef(templateId = templateId, basedOnName = basedOnName)
    }
    val basedOnTemplateId = if (!value.has("basedOnTemplateId") || value.isNull("basedOnTemplateId")) {
        null
    } else {
        value.str("basedOnTemplateId") ?: return null
    }
    val permission = parseAccessPermission(value) ?: return null
    return McpServicePermission.Custom(
        permission = permission,
        basedOnTemplateId = basedOnTemplateId,
        basedOnName = basedOnName,
    )
}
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
