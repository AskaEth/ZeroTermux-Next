package dev.zerotermux.plugins

/**
 * A plugin page (doc/plugins.md, `pages`): the ordered components its JSON file declares.
 * The app draws them with its own components; scripts supply values through `ui.load` and
 * receive user actions through `ui.event`. Every component has an [PluginComponent.id] that
 * keys the values a script sends and receives; all user-visible text is a [LocalizedText].
 * The file format allows no style fields — colors, fonts, spacing, sizes and images are the
 * app's alone — and loading, error, empty and submitting states belong to the components,
 * never to the manifest.
 */
internal data class PluginPage(val components: List<PluginComponent>)

/** One problem found while validating a page JSON file, for the install rejection. */
internal data class PluginPageProblem(
    /** Where inside the file, e.g. `components[2].options[0].label.en`. */
    val location: String,
    /** What is wrong and how to fix it, in plain technical English for the plugin author. */
    val message: String,
)

/**
 * What an action, key or settings entry opens: a legacy `panels` entry or a component-model
 * `pages` entry. The two share one id namespace — the manifest parser rejects a page id that
 * repeats a panel id — so a reference resolves unambiguously.
 */
internal sealed interface PluginUiTarget {
    data class Panel(val contribution: PanelContribution) : PluginUiTarget
    data class Page(val contribution: PageContribution) : PluginUiTarget
}

/**
 * One component of a [PluginPage]. The sealed subtypes are the whole component set; the
 * `type` wire value of each is documented on the subtype and in doc/plugins.md.
 */
internal sealed interface PluginComponent {
    /** Keys this component's value in `ui.load`/`ui.event` payloads; unique within the page. */
    val id: String
}

/** `heading`: a section title grouping the components below it. */
internal data class PluginHeading(
    override val id: String,
    val text: LocalizedText,
) : PluginComponent

/**
 * `info`: a label/value row. [value] is the static fallback; a `ui.load` value keyed by [id]
 * replaces it at runtime.
 */
internal data class PluginInfo(
    override val id: String,
    val label: LocalizedText,
    val value: LocalizedText? = null,
) : PluginComponent

/**
 * `action`: a tappable row that performs [action]. [value] is the static trailing text;
 * a `ui.load`/`ui.event`/`{"ui": ...}` value keyed by [id] replaces it, and `false` hides
 * the row entirely — the way a conditional entry ("N unreachable") comes and goes.
 */
internal data class PluginActionRow(
    override val id: String,
    val title: LocalizedText,
    val icon: PluginIcon? = null,
    val action: PluginPageAction,
    val value: LocalizedText? = null,
) : PluginComponent

/**
 * `text`: a text field. [multiline] allows line breaks; [password] masks single-line input
 * (the two never combine). [value] is the initial text; `ui.load` values and user input
 * replace it.
 */
internal data class PluginTextField(
    override val id: String,
    val label: LocalizedText,
    val multiline: Boolean = false,
    val password: Boolean = false,
    val placeholder: LocalizedText? = null,
    val value: String? = null,
) : PluginComponent

/** `number`: a numeric field; [min], [max] and [step] bound it when present. */
internal data class PluginNumberField(
    override val id: String,
    val label: LocalizedText,
    val min: Double? = null,
    val max: Double? = null,
    val step: Double? = null,
    val value: Double? = null,
) : PluginComponent

/** `toggle`: an on/off switch; [value] is the initial state (default off). */
internal data class PluginToggle(
    override val id: String,
    val label: LocalizedText,
    val value: Boolean = false,
) : PluginComponent

/** `radio`: a single-choice field; [options] may be empty when `ui.load` supplies them. */
internal data class PluginRadio(
    override val id: String,
    val label: LocalizedText,
    val options: List<PanelOption> = emptyList(),
    val value: String? = null,
) : PluginComponent

/** `multiselect`: a multiple-choice field; [value] holds the selected option values. */
internal data class PluginMultiSelect(
    override val id: String,
    val label: LocalizedText,
    val options: List<PanelOption> = emptyList(),
    val value: List<String> = emptyList(),
) : PluginComponent

/** `slider`: a value picker on a fixed [min]–[max] range. */
internal data class PluginSlider(
    override val id: String,
    val label: LocalizedText,
    val min: Double,
    val max: Double,
    val step: Double = 1.0,
    val value: Double? = null,
) : PluginComponent

/**
 * `list`: rows the script supplies (same item shape as list panels). [action] runs per row —
 * the tapped row's id and title are the action's context; without it rows are display-only.
 */
internal data class PluginList(
    override val id: String,
    val title: LocalizedText? = null,
    val action: PluginPageAction? = null,
) : PluginComponent

/**
 * `buttons`: a row of buttons. A button's [PluginButton.label] is null only when the component
 * was mapped from a panel schema without `submit` — the app's default submit text applies;
 * page files always carry a label.
 */
internal data class PluginButtons(
    override val id: String,
    val buttons: List<PluginButton>,
) : PluginComponent

/** One button of a [PluginButtons] row. */
internal data class PluginButton(
    val label: LocalizedText?,
    val icon: PluginIcon? = null,
    val action: PluginPageAction,
)

/**
 * `progress`: a progress indicator. [value] is a fraction 0–1; null means indeterminate.
 * The script reports progress through `ui.load` values and `ui.event` responses.
 */
internal data class PluginProgress(
    override val id: String,
    val label: LocalizedText? = null,
    val value: Double? = null,
) : PluginComponent

/** `empty`: the placeholder shown while a page or list has no content. */
internal data class PluginEmpty(
    override val id: String,
    val text: LocalizedText,
) : PluginComponent

/**
 * What a page-internal action does: [Submit] sends the page's current values to the page's
 * script, [OpenPage] navigates to another page of the same plugin, [Back] returns to the
 * previous page, and [Confirm] asks first — [text] may contain `{title}`, replaced by the
 * tapped list row's title — then performs the wrapped action.
 */
internal sealed interface PluginPageAction {
    data object Submit : PluginPageAction
    data class OpenPage(val page: String) : PluginPageAction
    data object Back : PluginPageAction
    data class Confirm(val text: LocalizedText, val action: PluginPageAction) : PluginPageAction
}

/** Whether the action ends on another page, so the row can hint at the drill-in. */
internal fun PluginPageAction.opensPage(): Boolean = when (this) {
    is PluginPageAction.OpenPage -> true
    is PluginPageAction.Confirm -> action.opensPage()
    else -> false
}
