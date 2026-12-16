package dev.zerotermux.plugins

/**
 * The values a plugin page holds while open, keyed by component id. Each component keeps one
 * shape: text and number fields a String (a number field holds what the person typed, so a
 * half-typed "1." survives), toggles a Boolean, radios a String, multiselects a List<String>,
 * sliders and progress a Double, info rows a String. Values a script sends in another shape
 * are converted; ones that cannot be are ignored, the way unusable list items are.
 */
internal fun initialPluginPageValues(page: PluginPage, loaded: Map<String, Any?>): Map<String, Any?> {
    val static = page.components.mapNotNull { component ->
        val value: Any? = when (component) {
            is PluginTextField -> component.value.orEmpty()
            is PluginNumberField -> component.value?.let(::numberText).orEmpty()
            is PluginToggle -> component.value
            is PluginRadio -> component.value
            is PluginMultiSelect -> component.value
            is PluginSlider -> (component.value ?: component.min).coerceIn(component.min, component.max)
            is PluginProgress -> component.value
            is PluginInfo, is PluginHeading, is PluginActionRow, is PluginList, is PluginButtons, is PluginEmpty -> null
        }
        value?.let { component.id to it }
    }.toMap()
    return mergePluginPageValues(page, static, loaded)
}

/** [current] with the script's [update] applied component by component. */
internal fun mergePluginPageValues(
    page: PluginPage,
    current: Map<String, Any?>,
    update: Map<String, Any?>,
): Map<String, Any?> {
    if (update.isEmpty()) return current
    val merged = current.toMutableMap()
    page.components.forEach { component ->
        if (!update.containsKey(component.id)) return@forEach
        val raw = update[component.id]
        val value: Any? = when (component) {
            is PluginTextField -> raw?.let { it as? String ?: it.toString() }
            is PluginNumberField -> when (raw) {
                is Number -> numberText(raw.toDouble())
                is String -> raw
                else -> null
            }
            is PluginToggle -> when (raw) {
                is Boolean -> raw
                is String -> raw.toBooleanStrictOrNull()
                else -> null
            }
            is PluginRadio -> raw as? String
            is PluginMultiSelect -> (raw as? List<*>)?.filterIsInstance<String>()
            is PluginSlider -> numberOf(raw)?.coerceIn(component.min, component.max)
            // A null progress is the indeterminate state, so it is a value of its own.
            is PluginProgress -> if (raw == null) {
                merged[component.id] = null
                return@forEach
            } else {
                numberOf(raw)?.coerceIn(0.0, 1.0)
            }
            is PluginInfo -> raw?.toString()
            // An action row's value is its trailing text; `false` hides the row.
            is PluginActionRow -> when (raw) {
                false -> false
                is String -> raw
                is Number -> numberText(raw.toDouble())
                else -> null
            }
            // A button row only shows or hides: `false` hides it, `true` shows it again.
            is PluginButtons -> raw as? Boolean
            is PluginHeading, is PluginList, is PluginEmpty -> null
        }
        if (value != null) merged[component.id] = value
    }
    return merged
}

/**
 * The rows and options an open page shows after a `ui.*` answer or a `{"ui": ...}` push —
 * the one place both apply them, so a submit's response and a resident script's update
 * behave identically. [PluginUiUpdate.items] replaces the list rows whole;
 * [PluginUiUpdate.options] replaces each named component's options while the rest keep
 * theirs. Absent fields leave their side as it was; the pair is (items, options).
 */
internal fun pluginPageRowsAndOptions(
    items: List<PanelItem>,
    options: Map<String, List<PanelOption>>,
    update: PluginUiUpdate,
): Pair<List<PanelItem>, Map<String, List<PanelOption>>> =
    (update.items?.let(::panelItems) ?: items) to (options + panelResponseOptions(update.options))

/**
 * The `values` a submit sends: every input component's current value, number fields as
 * numbers (null when empty). Display components (info, progress) are the script's own.
 */
internal fun submittedPluginPageValues(page: PluginPage, values: Map<String, Any?>): Map<String, Any?> =
    page.components.mapNotNull { component ->
        when (component) {
            is PluginTextField, is PluginToggle, is PluginRadio, is PluginMultiSelect, is PluginSlider ->
                component.id to values[component.id]
            is PluginNumberField -> component.id to (values[component.id] as? String)?.trim()?.toDoubleOrNull()
            else -> null
        }
    }.toMap()

/** Why a number field's text cannot be submitted; null when it can (an empty field can). */
internal enum class PluginNumberProblem { NotNumber, BelowMin, AboveMax, OutOfRange }

internal fun pluginNumberProblem(field: PluginNumberField, text: String): PluginNumberProblem? {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return null
    val number = trimmed.toDoubleOrNull() ?: return PluginNumberProblem.NotNumber
    val min = field.min
    val max = field.max
    val outside = (min != null && number < min) || (max != null && number > max)
    return when {
        !outside -> null
        min != null && max != null -> PluginNumberProblem.OutOfRange
        min != null -> PluginNumberProblem.BelowMin
        else -> PluginNumberProblem.AboveMax
    }
}

/** A bound or value as people write it: no trailing ".0" on whole numbers. */
internal fun numberText(value: Double): String =
    if (value % 1.0 == 0.0 && kotlin.math.abs(value) < 1e15) value.toLong().toString() else value.toString()

private fun numberOf(raw: Any?): Double? = when (raw) {
    is Number -> raw.toDouble()
    is String -> raw.trim().toDoubleOrNull()
    else -> null
}
