package dev.zerotermux.terminal

import androidx.compose.ui.graphics.toArgb
import dev.zerotermux.plugins.PluginColorSchemeEntry
import dev.zerotermux.plugins.PluginTerminalColors

/**
 * Built-in preset terminal color scheme with a fixed key under `builtin/`.
 */
internal data class BuiltInSchemeEntry(
    val key: String,
    val name: String,
    val colors: PluginTerminalColors,
)

/**
 * Terminal color schemes that ship with the app, and the person's own. The default dark scheme
 * is the emulator's own palette and is selected by no key at all; the light one, extra built-in
 * presets and the custom one are chosen by keys no plugin can produce, because plugin keys are
 * "<plugin id>/<contribution id>" and plugin ids contain a dot.
 */
internal object BuiltInSchemes {
    const val LIGHT_KEY = "builtin/light"
    const val CUSTOM_KEY = "builtin/custom"
    const val SOLARIZED_DARK_KEY = "builtin/solarized-dark"
    const val SOLARIZED_LIGHT_KEY = "builtin/solarized-light"
    const val NORD_KEY = "builtin/nord"
    const val DRACULA_KEY = "builtin/dracula"
    const val ONE_DARK_KEY = "builtin/one-dark"

    val Dark = PluginTerminalColors(
        foreground = TerminalForeground.toArgb(),
        background = TerminalBackground.toArgb(),
        cursor = TerminalForeground.toArgb(),
        ansi = TerminalAnsiColors.toList(),
    )

    /** Dark text on a near-white background, with an ANSI palette that stays readable on it. */
    val Light = PluginTerminalColors(
        foreground = 0xFF1F2328.toInt(),
        background = 0xFFFAFAFA.toInt(),
        cursor = 0xFF1F2328.toInt(),
        ansi = listOf(
            0xFF24292F, 0xFFCF222E, 0xFF116329, 0xFF7D4E00,
            0xFF0969DA, 0xFF8250DF, 0xFF1B7C83, 0xFF6E7781,
            0xFF57606A, 0xFFA40E26, 0xFF1A7F37, 0xFF633C01,
            0xFF218BFF, 0xFFA475F9, 0xFF3192AA, 0xFF8C959F,
        ).map { it.toInt() },
    )

    val extraSchemes: List<BuiltInSchemeEntry> = listOf(
        BuiltInSchemeEntry(
            key = SOLARIZED_DARK_KEY,
            name = "Solarized Dark",
            colors = PluginTerminalColors(
                foreground = 0xFF839496.toInt(),
                background = 0xFF002B36.toInt(),
                cursor = 0xFF93A1A1.toInt(),
                ansi = listOf(
                    0xFF073642, 0xFFDC322F, 0xFF859900, 0xFFB58900,
                    0xFF268BD2, 0xFFD33682, 0xFF2AA198, 0xFFEEE8D5,
                    0xFF002B36, 0xFFCB4B16, 0xFF586E75, 0xFF657B83,
                    0xFF839496, 0xFF6C71C4, 0xFF93A1A1, 0xFFFDF6E3,
                ).map { it.toInt() },
            ),
        ),
        BuiltInSchemeEntry(
            key = SOLARIZED_LIGHT_KEY,
            name = "Solarized Light",
            colors = PluginTerminalColors(
                foreground = 0xFF657B83.toInt(),
                background = 0xFFFDF6E3.toInt(),
                cursor = 0xFF586E75.toInt(),
                ansi = listOf(
                    0xFF073642, 0xFFDC322F, 0xFF859900, 0xFFB58900,
                    0xFF268BD2, 0xFFD33682, 0xFF2AA198, 0xFFEEE8D5,
                    0xFF002B36, 0xFFCB4B16, 0xFF586E75, 0xFF657B83,
                    0xFF839496, 0xFF6C71C4, 0xFF93A1A1, 0xFFFDF6E3,
                ).map { it.toInt() },
            ),
        ),
        BuiltInSchemeEntry(
            key = NORD_KEY,
            name = "Nord",
            colors = PluginTerminalColors(
                foreground = 0xFFD8DEE9.toInt(),
                background = 0xFF2E3440.toInt(),
                cursor = 0xFFD8DEE9.toInt(),
                ansi = listOf(
                    0xFF3B4252, 0xFFBF616A, 0xFFA3BE8C, 0xFFEBCB8B,
                    0xFF81A1C1, 0xFFB48EAD, 0xFF88C0D0, 0xFFE5E9F0,
                    0xFF4C566A, 0xFFBF616A, 0xFFA3BE8C, 0xFFEBCB8B,
                    0xFF81A1C1, 0xFFB48EAD, 0xFF8FBCBB, 0xFFECEFF4,
                ).map { it.toInt() },
            ),
        ),
        BuiltInSchemeEntry(
            key = DRACULA_KEY,
            name = "Dracula",
            colors = PluginTerminalColors(
                foreground = 0xFFF8F8F2.toInt(),
                background = 0xFF282A36.toInt(),
                cursor = 0xFFF8F8F2.toInt(),
                ansi = listOf(
                    0xFF21222C, 0xFFFF5555, 0xFF50FA7B, 0xFFF1FA8C,
                    0xFFBD93F9, 0xFFFF79C6, 0xFF8BE9FD, 0xFFF8F8F2,
                    0xFF6272A4, 0xFFFF6E6E, 0xFF69FF94, 0xFFFFFFA5,
                    0xFFD6ACFF, 0xFFFF92DF, 0xFFA4FFFF, 0xFFFFFFFF,
                ).map { it.toInt() },
            ),
        ),
        BuiltInSchemeEntry(
            key = ONE_DARK_KEY,
            name = "One Dark",
            colors = PluginTerminalColors(
                foreground = 0xFFABB2BF.toInt(),
                background = 0xFF282C34.toInt(),
                cursor = 0xFF528BFF.toInt(),
                ansi = listOf(
                    0xFF282C34, 0xFFE06C75, 0xFF98C379, 0xFFE5C07B,
                    0xFF61AFEF, 0xFFC678DD, 0xFF56B6C2, 0xFFABB2BF,
                    0xFF5C6370, 0xFFE06C75, 0xFF98C379, 0xFFE5C07B,
                    0xFF61AFEF, 0xFFC678DD, 0xFF56B6C2, 0xFFFFFFFF,
                ).map { it.toInt() },
            ),
        ),
    )

    fun extraByKey(key: String?): BuiltInSchemeEntry? = extraSchemes.firstOrNull { it.key == key }

    /**
     * The colors a selection stands for. A plugin scheme whose plugin was disabled or removed,
     * or custom colors never set, fall back to the dark default the emulator starts with.
     */
    fun resolve(
        selection: String?,
        pluginSchemes: List<PluginColorSchemeEntry>,
        custom: PluginTerminalColors?,
    ): PluginTerminalColors = when (selection) {
        null -> Dark
        LIGHT_KEY -> Light
        CUSTOM_KEY -> custom ?: Dark
        else -> extraByKey(selection)?.colors
            ?: pluginSchemes.firstOrNull { it.key == selection }?.colors
            ?: Dark
    }
}
