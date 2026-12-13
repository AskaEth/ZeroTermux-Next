package dev.zerotermux.plugins.data

import android.content.Context
import android.util.Log
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.OsReleaseInfo
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.data.environmentFilesPresent
import dev.zerotermux.environment.data.environmentLaunchSpec
import dev.zerotermux.environment.data.environmentRootfsDir
import dev.zerotermux.environment.data.pluginScriptSessionAllowed
import dev.zerotermux.environment.data.termuxPrefixDir
import dev.zerotermux.environment.data.uiLocaleTag
import org.json.JSONObject
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.PanelContribution
import dev.zerotermux.plugins.PanelSchema
import dev.zerotermux.plugins.PluginCallResult
import dev.zerotermux.plugins.PluginEnvironmentInfo
import dev.zerotermux.plugins.PluginKind
import dev.zerotermux.plugins.PluginPanelData
import dev.zerotermux.plugins.PluginPanelResult
import dev.zerotermux.plugins.PluginSessionContext
import dev.zerotermux.plugins.PluginTerminalContext
import dev.zerotermux.plugins.PluginUiUpdate
import dev.zerotermux.plugins.ServiceContribution
import dev.zerotermux.plugins.PluginRequest
import dev.zerotermux.plugins.PluginResponse
import dev.zerotermux.plugins.PluginScriptEvent
import dev.zerotermux.plugins.PluginScriptResult
import dev.zerotermux.plugins.SCRIPT_HOST_RUNTIMES
import dev.zerotermux.plugins.ScriptFailure
import dev.zerotermux.plugins.ScriptFailureKind
import dev.zerotermux.plugins.canModifyEnvironment
import dev.zerotermux.plugins.panelItems
import dev.zerotermux.plugins.panelSchemaWithOptions
import dev.zerotermux.plugins.scriptRunsAsRoot
import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.runtime.data.findSuPath
import dev.zerotermux.runtime.data.runtimePaths
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import dev.zerotermux.plugins.failureId

/**
 * Runs plugin scripts inside environments (doc/plugins.md, Script protocol). A call builds
 * the same launch a terminal session would get, swaps the program for `sh <script>` through
 * [PluginScriptLaunch], writes the protocol request to the script's standard input and reads
 * the answer through [PluginScriptRunner].
 */
internal class PluginRuntime(context: Context) : PluginServiceBackend {
    private val appContext = context.applicationContext
    private val paths = runtimePaths(appContext)
    private val pluginsRoot = File(appContext.filesDir, PluginDirs.ROOT)
    private val dataRoot = File(appContext.filesDir, PluginDirs.DATA)
    private val pluginDataCache = PluginDataCache()

    /** Whether [environment] can host plugin scripts: real files on a runtime with a script launch. */
    override fun supportsScripts(environment: LinuxEnvironment): Boolean =
        environment.runtime in SCRIPT_HOST_RUNTIMES &&
            environmentFilesPresent(appContext.filesDir, environment)

    /**
     * One script call. [kind] picks the default timeout unless [timeoutMs] overrides it —
     * the `runtime.*` and `task.run` kinds have no default because their callers decide.
     * [values] is the request payload (form values, the selected panel item). [terminal]
     * and [session] are the request context the caller supplies — null when the call has
     * none. Event lines the script prints reach [onEvent] and `{"ui": ...}` page updates
     * reach [onUi] while it runs. The plugin must be enabled and apply to [environment] —
     * the callers filter contributions, this does not check again. An `environment` change
     * in the response is refused unless the plugin declared `modify-environment`.
     */
    suspend fun call(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        kind: PluginKind,
        script: String,
        values: Map<String, Any?> = emptyMap(),
        timeoutMs: Long? = null,
        onEvent: (PluginScriptEvent) -> Unit = {},
        terminal: PluginTerminalContext? = null,
        session: PluginSessionContext? = null,
        onUi: (PluginUiUpdate) -> Unit = {},
    ): PluginCallResult {
        val request = pluginRequest(environment, profile, kind, values, terminal, session)
        // Building the spec touches the filesystem (rootfs checks, resolv.conf, the data
        // directory), so it runs on the IO dispatcher like the process spawn itself. The
        // request's ZT_* variables ride the same spec as environment pairs.
        val spec = try {
            withContext(Dispatchers.IO) {
                scriptSpec(
                    plugin, environment, profile, script,
                    PluginScriptProtocol.environmentVariables(request),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            // Launch errors are internal; the interface words the failure itself.
            return PluginCallResult.Failed(kind = null, message = null)
        } catch (e: RuntimeException) {
            return PluginCallResult.Failed(kind = null, message = null)
        } ?: return PluginCallResult.Unsupported
        return try {
            val timeout = timeoutMs
                ?: PluginScriptProtocol.defaultTimeoutMs(kind)
                ?: error("plugin call $kind has no timeout")
            when (
                val result = PluginScriptRunner.run(
                    spec, PluginScriptProtocol.encodeRequest(request), timeout,
                    onEvent = onEvent, onUi = onUi,
                )
            ) {
                is PluginScriptResult.Responded -> {
                    val response = result.response
                    // The refusal is computed only when the response asks for a change;
                    // a null here means either no request or an accepted one.
                    val refusal = response.environment
                        ?.let { environmentChangeRefusal(plugin, environment) }
                    if (refusal != null) {
                        Log.w(
                            TAG,
                            "plugin=${plugin.id} kind=${kind.wireName} environment change refused: $refusal",
                        )
                        PluginCallResult.Failed(ScriptFailureKind.InvalidJson, null)
                    } else {
                        PluginCallResult.Responded(response)
                    }
                }
                is PluginScriptResult.Failed -> {
                    logScriptFailure(plugin, kind, result.failure)
                    // The interface words failures itself per ScriptFailureKind; the
                    // message carries only the script's declared error, never raw
                    // engine stderr — that stays in the log.
                    PluginCallResult.Failed(
                        result.failure.kind,
                        result.failure.response?.error?.takeIf { it.isNotBlank() },
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            PluginCallResult.Failed(kind = null, message = null)
        } catch (e: RuntimeException) {
            PluginCallResult.Failed(kind = null, message = null)
        }
    }

    /** Loads a panel: parses its schema file, then runs panel.load for the values and items. */
    suspend fun loadPanel(
        plugin: InstalledPlugin,
        panel: PanelContribution,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        onEvent: (PluginScriptEvent) -> Unit = {},
    ): PluginPanelResult {
        val schema = readSchema(plugin, panel) ?: return PluginPanelResult.Failed(null, "panel_schema")
        return when (
            val result = call(
                plugin, environment, profile, PluginKind.PanelLoad, panel.script,
                onEvent = onEvent,
            )
        ) {
            PluginCallResult.Unsupported -> PluginPanelResult.Unsupported
            is PluginCallResult.Failed -> PluginPanelResult.Failed(result.message, result.kind.failureId, result.kind)
            is PluginCallResult.Responded -> {
                val response = result.response
                if (!response.ok) {
                    PluginPanelResult.Failed(response.error, failure = null)
                } else {
                    // The response's `options` replace choice fields' static options; a
                    // choice field left with none fails the load.
                    val merged = panelSchemaWithOptions(schema, response.options)
                        ?: return PluginPanelResult.Failed(null, "panel_options")
                    PluginPanelResult.Ready(
                        PluginPanelData(
                            schema = merged,
                            values = response.values ?: emptyMap(),
                            items = panelItems(response.items),
                        ),
                    )
                }
            }
        }
    }

    /**
     * `data.load` for a dynamic `colorSchemes`/`extraKeys` contribution: the script
     * generates the data file's content for [environment], with [contributionId] and
     * [values] telling it which entry to produce. The answer is cached per environment
     * and replayed until the plugin version or the environment's script-visible
     * identity changes — see [PluginDataCache].
     */
    suspend fun loadPluginData(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        contributionId: String,
        script: String,
        values: Map<String, Any?> = emptyMap(),
        terminal: PluginTerminalContext? = null,
        session: PluginSessionContext? = null,
    ): PluginCallResult {
        val key = pluginDataCacheKey(plugin, contributionId, environment, profile, values)
        pluginDataCache.get(key)?.let { cached ->
            // A cached answer still faces the environment-change gate: replaying it must
            // not smuggle a refused modification past the check a fresh response gets.
            val refusal = cached.environment
                ?.let { environmentChangeRefusal(plugin, environment) }
            return if (refusal != null) {
                PluginCallResult.Failed(ScriptFailureKind.InvalidJson, null)
            } else {
                PluginCallResult.Responded(cached)
            }
        }
        val result = call(
            plugin, environment, profile, PluginKind.DataLoad, script, values,
            terminal = terminal, session = session,
        )
        if (result is PluginCallResult.Responded &&
            result.response.ok && result.response.data != null
        ) {
            pluginDataCache.put(key, result.response)
        }
        return result
    }

    /**
     * The [PluginDataCache] key for one `data.load` call: the plugin and contribution,
     * the environment id, the plugin version, and a fingerprint of everything the
     * script can see of the environment — os-release identity, runtime, profile and
     * root — plus the request values. A plugin update or an environment change
     * produces a different key, which is the invalidation.
     */
    private fun pluginDataCacheKey(
        plugin: InstalledPlugin,
        contributionId: String,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        values: Map<String, Any?>,
    ): String {
        val fingerprint = listOf(
            environment.osRelease?.id,
            environment.osRelease?.versionId,
            environment.osRelease?.idLike?.joinToString(" "),
            environment.runtime.name,
            environment.profileId,
            scriptRunsAsRoot(environment.runtime, profile).toString(),
        ).joinToString("|") { it ?: "" }
        return "${plugin.id}|${plugin.manifest.version}|$contributionId|" +
            "${environment.id}|$fingerprint|${valuesJson(values)}"
    }

    /** The request values as canonical JSON for cache keys; order variance only misses. */
    private fun valuesJson(values: Map<String, Any?>): String {
        val json = JSONObject()
        for ((key, value) in values) json.put(key, JSONObject.wrap(value))
        return json.toString()
    }

    /** Writes the failure's diagnostics — kind, exit status, stderr tail — to logcat. */
    private fun logScriptFailure(plugin: InstalledPlugin, kind: PluginKind, failure: ScriptFailure) {
        val head = "plugin=${plugin.id} kind=${kind.wireName} failure=${failure.kind}" +
            (failure.exitCode?.let { " exit=$it" } ?: "") +
            (failure.detail?.let { " detail=$it" } ?: "")
        val stderr = failure.stderrTail.takeLast(LOGGED_STDERR_CHARS)
        Log.w(TAG, if (stderr.isBlank()) head else "$head\nstderr (tail):\n$stderr")
    }

    private suspend fun readSchema(plugin: InstalledPlugin, panel: PanelContribution): PanelSchema? =
        withContext(Dispatchers.IO) {
            val versionDir = File(pluginsRoot, plugin.id).resolve(plugin.manifest.version)
            val file = File(versionDir, panel.schema)
            if (!file.toPath().normalize().startsWith(versionDir.toPath())) return@withContext null
            runCatching { file.takeIf { it.isFile }?.readText() }.getOrNull()
                ?.let(PluginDataFiles::parsePanelSchema)
        }

    /**
     * The session launch for [environment] with the plugin's files bound in and `sh <script>`
     * as the program. Null when the environment cannot host scripts. [extraEnv] are extra
     * guest `KEY=VALUE` pairs (the protocol-2 `ZT_*` variables); [requestFile] names a file
     * inside the data directory exposed to the guest as `ZT_REQUEST` for session runs.
     */
    suspend fun scriptSpec(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        script: String,
        extraEnv: Map<String, String> = emptyMap(),
        requestFile: String? = null,
    ): LaunchSpec? {
        if (!supportsScripts(environment)) return null
        val files = PluginScriptLaunch.PluginFiles(
            id = plugin.id,
            dir = File(pluginsRoot, plugin.id).resolve(plugin.manifest.version).path,
            // The data directory is created on first use so the read-write bind always has a target.
            dataDir = File(dataRoot, plugin.id).apply { mkdirs() }.path,
        )
        if (!File(files.dir).isDirectory) return null
        // su is re-resolved per call, not taken from the cached paths: KernelSU's su
        // appears only for authorized uids and that answer can change while the app runs.
        val suPaths = paths.copy(suPath = findSuPath())
        // This is the single entry every plugin session launch passes through,
        // so the session check lives here for every runtime: an export packing
        // the environment refuses scripts outright, and chroot's launch — a su
        // stdin script the proot/chroot-ng rewriters cannot patch — is built
        // directly after the lifecycle and ownership-restore rules pass, since
        // ruri mounts are torn down only by the environment's own lifecycle.
        val envDir = environmentRootfsDir(appContext.filesDir, environment).parentFile
            ?: return null
        if (!pluginScriptSessionAllowed(
                envDir, environment, viaSessionRecord = requestFile != null,
            )
        ) {
            return null
        }
        if (environment.runtime == RuntimeKind.Chroot) {
            return PluginScriptLaunch.rootfsChroot(
                suPaths, appContext.filesDir, environment, profile, files, script,
                extraEnv, requestFile,
            )
        }
        val base = withContext(Dispatchers.IO) {
            environmentLaunchSpec(appContext.filesDir, suPaths, environment, profile)
        } ?: return null
        return when (environment.runtime) {
            RuntimeKind.Termux, RuntimeKind.PRoot, RuntimeKind.Plugin ->
                withContext(Dispatchers.IO) {
                    prootPluginLaunchSpec(
                        appContext.filesDir, base, environment, files, script, extraEnv, requestFile,
                    )
                }
            RuntimeKind.ChrootNg ->
                PluginScriptLaunch.rootfsChrootNg(base, files, script, extraEnv, requestFile)
            else -> null
        }
    }

    /**
     * The protocol request for one call: the UI locale, the environment's os-release
     * identity and whether its scripts run as uid 0. An environment whose os-release is
     * not on record yet reports [OsReleaseInfo.EMPTY] — plugins match it like any other.
     */
    internal fun pluginRequest(
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        kind: PluginKind,
        values: Map<String, Any?>,
        terminal: PluginTerminalContext? = null,
        session: PluginSessionContext? = null,
    ): PluginRequest = PluginRequest(
        kind = kind,
        locale = uiLocaleTag(appContext),
        environment = PluginEnvironmentInfo(
            id = environment.id,
            os = environment.osRelease ?: OsReleaseInfo.EMPTY,
            runtime = environment.runtime,
            root = scriptRunsAsRoot(environment.runtime, profile),
        ),
        values = values,
        terminal = terminal,
        session = session,
    )

    /**
     * The `runtime.start` call: the script answers, then keeps running as the runtime's
     * supervisor. [PluginRuntimeCall.Ready] carries the live process the caller must close
     * when the runtime stops; a script that exits right after answering still counts as
     * ready — its exit watcher flips the environment back to stopped. Event lines reach
     * [onEvent] for the process's whole life.
     */
    suspend fun callPersistent(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        kind: PluginKind,
        script: String,
        responseTimeoutMs: Long,
        profile: RuntimeProfile? = null,
        values: Map<String, Any?> = emptyMap(),
        terminal: PluginTerminalContext? = null,
        session: PluginSessionContext? = null,
        onEvent: (PluginScriptEvent) -> Unit = {},
        onUi: (PluginUiUpdate) -> Unit = {},
    ): PluginRuntimeCall {
        val request = pluginRequest(environment, profile, kind, values, terminal, session)
        val spec = try {
            withContext(Dispatchers.IO) {
                scriptSpec(
                    plugin, environment, profile, script,
                    PluginScriptProtocol.environmentVariables(request),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            return PluginRuntimeCall.Failed(kind = null, message = null)
        } catch (e: RuntimeException) {
            return PluginRuntimeCall.Failed(kind = null, message = null)
        } ?: return PluginRuntimeCall.Unsupported
        return try {
            when (
                val result = PluginScriptRunner.runPersistent(
                    spec, PluginScriptProtocol.encodeRequest(request), responseTimeoutMs,
                    onEvent = onEvent, onUi = onUi,
                )
            ) {
                is PluginScriptRunner.PersistentScriptResult.Ready -> {
                    val refusal = result.response.environment
                        ?.let { environmentChangeRefusal(plugin, environment) }
                    if (refusal != null) {
                        Log.w(
                            TAG,
                            "plugin=${plugin.id} kind=${kind.wireName} environment change refused: $refusal",
                        )
                        result.call.close()?.let {
                            Log.w(TAG, "plugin=${plugin.id} refused-call cleanup: $it")
                        }
                        PluginRuntimeCall.Failed(ScriptFailureKind.InvalidJson, null)
                    } else {
                        PluginOpens.emit(result.response.open)
                        PluginRuntimeCall.Ready(result.response, result.call)
                    }
                }
                is PluginScriptRunner.PersistentScriptResult.Failed -> {
                    logScriptFailure(plugin, kind, result.failure)
                    PluginRuntimeCall.Failed(
                        result.failure.kind,
                        result.failure.response?.error?.takeIf { it.isNotBlank() }
                            ?: result.failure.response?.message?.takeIf { it.isNotBlank() },
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            PluginRuntimeCall.Failed(kind = null, message = null)
        } catch (e: RuntimeException) {
            PluginRuntimeCall.Failed(kind = null, message = null)
        }
    }

    /**
     * The JSON-Lines variant of [callPersistent] for `service.start`: the script answers
     * once, then keeps running as the service's supervisor and reports `status`/`open`/
     * `progress` event lines until it exits.
     */
    override suspend fun startService(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        service: ServiceContribution,
        onEvent: (PluginScriptEvent) -> Unit,
    ): PluginRuntimeCall = callPersistent(
        plugin, environment, PluginKind.ServiceStart, service.script,
        responseTimeoutMs = SERVICE_START_RESPONSE_TIMEOUT_MS,
        profile = profile,
        onEvent = onEvent,
    )

    /**
     * `service.stop` for [PluginServiceManager]: a bounded one-shot call; the caller kills
     * the process tree right after regardless of the answer.
     */
    override suspend fun stopService(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        service: ServiceContribution,
    ) {
        call(
            plugin, environment, profile, PluginKind.ServiceStop, service.script,
            timeoutMs = SERVICE_STOP_TIMEOUT_MS,
        )
    }

    private companion object {
        const val TAG = "PluginRuntime"
        const val LOGGED_STDERR_CHARS = 3_000
    }
}

/**
 * The outcome of [PluginRuntime.callPersistent]. */
internal sealed interface PluginRuntimeCall {
    /** The script answered and stays alive; close [call] to end the runtime. */
    data class Ready(
        val response: PluginResponse,
        val call: PluginScriptRunner.PersistentScriptCall,
    ) : PluginRuntimeCall

    data class Failed(val kind: ScriptFailureKind?, val message: String?) : PluginRuntimeCall

    /** The environment cannot host the script right now (files gone, runtime unsupported). */
    data object Unsupported : PluginRuntimeCall
}

/**
 * Why [plugin] may not ask to change [environment], or null when it may: the plugin
 * must be enabled, apply to the environment, and declare `modify-environment`. The
 * capability check compares the enum name because the manifest parser owns the enum
 * value (parallel task); until it lands no plugin can hold it, so every environment
 * change is refused — the safe default. [hasCapability] is a parameter so tests can
 * exercise the enabled/applies-to half before the enum entry exists.
 */
internal fun environmentChangeRefusal(
    plugin: InstalledPlugin,
    environment: LinuxEnvironment,
    hasCapability: Boolean = plugin.canModifyEnvironment(),
): String? = when {
    !plugin.enabled -> "plugin is disabled"
    !plugin.appliesTo(environment) -> "plugin does not apply to environment ${environment.id}"
    !hasCapability -> "plugin lacks the modify-environment capability"
    else -> null
}

/**
 * The `data.load` answer cache: one entry per composite key built by
 * [PluginRuntime.pluginDataCacheKey], so a plugin update or an environment change
 * simply misses instead of needing explicit invalidation. Bounded — past
 * [MAX_ENTRIES] the map resets; generated files are small and reload cheaply.
 */
internal class PluginDataCache {
    private val entries = LinkedHashMap<String, PluginResponse>()

    @Synchronized
    fun get(key: String): PluginResponse? = entries[key]

    @Synchronized
    fun put(key: String, response: PluginResponse) {
        if (entries.size >= MAX_ENTRIES) entries.clear()
        entries[key] = response
    }

    @Synchronized
    fun clear() = entries.clear()

    private companion object {
        const val MAX_ENTRIES = 64
    }
}

/**
 * Ensures the PRoot plugin mountpoints exist on the host root with 0700 permissions before
 * building the PRoot [LaunchSpec], repairing any 000 placeholder directories left behind by
 * earlier sessions.
 */
internal fun prootPluginLaunchSpec(
    filesDir: File,
    base: LaunchSpec,
    environment: LinuxEnvironment,
    files: PluginScriptLaunch.PluginFiles,
    script: String,
    extraEnv: Map<String, String> = emptyMap(),
    requestFile: String? = null,
): LaunchSpec {
    val hostRoot = when (environment.runtime) {
        RuntimeKind.Termux -> termuxPrefixDir(filesDir, environment.id)
        RuntimeKind.PRoot, RuntimeKind.Plugin -> environmentRootfsDir(filesDir, environment)
        else -> error("not a PRoot plugin runtime: ${environment.runtime}")
    }
    PluginScriptLaunch.ensureMountPoints(hostRoot, files.id)
    return when (environment.runtime) {
        RuntimeKind.Termux -> PluginScriptLaunch.termuxProot(base, files, script, extraEnv, requestFile)
        else -> PluginScriptLaunch.rootfsProot(base, files, script, extraEnv, requestFile)
    }
}
