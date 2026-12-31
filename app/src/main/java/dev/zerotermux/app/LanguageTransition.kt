package dev.zerotermux.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.os.Build
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.zerotermux.common.LANGUAGE_FADE_MS
import dev.zerotermux.common.LocalLocaleStrings
import dev.zerotermux.common.internal.LocaleStrings
import dev.zerotermux.settings.AppLanguage
import dev.zerotermux.settings.data.AppLanguages
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val LocalLanguageChoice = compositionLocalOf { AppLanguage.System }
internal val LocalLanguageSwitcher = compositionLocalOf<(AppLanguage) -> Unit> {
    error("LanguageTransition is missing")
}

@Composable
internal fun LanguageTransition(content: @Composable () -> Unit) {
    val activity = requireNotNull(LocalActivity.current)
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    var choice by remember(activity) { mutableStateOf(AppLanguages.current(activity)) }
    val deviceTag = remember(activity, configuration.locales, choice) { AppLanguages.deviceLanguageTag(activity) }

    // Changing app language from system settings or sync need not recreate the activity.
    LifecycleResumeEffect(activity, configuration.locales) {
        choice = AppLanguages.current(activity)
        onPauseOrDispose { }
    }
    DisposableEffect(activity) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                choice = AppLanguages.current(activity)
            }
        }
        ContextCompat.registerReceiver(
            activity, receiver, IntentFilter(Intent.ACTION_LOCALE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        onDispose { activity.unregisterReceiver(receiver) }
    }

    // Some Android 13+ devices persist the choice but keep delivering the system locale.
    // Only override this composition, never mutate the activity's shared Resources.
    val tag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        (choice != AppLanguage.System || AppLanguages.pickOf(deviceTag) != AppLanguage.System)
    ) {
        // If the first system language is unsupported, Android may have resolved a later one.
        AppLanguages.overrideTag(choice, configuration.locales.get(0)?.toLanguageTag(), deviceTag)
    } else null
    val localized = if (tag == null) {
        LocalResources.current
    } else remember(context, configuration, tag) {
        // Some builds accept US English but silently substitute Chinese for bare "en".
        val locale = if (tag == "en") Locale.US else Locale.forLanguageTag(tag)
        context.createConfigurationContext(Configuration().apply { setLocale(locale) }).resources
    }
    // A few ROMs also rewrite explicit configuration contexts. Only those need the
    // bundled texts. Keep the platform path for every locale Android resolved.
    val fallback = choice.tag?.takeIf {
        tag != null && AppLanguages.languageOf(it) !=
            AppLanguages.languageOf(localized.configuration.locales.get(0)?.toLanguageTag())
    }
    var texts by remember(fallback) { mutableStateOf<LocaleStrings?>(null) }
    LaunchedEffect(fallback) {
        if (fallback != null) {
            texts = withContext(Dispatchers.IO) { LocaleStrings.load(activity.applicationContext, fallback) }
        }
    }
    val displayConfig = remember(configuration, localized, fallback) {
        if (tag == null) configuration else Configuration(localized.configuration).apply {
            if (fallback != null) setLocale(Locale.forLanguageTag(fallback))
        }
    }
    val layer = rememberGraphicsLayer()
    val scope = rememberCoroutineScope()
    var capture by remember { mutableStateOf<Job?>(null) }
    var cover by remember { mutableStateOf<ImageBitmap?>(null) }
    val switch: (AppLanguage) -> Unit = { language ->
        capture?.cancel()
        if (language != choice) {
            capture = scope.launch {
                val changing = AppLanguages.displayLanguage(language, deviceTag) !=
                    AppLanguages.displayLanguage(choice, deviceTag)
                val previous = if (changing) layer.toImageBitmap() else null
                AppLanguages.set(activity, language)
                choice = AppLanguages.current(activity)
                cover = previous
            }
        }
    }
    Box {
        Box(Modifier.drawWithContent {
            layer.record { this@drawWithContent.drawContent() }
            drawLayer(layer)
        }) {
            CompositionLocalProvider(
                LocalConfiguration provides displayConfig,
                // Keep the activity context for terminal window and IME control. As in Compose,
                // observe configuration changes even when Android reuses the Resources object.
                LocalResources providesComputed {
                    LocalConfiguration.currentValue
                    localized
                },
                LocalLocaleStrings provides texts,
                LocalLanguageChoice provides choice,
                LocalLanguageSwitcher provides switch,
                content = content,
            )
        }
        // A captured frame must expire even if the platform sends no configuration change.
        cover?.let { image ->
            val alpha = remember(image) { Animatable(1f) }
            LaunchedEffect(image) {
                try {
                    alpha.animateTo(0f, tween(LANGUAGE_FADE_MS))
                } finally {
                    if (cover === image) cover = null
                }
            }
            Image(
                bitmap = image,
                contentDescription = null,
                modifier = Modifier.matchParentSize().graphicsLayer { this.alpha = alpha.value },
            )
        }
    }
}
