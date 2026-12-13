package dev.zerotermux.plugins.entry

import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PanelContribution
import dev.zerotermux.plugins.PluginCapability
import dev.zerotermux.plugins.PluginRunMode
import dev.zerotermux.plugins.scriptsApplyTo

/**
 * Why an entry target cannot run right now. The same reasons feed three consumers:
 * `disableShortcuts` messages on pinned shortcuts, the home list's per-row state, and
 * the boot filter's skips — so each names one concrete, user-meaningful cause rather
 * than a generic "unavailable".
 */
internal enum class PluginEntryInvalidReason {
    /** No installed plugin carries the target's plugin id (uninstalled, or never installed). */
    PluginMissing,

    /** The plugin is installed but off — disabled, tampered or on an outdated schema. */
    PluginDisabled,

    /** The target's environment id is not in the environment list (deleted). */
    EnvironmentMissing,

    /** The plugin is enabled but the contribution the target names is gone from its manifest. */
    TargetMissing,

    /**
     * The environment exists but the target cannot run there: the plugin's scope or
     * `requires` no longer covers it, or its runtime cannot host scripts.
     */
    EnvironmentUnsupported,
}

/** Which contribution list an [PluginEntryLaunch.Action] came from; the interface picks its page from it. */
internal enum class PluginEntryMenu { Terminal, Environment }

/**
 * A resolved target: what a launch would actually run, with the plugin and environment
 * objects already looked up. [title] is the contribution's own text — the interface
 * resolves [LocalizedText] for its locale; [PluginEntryLaunch.Boot] falls back to the
 * plugin name because a boot script has no title of its own.
 */
internal sealed interface PluginEntryLaunch {
    val plugin: InstalledPlugin
    val environment: LinuxEnvironment
    val title: LocalizedText

    /**
     * A terminal or environment action. [script] is null when the action only opens
     * [panel]; [run] is the effective run mode (an environment action's null protocol
     * default resolves to [PluginRunMode.Background]).
     */
    data class Action(
        override val plugin: InstalledPlugin,
        override val environment: LinuxEnvironment,
        override val title: LocalizedText,
        val menu: PluginEntryMenu,
        val actionId: String,
        val script: String?,
        val panel: PanelContribution?,
        val run: PluginRunMode,
    ) : PluginEntryLaunch

    /** A panel contribution to open in [environment]. */
    data class Panel(
        override val plugin: InstalledPlugin,
        override val environment: LinuxEnvironment,
        val panel: PanelContribution,
    ) : PluginEntryLaunch {
        override val title: LocalizedText get() = panel.title
    }

    /** An `onBoot` script to run in [environment]. */
    data class Boot(
        override val plugin: InstalledPlugin,
        override val environment: LinuxEnvironment,
        val script: String,
    ) : PluginEntryLaunch {
        override val title: LocalizedText get() = plugin.manifest.name
    }
}

/** The outcome of resolving one [PluginEntryTarget] against current state. */
internal sealed interface PluginEntryResolution {
    data class Ready(val launch: PluginEntryLaunch) : PluginEntryResolution
    data class Invalid(val reason: PluginEntryInvalidReason) : PluginEntryResolution
}

/** One entry the pin or home pickers may offer: the target plus what it resolves to. */
internal data class PluginEntryOffer(val target: PluginEntryTarget, val launch: PluginEntryLaunch)

/** A home-page row: the stored target and its current resolution (invalid rows stay visible). */
internal data class PluginHomeEntry(val target: PluginEntryTarget, val resolution: PluginEntryResolution)

/** A boot target that passed every filter, ready for the sequential runner. */
internal data class PluginBootEntry(val target: PluginEntryTarget.Boot, val launch: PluginEntryLaunch.Boot)

/**
 * The pure decisions behind plugin entry points: which stored or offered targets still
 * resolve, and which boot targets are due. No Android types — [canHostScripts] and
 * [profileFor] arrive as predicates so unit tests drive every branch directly; the data
 * layer supplies `environmentFilesPresent`-backed checks and the profile store.
 */
internal object PluginEntryPlan {

    /**
     * Resolves [target] against [plugins] and [environments]. The first failing check
     * wins, in this order: plugin present → plugin enabled → environment present →
     * contribution present → plugin scope/requires → script-hosting runtime. Repair mode
     * is not a resolution concern — callers skip entry points entirely while it is on.
     */
    fun resolve(
        target: PluginEntryTarget,
        plugins: List<InstalledPlugin>,
        environments: List<LinuxEnvironment>,
        canHostScripts: (LinuxEnvironment) -> Boolean,
        profileFor: (LinuxEnvironment) -> RuntimeProfile?,
    ): PluginEntryResolution {
        val plugin = plugins.firstOrNull { it.id == target.pluginId }
            ?: return PluginEntryResolution.Invalid(PluginEntryInvalidReason.PluginMissing)
        if (!plugin.enabled) {
            return PluginEntryResolution.Invalid(PluginEntryInvalidReason.PluginDisabled)
        }
        val environment = environments.firstOrNull { it.id == target.environmentId }
            ?: return PluginEntryResolution.Invalid(PluginEntryInvalidReason.EnvironmentMissing)

        val launch = when (target) {
            is PluginEntryTarget.TerminalAction ->
                resolveAction(plugin, environment, target.actionId, PluginEntryMenu.Terminal)
            is PluginEntryTarget.EnvironmentAction ->
                resolveAction(plugin, environment, target.actionId, PluginEntryMenu.Environment)
            is PluginEntryTarget.Panel ->
                resolvePanel(plugin, environment, target.panelId)
            is PluginEntryTarget.Boot ->
                resolveBoot(plugin, environment, target.script)
        } ?: return PluginEntryResolution.Invalid(PluginEntryInvalidReason.TargetMissing)

        // Scope, requires and script hosting are environment-side failures, told apart
        // from a contribution that vanished.
        if (!environmentApplies(plugin, environment, profileFor(environment), canHostScripts)) {
            return PluginEntryResolution.Invalid(PluginEntryInvalidReason.EnvironmentUnsupported)
        }
        return PluginEntryResolution.Ready(launch)
    }

    /**
     * Every currently runnable shortcut- or home-eligible target, one offer per
     * (contribution, environment) pair of every enabled plugin. Boot scripts are not
     * offered: they are enabled through their own toggle, not picked as entries.
     */
    fun offered(
        plugins: List<InstalledPlugin>,
        environments: List<LinuxEnvironment>,
        canHostScripts: (LinuxEnvironment) -> Boolean,
        profileFor: (LinuxEnvironment) -> RuntimeProfile?,
    ): List<PluginEntryOffer> =
        plugins.asSequence().filter { it.enabled }.flatMap { plugin ->
            environments.asSequence().flatMap { environment ->
                candidateTargets(plugin, environment).asSequence().mapNotNull { target ->
                    (resolve(target, plugins, environments, canHostScripts, profileFor)
                        as? PluginEntryResolution.Ready)?.let { PluginEntryOffer(target, it.launch) }
                }
            }
        }.toList()

    /**
     * The stored home entries in the user's order. Keys that no longer decode are
     * dropped; ones that decode but fail resolution stay, carrying their
     * [PluginEntryResolution.Invalid] so the interface can show why.
     */
    fun homeEntries(
        keys: List<String>,
        plugins: List<InstalledPlugin>,
        environments: List<LinuxEnvironment>,
        canHostScripts: (LinuxEnvironment) -> Boolean,
        profileFor: (LinuxEnvironment) -> RuntimeProfile?,
    ): List<PluginHomeEntry> =
        keys.mapNotNull { key ->
            val target = PluginEntryTarget.parse(key) ?: return@mapNotNull null
            PluginHomeEntry(target, resolve(target, plugins, environments, canHostScripts, profileFor))
        }

    /**
     * The boot targets due to run, in key order: every stored enabled key that decodes
     * to a [PluginEntryTarget.Boot], resolves, and belongs to a plugin declaring the
     * `background` capability — the manifest's `onBoot` contract requires it because a
     * boot run outlives any screen. Repair mode and an empty key set both yield none.
     */
    fun bootDue(
        bootKeys: Set<String>,
        plugins: List<InstalledPlugin>,
        environments: List<LinuxEnvironment>,
        repairMode: Boolean,
        canHostScripts: (LinuxEnvironment) -> Boolean,
        profileFor: (LinuxEnvironment) -> RuntimeProfile?,
    ): List<PluginBootEntry> {
        if (repairMode || bootKeys.isEmpty()) return emptyList()
        return bootKeys.sorted().mapNotNull { key ->
            val target = PluginEntryTarget.parse(key) as? PluginEntryTarget.Boot
                ?: return@mapNotNull null
            val resolution = resolve(target, plugins, environments, canHostScripts, profileFor)
            val launch = (resolution as? PluginEntryResolution.Ready)?.launch
                as? PluginEntryLaunch.Boot ?: return@mapNotNull null
            if (PluginCapability.Background !in launch.plugin.manifest.capabilities) {
                return@mapNotNull null
            }
            PluginBootEntry(target, launch)
        }
    }

    // -- resolution pieces ----------------------------------------------------

    private fun environmentApplies(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        canHostScripts: (LinuxEnvironment) -> Boolean,
    ): Boolean =
        plugin.appliesTo(environment) &&
            plugin.manifest.scriptsApplyTo(environment, profile) &&
            canHostScripts(environment)

    private fun resolveAction(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        actionId: String,
        menu: PluginEntryMenu,
    ): PluginEntryLaunch.Action? {
        val contributions = plugin.manifest.contributions
        val (title, script, panelId, run) = when (menu) {
            PluginEntryMenu.Terminal -> contributions.terminalActions
                .firstOrNull { it.id == actionId }
                ?.let { ActionParts(it.title, it.script, it.panel, it.run) }
                ?: return null
            PluginEntryMenu.Environment -> contributions.environmentActions
                .firstOrNull { it.id == actionId }
                ?.let { ActionParts(it.title, it.script, it.panel, it.run ?: PluginRunMode.Background) }
                ?: return null
        }
        // A dangling panel reference only matters when nothing else can run: the
        // terminal menu resolves it the same lenient way (script still works).
        val panel = panelId?.let { id -> contributions.panels.firstOrNull { it.id == id } }
        if (script == null && panel == null) return null
        return PluginEntryLaunch.Action(
            plugin = plugin,
            environment = environment,
            title = title,
            menu = menu,
            actionId = actionId,
            script = script,
            panel = panel,
            run = run,
        )
    }

    private fun resolvePanel(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        panelId: String,
    ): PluginEntryLaunch.Panel? {
        val panel = plugin.manifest.contributions.panels.firstOrNull { it.id == panelId }
            ?: return null
        return PluginEntryLaunch.Panel(plugin, environment, panel)
    }

    private fun resolveBoot(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        script: String,
    ): PluginEntryLaunch.Boot? {
        if (script.isBlank()) return null
        return PluginEntryLaunch.Boot(plugin, environment, script)
    }

    private data class ActionParts(
        val title: LocalizedText,
        val script: String?,
        val panel: String?,
        val run: PluginRunMode,
    )

    /** The targets [plugin] could offer inside [environment], before resolution filters them. */
    private fun candidateTargets(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
    ): List<PluginEntryTarget> {
        val contributions = plugin.manifest.contributions
        return buildList {
            contributions.terminalActions.forEach {
                add(PluginEntryTarget.TerminalAction(plugin.id, environment.id, it.id))
            }
            contributions.environmentActions.forEach {
                add(PluginEntryTarget.EnvironmentAction(plugin.id, environment.id, it.id))
            }
            contributions.panels.forEach {
                add(PluginEntryTarget.Panel(plugin.id, environment.id, it.id))
            }
        }
    }
}
