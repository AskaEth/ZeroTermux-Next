package dev.zerotermux.app

import android.content.Context
import dev.zerotermux.environment.data.EnvironmentListing
import dev.zerotermux.plugins.data.PluginHosts
import dev.zerotermux.remote.RemoteEventDomain
import dev.zerotermux.remote.RemoteEvents
import dev.zerotermux.ssh.data.SshSessions
import dev.zerotermux.terminal.data.RealSessions
import dev.zerotermux.environment.data.RuntimeProfiles
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.map

/**
 * The app's [RemoteEvents] feed for `GET /api/events`: the process-wide state flows the
 * interface already observes, each mapped to the invalidation domain the web page
 * refetches. The environment snapshot carries both environment and local-session state
 * (records, install progress, exit codes); the session hosts add process and SSH-session
 * churn the snapshot does not see. Domains without a reachable flow — settings, sync,
 * ssh hosts, ai — are simply never pushed; the page still refetches them after its own
 * tool calls.
 */
internal object AppRemoteEvents {
    fun create(context: Context): RemoteEvents {
        val app = context.applicationContext
        val environments = EnvironmentListing.backend(app)
        val sessions = RealSessions.host(app)
        val sshSessions = SshSessions.host(app)
        val plugins = PluginHosts.store(app)
        val profiles = RuntimeProfiles.store(app)
        val ai = AppAiHost.settings(app)
        return RemoteEvents {
            merge(
                environments.snapshot.map {
                    setOf(RemoteEventDomain.ENVIRONMENTS, RemoteEventDomain.SESSIONS)
                },
                sessions.changes.map { setOf(RemoteEventDomain.SESSIONS) },
                sshSessions.records.map { setOf(RemoteEventDomain.SESSIONS) },
                plugins.plugins.map { setOf(RemoteEventDomain.PLUGINS) },
                plugins.installed.map { setOf(RemoteEventDomain.PLUGINS) },
                profiles.profiles.map { setOf(RemoteEventDomain.PROFILES) },
                ai.settings.map { setOf(RemoteEventDomain.AI) },
            )
        }
    }
}
