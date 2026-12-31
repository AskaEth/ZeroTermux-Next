package dev.zerotermux.common.internal

import android.content.Context
import android.content.res.Resources
import android.icu.text.PluralRules
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.IllegalFormatException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * The strings of one app language, read from the per-language tables the `generateLocaleStrings`
 * Gradle task writes into `assets/locale/`. Some devices resolve `Resources` to the wrong locale
 * for every per-app language override except a couple of tags — observed on a Lenovo TB320FC
 * running Android 15/ZUI, where `fr`, `ja`, `ko`, `id` and region tags like `fr-FR` all fall back
 * to zh-CN resources while `en-US` and `zh-CN` resolve correctly — so callers use this table only
 * when the normal resource path is detected broken.
 *
 * Lookups key on resource entry names via [Resources.getResourceEntryName], so neither R8 nor
 * resource shrinking can invalidate them; the class itself is kept by its call sites like any
 * other code.
 */
class LocaleStrings internal constructor(
    private val resolveName: (Int) -> String?,
    private val strings: Map<String, String>,
    private val plurals: Map<String, Map<String, String>>,
    private val locale: Locale,
    private val selectQuantity: (Int) -> String,
) {
    /** Entry-name lookups are native calls; each resource id resolves once per instance. */
    private val names = ConcurrentHashMap<Int, String>()

    /**
     * Mirrors `Resources.getString(id, args)`: with no arguments the stored text is returned as
     * is (a literal `%%` stays `%%`); with arguments it goes through `String.format`. Null when
     * the id or the entry is unknown, or the format fails.
     */
    fun text(id: Int, vararg args: Any): String? {
        val name = entryName(id) ?: return null
        val template = strings[name] ?: return null
        return render(template, args)
    }

    /**
     * Mirrors `Resources.getQuantityString(id, count, args)`: ICU plural rules pick the category
     * for [count] and a missing one falls back to `other`. Same formatting and null rules as
     * [text].
     */
    fun plural(id: Int, count: Int, vararg args: Any): String? {
        val name = entryName(id) ?: return null
        val items = plurals[name] ?: return null
        val template = items[selectQuantity(count)] ?: items["other"] ?: return null
        return render(template, args)
    }

    private fun entryName(id: Int): String? =
        names.computeIfAbsent(id) { resolveName(it) ?: "" }.ifEmpty { null }

    private fun render(template: String, args: Array<out Any>): String? {
        if (args.isEmpty()) return template
        return try {
            String.format(locale, template, *args)
        } catch (e: IllegalFormatException) {
            null
        }
    }

    companion object {
        private const val ASSET_DIR = "locale"

        /** For languages without a table or a missing/corrupt asset: every lookup misses. */
        private val EMPTY = LocaleStrings(
            resolveName = { null },
            strings = emptyMap(),
            plurals = emptyMap(),
            locale = Locale.ROOT,
            selectQuantity = { "other" },
        )

        /**
         * Loads the table for [tag] ("fr", "fr-FR", "zh-Hans-CN", "id-ID", ...). Only the language
         * subtag picks the file — each table covers its whole language — and tags for languages
         * the app does not ship get [EMPTY].
         *
         * This reads an asset and parses it, so it is meant for a background thread; keep the
         * returned instance and reuse it — it is safe to share between threads.
         */
        fun load(context: Context, tag: String): LocaleStrings {
            val language = languageOf(tag) ?: return EMPTY
            val app = context.applicationContext
            val json = try {
                app.assets.open("$ASSET_DIR/$language.json").use { input ->
                    input.readBytes().toString(Charsets.UTF_8)
                }
            } catch (e: IOException) {
                return EMPTY
            }
            val (strings, plurals) = try {
                parseTable(json)
            } catch (e: JSONException) {
                return EMPTY
            }
            val resources = app.resources
            // The same ICU rules and locale the platform's ResourcesImpl picks plurals with.
            val locale = Locale.forLanguageTag(language)
            val rules = PluralRules.forLocale(locale)
            return LocaleStrings(
                resolveName = { id ->
                    try {
                        resources.getResourceEntryName(id)
                    } catch (e: Resources.NotFoundException) {
                        null
                    }
                },
                strings = strings,
                plurals = plurals,
                locale = locale,
                selectQuantity = { count -> rules.select(count.toDouble()) },
            )
        }

        /** The asset table [tag] resolves to, or null for a language the app does not ship. */
        internal fun languageOf(tag: String): String? {
            val language = tag.substringBefore('-').substringBefore('_').lowercase()
            return when (language) {
                // Indonesian resources live under the legacy "in" qualifier, but the table is
                // named after the modern code, like the AppLanguage tag.
                "in", "id" -> "id"
                "en", "zh", "fr", "ja", "ko" -> language
                else -> null
            }
        }

        /** Parses the generated `{"strings": {...}, "plurals": {...}}` table. */
        internal fun parseTable(json: String): Pair<Map<String, String>, Map<String, Map<String, String>>> {
            val root = JSONObject(json)

            fun entriesOf(table: JSONObject): Map<String, String> {
                val result = LinkedHashMap<String, String>()
                val keys = table.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    result[key] = table.getString(key)
                }
                return result
            }

            val strings = entriesOf(root.optJSONObject("strings") ?: JSONObject())
            val plurals = LinkedHashMap<String, Map<String, String>>()
            root.optJSONObject("plurals")?.let { table ->
                val names = table.keys()
                while (names.hasNext()) {
                    val name = names.next()
                    table.optJSONObject(name)?.let { plurals[name] = entriesOf(it) }
                }
            }
            return strings to plurals
        }
    }
}
