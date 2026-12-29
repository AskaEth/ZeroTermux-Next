package dev.zerotermux.common

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay

/**
 * Copies text and remembers, for a moment, which item was copied so its own row or button can
 * say so in place. Only some systems confirm a copy themselves (HyperOS, for one, shows nothing),
 * so the page has to.
 */
internal class CopyConfirmation(private val context: Context) {
    /** The item copied last, until [COPY_CONFIRMATION_MS] has passed; null otherwise. */
    var copied by mutableStateOf<String?>(null)
        internal set
    internal var copyToken by mutableIntStateOf(0)
        private set

    fun copy(label: String, text: String, item: String = text, sensitive: Boolean = false) {
        val clip = ClipData.newPlainText(label, text)
        if (sensitive) {
            clip.description.extras = PersistableBundle().apply {
                putBoolean("android.content.extra.IS_SENSITIVE", true)
            }
        }
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        copied = item
        copyToken++
    }
}

@Composable
internal fun rememberCopyConfirmation(context: Context): CopyConfirmation {
    val confirmation = remember(context) { CopyConfirmation(context) }
    LaunchedEffect(confirmation.copied, confirmation.copyToken) {
        if (confirmation.copied != null) {
            delay(COPY_CONFIRMATION_MS)
            confirmation.copied = null
        }
    }
    return confirmation
}

/** How long a copied item says "Copied" before it reads as before. */
private const val COPY_CONFIRMATION_MS = 2_000L
