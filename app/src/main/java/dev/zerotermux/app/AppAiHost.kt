package dev.zerotermux.app

import android.content.Context
import dev.zerotermux.ai.data.AiKeyStore
import dev.zerotermux.ai.data.AiSettingsStore
import dev.zerotermux.ai.data.RealAi
import dev.zerotermux.plugins.data.PluginHosts
import dev.zerotermux.ssh.SshConnection
import dev.zerotermux.ssh.data.SshSessions
import dev.zerotermux.terminal.TerminalWorkspace
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Process-wide AI settings, client, and terminal workspace shared between the app UI
 * ([PrototypeViewModel]) and the MCP / remote-web backend ([AppMcpAiOps]) so settings
 * changes and per-session AI conversations stay unified across phone and browser.
 */
internal object AppAiHost {
    @Volatile
    private var keysInstance: AiKeyStore? = null

    @Volatile
    private var settingsInstance: AiSettingsStore? = null

    @Volatile
    private var clientInstance: RealAi? = null

    @Volatile
    private var workspaceInstance: TerminalWorkspace? = null

    private val workspaceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    fun keys(context: Context): AiKeyStore {
        val existing = keysInstance
        if (existing != null) return existing
        return synchronized(this) {
            keysInstance ?: AiKeyStore(
                context.applicationContext.getSharedPreferences("ai", Context.MODE_PRIVATE),
            ).also { keysInstance = it }
        }
    }

    fun settings(context: Context): AiSettingsStore {
        val existing = settingsInstance
        if (existing != null) return existing
        val app = context.applicationContext
        return synchronized(this) {
            settingsInstance ?: AiSettingsStore(
                app.getSharedPreferences("ai", Context.MODE_PRIVATE),
                keys(app),
            ).also { settingsInstance = it }
        }
    }

    fun client(context: Context): RealAi {
        val existing = clientInstance
        if (existing != null) return existing
        val app = context.applicationContext
        return synchronized(this) {
            clientInstance ?: RealAi(keys(app), settings(app).settings) { connection, limit ->
                settings(app).learnContextLength(connection, limit)
            }.also { clientInstance = it }
        }
    }

    fun workspace(context: Context): TerminalWorkspace {
        val existing = workspaceInstance
        if (existing != null) return existing
        val app = context.applicationContext
        return synchronized(this) {
            workspaceInstance ?: run {
                val aiStore = settings(app)
                val plugins = PluginHosts.store(app)
                val sshSessions = SshSessions.host(app)
                TerminalWorkspace(
                    workspaceScope,
                    screenTextEnabled = { aiStore.settings.value.ready },
                    cursorBlinkEnabled = { plugins.cursorBlink.value },
                    scrollbackLines = { plugins.scrollbackLines.value },
                    chatOps = client(app),
                ).also { ws ->
                    ws.linkAlive = { key ->
                        val session = sshSessions.records.value.find { it.id == key }
                        session == null || session.connection == SshConnection.Connected
                    }
                    workspaceInstance = ws
                }
            }
        }
    }
}
