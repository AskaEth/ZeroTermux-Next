package dev.zerotermux.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import dev.zerotermux.R
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine

/**
 * Tells the person about MCP commands waiting for their answer while the app is not on
 * screen: the notification opens the app, where the confirmation dialog asks. It goes away
 * once nothing is waiting or the app comes to the front, since the dialog asks there.
 */
internal object McpConfirmationNotifier {
    private const val CHANNEL_ID = "mcp_confirmations"
    private const val NOTIFICATION_ID = 3

    suspend fun run(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.mcp_confirm_channel),
                NotificationManager.IMPORTANCE_HIGH,
            ),
        )
        combine(AppMcpBackend.pendingConfirmations, AppForeground.visible) { pending, visible ->
            pending.firstOrNull()?.takeUnless { visible }
        }.collectLatest { request ->
            if (request == null) {
                manager.cancel(NOTIFICATION_ID)
                return@collectLatest
            }
            val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
            val open = launch?.let {
                PendingIntent.getActivity(
                    context, 2, it,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
            }
            manager.notify(
                NOTIFICATION_ID,
                Notification.Builder(context, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_terminal)
                    .setContentTitle(context.getString(R.string.mcp_confirm_title, request.serviceName))
                    .setContentText(request.command)
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .build(),
            )
        }
    }
}
