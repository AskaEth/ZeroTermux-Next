package dev.zerotermux.app

import android.content.Context
import dev.zerotermux.BuildConfig
import dev.zerotermux.R
import dev.zerotermux.mcp.McpCaller
import dev.zerotermux.mcp.McpHttpRequest
import dev.zerotermux.mcp.McpReply
import dev.zerotermux.mcp.data.McpRequestHandler
import dev.zerotermux.server.McpEndpointCall
import dev.zerotermux.server.McpEndpointEvent
import dev.zerotermux.server.McpEndpointHandler
import dev.zerotermux.server.McpEndpointReply
import kotlinx.coroutines.flow.map

/**
 * The production [McpEndpointHandler]: the server listener's authenticated call, mapped
 * one-to-one onto the protocol engine's [McpHttpRequest] and its [McpReply] mapped back
 * onto the server's reply shape. Authentication, path routing and the `Mcp-*` header
 * capture already happened in `server/data/McpHttpRoute`; everything from JSON-RPC
 * framing onwards is `mcp/data/McpRequestHandler`'s job.
 */
internal class AppMcpEndpointHandler(
    private val handler: McpRequestHandler,
) : McpEndpointHandler {

    override suspend fun handle(call: McpEndpointCall): McpEndpointReply {
        val reply = handler.handle(
            McpHttpRequest(
                caller = McpCaller(service = call.service, permission = call.permission),
                body = call.body,
                protocolVersionHeader = call.protocolVersionHeader,
                methodHeader = call.methodHeader,
                nameHeader = call.nameHeader,
            ),
        )
        return when (reply) {
            is McpReply.Json -> McpEndpointReply.Json(reply.status, reply.body)
            is McpReply.EventStream -> McpEndpointReply.EventStream(
                status = reply.status,
                events = reply.events.map { McpEndpointEvent(it.data) },
            )
            McpReply.Accepted -> McpEndpointReply.Accepted
        }
    }

    companion object {
        /** The one MCP endpoint handler of the process, over the app's [AppMcpBackend]. */
        fun create(context: Context): AppMcpEndpointHandler {
            val app = context.applicationContext
            return AppMcpEndpointHandler(
                McpRequestHandler(
                    backend = AppMcpBackend.create(app),
                    serverName = app.getString(R.string.app_name),
                    serverVersion = BuildConfig.VERSION_NAME,
                ),
            )
        }
    }
}
