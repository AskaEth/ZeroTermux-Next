package dev.zerotermux.remote

import kotlinx.coroutines.flow.Flow

/**
 * The invalidation domains `GET /api/events` can name in its `domains` array — the wire
 * contract doc/remote-access.md documents. The page refetches each listed domain; a
 * domain the caller's permission does not cover simply has nothing new to show.
 */
internal object RemoteEventDomain {
    const val ENVIRONMENTS = "environments"
    const val SESSIONS = "sessions"
    const val PLUGINS = "plugins"
    const val SETTINGS = "settings"
    const val SYNC = "sync"
    const val PROFILES = "profiles"
    const val SSH = "ssh"
    const val AI = "ai"
    const val ACCESS = "access"
    const val ALL = "all"
}

/**
 * The state-change feed behind `GET /api/events`: each emission is the set of domains
 * whose data changed, serialized as one SSE `invalidate` message. Emissions can arrive
 * in bursts — the route conflates to the latest pending set — and a completed flow ends
 * the stream, after which the page's EventSource reconnects.
 */
internal fun interface RemoteEvents {
    fun invalidations(): Flow<Set<String>>
}
