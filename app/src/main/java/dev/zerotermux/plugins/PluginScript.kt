package dev.zerotermux.plugins

import dev.zerotermux.environment.DirectoryBind
import dev.zerotermux.environment.OsReleaseInfo
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile

/**
 * The call protocol between the app and plugin scripts, version 2 (doc/plugins.md, Script
 * protocol). The app writes one JSON request object to the script's standard input — or a
 * request file for session runs — plus the `ZT_*` environment variables, and reads JSON
 * Lines back from its standard output: event lines while it runs and a final line carrying
 * `ok` as the response. Standard error goes to the log. Scripts run inside an environment
 * as the user, launched through the runtime engines by the data layer.
 *
 * JSON values in request `values`, [PluginResponse.values] and [PluginResponse.items]
 * are plain Kotlin data: strings, booleans, numbers, null, maps and lists. Numbers keep
 * the type org.json parsed them into (Integer, Long or Double); callers should read them
 * as [Number].
 */

/** What the script is asked to do; [wireName] is the request's "kind". */
internal enum class PluginKind(val wireName: String) {
    /** A "More" menu action in a terminal session. */
    Action("action"),
    /** Fill a panel's form or list. */
    PanelLoad("panel.load"),
    /** Submit the values entered in a panel. */
    PanelSubmit("panel.submit"),
    /** One line of text on the environment details page. */
    Info("info"),
    /** Create an environment of a runtime the plugin provides. */
    RuntimeCreate("runtime.create"),
    RuntimeStart("runtime.start"),
    RuntimeStop("runtime.stop"),
    RuntimeStatus("runtime.status"),
    /** One run of a background task. */
    TaskRun("task.run"),
    /** Bring one contributed service up; the script then keeps running as its supervisor. */
    ServiceStart("service.start"),
    /** Let one contributed service shut down before its process tree is killed. */
    ServiceStop("service.stop"),
    /** Fill a plugin page's component values when the page opens. */
    UiLoad("ui.load"),
    /** Deliver one user interaction inside a plugin page. */
    UiEvent("ui.event"),
    /** Generate a dynamic `colorSchemes`/`extraKeys` contribution's data for one environment. */
    DataLoad("data.load"),
    /** Answer one tool call a plugin contributes to the MCP server. */
    McpCall("mcp.call"),
    /** Environment and session lifecycle hooks. */
    HookEnvironmentCreated("hook.environment.created"),
    HookEnvironmentBeforeStart("hook.environment.beforeStart"),
    HookEnvironmentStarted("hook.environment.started"),
    HookEnvironmentBeforeStop("hook.environment.beforeStop"),
    HookSessionOpened("hook.session.opened"),
    /** Persistent status line script for an open terminal session. */
    TerminalStatus("terminalStatus"),
    /** Public operation invoked by another plugin over the host channel. */
    Call("call"),
}

/** The environment a script runs in, sent as the request's "environment". */
internal data class PluginEnvironmentInfo(
    val id: Long,
    /** The guest's os-release identity; [OsReleaseInfo.EMPTY] when it could not be read. */
    val os: OsReleaseInfo,
    val runtime: RuntimeKind,
    /** Whether the script runs as uid 0 — the request's "root" and `requires.root`'s input. */
    val root: Boolean,
)

/**
 * The terminal settings in effect when a script call was triggered, sent as the
 * request's "terminal". Scripts read them to export the current configuration (the
 * `~/.termux` files) or to build on it. Null on the request when the call has no
 * terminal context — environment pages, plugin details, background tasks.
 */
internal data class PluginTerminalContext(
    /** The color scheme in effect, in the `colorSchemes` data-file format. */
    val colorScheme: PluginTerminalColors,
    /** The extra-keys layout in effect, as rows of key labels. */
    val extraKeys: List<List<String>>,
    /** The terminal font size in sp. */
    val fontSize: Int,
    /** Whether the terminal cursor blinks; null when unknown. */
    val cursorBlink: Boolean? = null,
    /** Maximum lines kept in terminal scrollback; null when unknown. */
    val scrollbackLines: Int? = null,
    /** Whether the terminal vibrates on bell; null when unknown. */
    val bellVibrate: Boolean? = null,
)

/** One status line emitted by a plugin's `terminalStatus` script while a session is open. */
internal data class PluginTerminalStatusLine(
    val status: String,
    val action: String? = null,
)

/**
 * The terminal session that triggered a script call, sent as the request's
 * "session" — a terminal action runs inside one, an environment action or a
 * plugin page does not. Null on the request when no session triggered the call.
 */
internal data class PluginSessionContext(
    /** The session's title; null when the session has none. */
    val title: String?,
    /** The environment the session belongs to. */
    val environmentId: Long,
)

/** The JSON object written to the script's standard input. */
internal data class PluginRequest(
    val kind: PluginKind,
    /** BCP 47 tag of the language the interface shows; sent as "locale". */
    val locale: String,
    val environment: PluginEnvironmentInfo,
    /** Form values, action parameters or task input; an empty object when unused. */
    val values: Map<String, Any?> = emptyMap(),
    /** The terminal settings the call may read; null when the call has no terminal context. */
    val terminal: PluginTerminalContext? = null,
    /** The session that triggered the call; null when none did. */
    val session: PluginSessionContext? = null,
)

/**
 * The request's `environment.runtime` word (doc/plugins.md, script protocol): the runtime
 * engine names the script was launched through. [RuntimeKind.Avf] is never a script host.
 */
internal val RuntimeKind.scriptWireName: String
    get() = when (this) {
        RuntimeKind.PRoot -> "proot"
        RuntimeKind.Chroot -> "chroot"
        RuntimeKind.ChrootNg -> "chroot-ng"
        RuntimeKind.Termux -> "termux"
        RuntimeKind.Plugin -> "plugin"
        RuntimeKind.Avf -> "avf"
    }

/**
 * Whether plugin scripts run as uid 0 under [runtime]: PRoot's fake root follows the
 * environment's [RuntimeProfile.fakeRoot] (the default profile fakes root); chroot-ng
 * always launches with its `-u` root, which plugin scripts inherit from the session
 * launch; chroot's real root and plugin runtimes — which launch through the same fake-root
 * PRoot — are root; Termux and AVF are not.
 */
internal fun scriptRunsAsRoot(runtime: RuntimeKind, profile: RuntimeProfile?): Boolean = when (runtime) {
    RuntimeKind.PRoot -> profile?.fakeRoot ?: true
    RuntimeKind.Chroot, RuntimeKind.ChrootNg, RuntimeKind.Plugin -> true
    RuntimeKind.Termux, RuntimeKind.Avf -> false
}

/**
 * A terminal-settings change a script asked for with `apply`. Every field is
 * optional; the app shows the person what would change, and only an accepted
 * change is written. The wire formats match the plugin data files: [colorScheme]
 * is a `colorSchemes` file's content, [extraKeys] an `extraKeys` file's rows.
 */
internal data class PluginTerminalApply(
    val colorScheme: PluginTerminalColors? = null,
    val extraKeys: List<List<String>>? = null,
    /** Terminal font size in sp; the protocol accepts only the app's own range. */
    val fontSize: Int? = null,
) {
    /** Nothing to change; the decoder treats an empty `apply` as absent. */
    val isEmpty: Boolean get() = colorScheme == null && extraKeys == null && fontSize == null
}

/**
 * The spec for a runtime profile an `environment` response asks to create
 * (`environment.newProfile`). Every field is optional; an absent field takes the
 * [RuntimeProfile] default when the profile is built, so a spec can carry only the
 * settings the plugin actually changes. Wire names match the profile store's JSON.
 */
internal data class PluginNewProfile(
    val sharedStorage: Boolean? = null,
    val binds: List<DirectoryBind>? = null,
    val dns: List<String>? = null,
    val fakeRoot: Boolean? = null,
    val isolate: Boolean? = null,
    val memoryLimitMb: Int? = null,
    val cpuLimitPercent: Int? = null,
    val hostname: String? = null,
    val readOnlyRoot: Boolean? = null,
) {
    /** Builds the profile once the app has picked [id], [runtime] and a display [name]. */
    fun toProfile(id: String, runtime: RuntimeKind, name: String?): RuntimeProfile = RuntimeProfile(
        id = id,
        runtime = runtime,
        name = name,
        sharedStorage = sharedStorage ?: true,
        binds = binds ?: emptyList(),
        dns = dns ?: emptyList(),
        fakeRoot = fakeRoot ?: true,
        isolate = isolate ?: false,
        memoryLimitMb = memoryLimitMb,
        cpuLimitPercent = cpuLimitPercent,
        hostname = hostname,
        readOnlyRoot = readOnlyRoot ?: false,
    )
}

/**
 * A change to the environment the script ran in, asked for with `environment`.
 * Only plugins declaring the `modify-environment` capability may request one, and
 * only for an environment the plugin applies to; the app confirms every accepted
 * change before writing it. [profile] picks an existing runtime profile while
 * [newProfile] describes a new one — the two never appear together.
 */
internal data class PluginEnvironmentChange(
    /** A new display name; blank clears the custom name like the rename dialog does. */
    val name: String? = null,
    /** Id of an existing runtime profile to switch the environment to. */
    val profile: String? = null,
    /** A new runtime profile to create and switch to. */
    val newProfile: PluginNewProfile? = null,
    /** Guest-absolute path of the shell new sessions start; must be one the runtime offers. */
    val loginShell: String? = null,
) {
    /** Nothing to change; the decoder treats an empty `environment` as absent. */
    val isEmpty: Boolean get() =
        name == null && profile == null && newProfile == null && loginShell == null
}

/**
 * The JSON object read back from the script's standard output. Only the fields
 * the protocol defines are kept; unknown fields are ignored. Which fields are
 * meaningful depends on [PluginKind]: `info` answers with [text], `panel.load`
 * with [values] and [items], `action` may add [message].
 */
internal data class PluginResponse(
    val ok: Boolean,
    /** A sentence for people when [ok] is false. */
    val error: String? = null,
    val text: String? = null,
    val message: String? = null,
    val values: Map<String, Any?>? = null,
    val items: List<Any?>? = null,
    /** `panel.load`: choice-field options keyed by field key, replacing the schema's. */
    val options: Map<String, Any?>? = null,
    /** `runtime.start`/`runtime.status`: the command new sessions in the environment run. */
    val command: String? = null,
    /** `runtime.status`: the runtime's own state word, such as "running" or "stopped". */
    val state: String? = null,
    /**
     * An address the interface may offer to open — `https`, `vnc`, a plugin's own scheme.
     * Any final response may carry it; [openablePluginUri] decides what survives.
     */
    val open: String? = null,
    /**
     * A terminal-settings change to confirm then apply. Any response may carry it;
     * the app layer decides which calls may use it.
     */
    val apply: PluginTerminalApply? = null,
    /**
     * A change to the environment the script ran in. Accepted only when the plugin
     * declared `modify-environment` and applies to that environment — the runtime
     * turns a refused one into an invalid response and logs the reason.
     */
    val environment: PluginEnvironmentChange? = null,
    /** `ui.*`: id of another page of the same plugin to show instead of the current one. */
    val page: String? = null,
    /** `ui.*`: close the page after this response. */
    val close: Boolean? = null,
    /** `mcp.call`: the tool result — text, or a structured JSON object or array. */
    val content: Any? = null,
    /** `data.load`: the generated data file's content, an object or an array. */
    val data: Any? = null,
    /** `info` for a toggle menu item: the switch's current state. */
    val checked: Boolean? = null,
)

/**
 * The payload of a `{"ui": ...}` event line: a plugin page update pushed by a
 * resident script while its page stays open (the same mechanism services use for
 * `status`/`open`/`progress`). The fields mirror what a `ui.*` response may carry;
 * [values] holds the new component values keyed by component id. Page content is
 * passed as raw JSON here — the typed component model lands with the manifest work.
 */
internal data class PluginUiUpdate(
    val values: Map<String, Any?>? = null,
    /** New rows for the page's lists, replacing the current ones (same shape as `ui.load`). */
    val items: List<Any?>? = null,
    /** New radio and multiselect options keyed by component id, replacing those components' options. */
    val options: Map<String, Any?>? = null,
    val page: String? = null,
    val close: Boolean? = null,
    val apply: PluginTerminalApply? = null,
    val environment: PluginEnvironmentChange? = null,
    val message: String? = null,
)

/**
 * A non-response line of a script's standard output (protocol 2): every line is one JSON
 * object, the one carrying `ok` is the final response and the rest are events. Events may
 * appear in any call kind; which ones a caller acts on is its own choice.
 */
internal sealed interface PluginScriptEvent {
    /** 0 to 1 completion; [value] null means the script cannot say how far it is. */
    data class Progress(val value: Double?) : PluginScriptEvent

    /** One line of status text; each new one replaces the previous. */
    data class Status(val text: String) : PluginScriptEvent

    /** A URI the script wants opened; the latest one replaces the previous (services). */
    data class Open(val uri: String) : PluginScriptEvent
}

/** URI schemes a script's `open` may never name: they reach local content, not a handler. */
private val REFUSED_OPEN_SCHEMES = setOf("intent", "file", "content")

private val URI_SCHEME = Regex("[A-Za-z][A-Za-z0-9+.-]*")

/**
 * The open link a script response or event may hand to the interface, or null when the
 * value is absent, has no scheme, or names a refused one. Every other scheme — `https`,
 * `vnc`, a plugin's own — passes; confirming and opening it is the interface's job.
 */
internal fun openablePluginUri(raw: String?): String? {
    val uri = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val colon = uri.indexOf(':')
    if (colon <= 0) return null
    val scheme = uri.substring(0, colon)
    if (!URI_SCHEME.matches(scheme)) return null
    return if (scheme.lowercase() in REFUSED_OPEN_SCHEMES) null else uri
}

/** Why a script call failed before or without a usable response. */
internal enum class ScriptFailureKind {
    /** The script did not finish within the timeout and was killed. */
    Timeout,
    /** Standard output grew past the limit and the process was killed. */
    OutputTooLarge,
    /** The process exited with a non-zero status. */
    ExitCode,
    /** Standard output was not a valid protocol response. */
    InvalidJson,
    /** Standard output ended without a line carrying `ok`. */
    MissingOk,
    /** A persistent call's process exited before it could be handed to the caller. */
    EarlyExit,
    /** The run was cancelled but its processes could not be ended. */
    KillFailed,
}

/**
 * A failed script call. [response] and [stderrTail] keep whatever the script
 * produced anyway: a non-zero exit may still carry a JSON error reply, and the
 * stderr tail feeds the log.
 */
internal data class ScriptFailure(
    val kind: ScriptFailureKind,
    /** Process exit status; set for [ScriptFailureKind.ExitCode] and [ScriptFailureKind.EarlyExit]. */
    val exitCode: Int? = null,
    /** A valid response the script printed anyway, when one could be parsed. */
    val response: PluginResponse? = null,
    /** The tail of the script's standard error, kept for the log only. */
    val stderrTail: String = "",
    /** Why the output was rejected, for the log, when [kind] is [ScriptFailureKind.InvalidJson]. */
    val detail: String? = null,
)

/** The outcome of one script call. */
internal sealed interface PluginScriptResult {
    /**
     * The script answered with a valid protocol response; [PluginResponse.ok]
     * says whether the script considered the call successful. An `ok: false`
     * answer is still a response, not a [Failed].
     */
    data class Responded(val response: PluginResponse) : PluginScriptResult

    /** The call failed; [failure] carries the kind and whatever output existed. */
    data class Failed(val failure: ScriptFailure) : PluginScriptResult
}

/** The outcome of a background run once its process ended. */
internal sealed interface BackgroundScriptResult {
    data class Responded(val response: PluginResponse) : BackgroundScriptResult
    data class Failed(val failure: ScriptFailure) : BackgroundScriptResult

    /** The person cancelled the run; kept apart from [Failed] so it is not reported as an error. */
    data object Cancelled : BackgroundScriptResult
}

/** The stable lowercase id a script failure is reported under; null means the run ended without saying why. */
internal val ScriptFailureKind?.failureId: String
    get() = this?.name?.replace(Regex("([a-z])([A-Z])"), "$1_$2")?.lowercase() ?: "unknown"

/**
 * Whether [plugin] declared `modify-environment`, the capability that lets its scripts request
 * environment changes. The manifest keeps it as its own flag rather than a [PluginCapability]:
 * it gates the protocol instead of describing what a script does.
 */
internal fun InstalledPlugin.canModifyEnvironment(): Boolean = manifest.modifyEnvironment
