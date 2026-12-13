package dev.zerotermux.plugins

import dev.zerotermux.R

/**
 * The icons a plugin may name (doc/plugins.md): every `ic_*` vector drawable the app ships,
 * minus the launcher artwork. A plugin picks one by [wireName]; the app draws its own asset,
 * so plugin packages never carry images. Adding an icon to the app means adding it here too —
 * the enum is the allowlist the manifest parser checks against.
 */
internal enum class PluginIcon(val wireName: String, val drawableRes: Int) {
    Add("add", R.drawable.ic_add),
    Ai("ai", R.drawable.ic_ai),
    Back("back", R.drawable.ic_back),
    Build("build", R.drawable.ic_build),
    Check("check", R.drawable.ic_check),
    Chevron("chevron", R.drawable.ic_chevron),
    Close("close", R.drawable.ic_close),
    CloudDownload("cloud-download", R.drawable.ic_cloud_download),
    CloudUpload("cloud-upload", R.drawable.ic_cloud_upload),
    Copy("copy", R.drawable.ic_copy),
    Database("database", R.drawable.ic_database),
    Delete("delete", R.drawable.ic_delete),
    Edit("edit", R.drawable.ic_edit),
    ExpandMore("expand-more", R.drawable.ic_expand_more),
    Export("export", R.drawable.ic_export),
    FileImport("file-import", R.drawable.ic_file_import),
    Forum("forum", R.drawable.ic_forum),
    History("history", R.drawable.ic_history),
    Info("info", R.drawable.ic_info),
    Key("key", R.drawable.ic_key),
    Keyboard("keyboard", R.drawable.ic_keyboard),
    KeyboardHide("keyboard-hide", R.drawable.ic_keyboard_hide),
    Layers("layers", R.drawable.ic_layers),
    Monitor("monitor", R.drawable.ic_monitor),
    MoreVert("more-vert", R.drawable.ic_more_vert),
    OpenInNew("open-in-new", R.drawable.ic_open_in_new),
    Palette("palette", R.drawable.ic_palette),
    Paste("paste", R.drawable.ic_paste),
    Play("play", R.drawable.ic_play),
    Plugins("plugins", R.drawable.ic_plugins),
    Search("search", R.drawable.ic_search),
    SecurityKey("security-key", R.drawable.ic_security_key),
    Server("server", R.drawable.ic_server),
    Settings("settings", R.drawable.ic_settings),
    Shield("shield", R.drawable.ic_shield),
    Speed("speed", R.drawable.ic_speed),
    Stop("stop", R.drawable.ic_stop),
    TabOutline("tab-outline", R.drawable.ic_tab_outline),
    Terminal("terminal", R.drawable.ic_terminal),
    ThemeDark("theme-dark", R.drawable.ic_theme_dark),
    ThemeLight("theme-light", R.drawable.ic_theme_light),
    ThemeSystem("theme-system", R.drawable.ic_theme_system),
    Verified("verified", R.drawable.ic_verified),
    Visibility("visibility", R.drawable.ic_visibility),
    VisibilityOff("visibility-off", R.drawable.ic_visibility_off),
    ;

    companion object {
        /** The icon a manifest `icon` value names, or null when it names none. */
        fun parse(value: String): PluginIcon? = entries.firstOrNull { it.wireName == value }
    }
}
