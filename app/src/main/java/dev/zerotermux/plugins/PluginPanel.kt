package dev.zerotermux.plugins

/**
 * The parsed panel schema file (doc/plugins.md): a form collects values the script
 * receives on panel.submit, a list shows the items panel.load returned and submits
 * the tapped item's id.
 */
internal data class PanelSchema(
    val kind: PanelKind,
    val fields: List<PanelField>,
    /** Label of the submit button; null uses the app's default submit text. */
    val submitLabel: LocalizedText?,
    /** Asked before a form submits or a list entry is picked; `{title}` names the tapped entry. */
    val confirm: LocalizedText? = null,
) {
    /** [confirm] with `{title}` replaced by [itemTitle]; form panels pass null. */
    fun confirmFor(itemTitle: String?): LocalizedText? {
        val text = confirm ?: return null
        if (itemTitle == null) return text
        return LocalizedText(
            text.texts.mapValues { (_, value) -> value.replace("{title}", itemTitle) },
        )
    }
}

internal enum class PanelKind { Form, List }

internal enum class PanelFieldType { Text, Toggle, Choice }

internal data class PanelOption(val value: String, val label: LocalizedText)

internal data class PanelField(
    val key: String,
    val label: LocalizedText,
    val type: PanelFieldType,
    val options: List<PanelOption>,
)

/** One row of a list panel: what the script put in the item's id/title/subtitle fields. */
internal data class PanelItem(
    val id: String,
    val title: String,
    val subtitle: String?,
    /** The item's `selected` flag; only the first flagged item counts. */
    val selected: Boolean = false,
)

/** The items panel.load returned, as rows of a list panel. Items without a usable title are skipped. */
internal fun panelItems(items: List<Any?>?): List<PanelItem> {
    if (items == null) return emptyList()
    var selectedSeen = false
    return items.mapIndexedNotNull { index, item ->
        val map = item as? Map<*, *> ?: return@mapIndexedNotNull null
        fun text(key: String) = (map[key] as? String)?.takeIf { it.isNotBlank() }
        val title = text("title") ?: text("name") ?: text("label") ?: text("id")
            ?: return@mapIndexedNotNull null
        val flagged = map["selected"] == true && !selectedSeen
        selectedSeen = selectedSeen || flagged
        PanelItem(
            id = text("id") ?: index.toString(),
            title = title,
            subtitle = text("subtitle") ?: text("summary") ?: text("description"),
            selected = flagged,
        )
    }
}

/** The form value [field] gets from a panel.load or panel.submit payload, coerced to its type. */
internal fun panelFieldValue(field: PanelField, values: Map<String, Any?>): Any? {
    val raw = values[field.key] ?: return null
    return when (field.type) {
        PanelFieldType.Text -> raw as? String ?: raw.toString()
        PanelFieldType.Toggle -> when (raw) {
            is Boolean -> raw
            is String -> raw.equals("true", ignoreCase = true)
            is Number -> raw.toInt() != 0
            else -> null
        }
        PanelFieldType.Choice -> (raw as? String)?.takeIf { value ->
            field.options.any { it.value == value }
        }
    }
}

/**
 * What a form field submits when neither panel.load nor the user gave it a value: the same
 * value the field shows before any input, so an untouched field never submits null. Choice
 * fields always have at least one option in a loaded panel (panel.load fails otherwise).
 */
internal fun panelFieldDefault(field: PanelField): Any = when (field.type) {
    PanelFieldType.Text -> ""
    PanelFieldType.Toggle -> false
    PanelFieldType.Choice -> field.options.first().value
}

/**
 * The `options` object of a panel.load response, keyed by field key: each entry is an
 * array of `{"value", "label"}` objects whose `label` is a plain string, not a text object.
 * Malformed entries are skipped like unusable list items.
 */
internal fun panelResponseOptions(options: Map<String, Any?>?): Map<String, List<PanelOption>> {
    if (options == null) return emptyMap()
    return options.mapNotNull { (key, raw) ->
        val entries = raw as? List<*> ?: return@mapNotNull null
        val parsed = entries.mapNotNull { entry ->
            val map = entry as? Map<*, *> ?: return@mapNotNull null
            val value = (map["value"] as? String)?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val label = (map["label"] as? String)?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            PanelOption(value, LocalizedText(mapOf("en" to label)))
        }
        key to parsed
    }.toMap()
}

/**
 * [schema] with a panel.load response's `options` applied: a response entry replaces the
 * choice field's static options. Null when a choice field ends up with no options at all —
 * the panel cannot draw it and the load fails.
 */
internal fun panelSchemaWithOptions(
    schema: PanelSchema,
    options: Map<String, Any?>?,
): PanelSchema? {
    val dynamic = panelResponseOptions(options)
    val fields = schema.fields.map { field ->
        if (field.type != PanelFieldType.Choice) return@map field
        val effective = dynamic[field.key] ?: field.options
        if (effective.isEmpty()) return null
        field.copy(options = effective)
    }
    return schema.copy(fields = fields)
}

/**
 * The component-model view of a panel schema (doc/plugins.md): a form becomes its field
 * components plus a submit button row, a list becomes a list component whose rows submit.
 * `confirm` wraps the submit in a [PluginPageAction.Confirm]; `{title}` stays for the
 * interface to replace with the tapped row's title, exactly like [PanelSchema.confirmFor].
 * The submit button's id is reserved so it can never collide with a field key.
 */
internal fun PanelSchema.components(): List<PluginComponent> {
    val submit = PluginPageAction.Submit.let { action ->
        confirm?.let { PluginPageAction.Confirm(it, action) } ?: action
    }
    return when (kind) {
        PanelKind.Form -> fields.map { it.component() } + PluginButtons(
            id = SUBMIT_COMPONENT_ID,
            buttons = listOf(PluginButton(label = submitLabel, action = submit)),
        )
        PanelKind.List -> listOf(
            PluginList(id = LIST_COMPONENT_ID, action = submit),
        )
    }
}

private fun PanelField.component(): PluginComponent = when (type) {
    PanelFieldType.Text -> PluginTextField(id = key, label = label)
    PanelFieldType.Toggle -> PluginToggle(id = key, label = label)
    PanelFieldType.Choice -> PluginRadio(id = key, label = label, options = options)
}

/** Component ids the panel mapping reserves; `__` keeps them clear of typical field keys. */
private const val SUBMIT_COMPONENT_ID = "__submit"
private const val LIST_COMPONENT_ID = "__list"
