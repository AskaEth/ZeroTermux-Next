package dev.zerotermux.plugins.deps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Inter-plugin call permission: a script may call an operation on another plugin only
 * through a declared, version-satisfied dependency edge, and only for operations the
 * callee exports.
 */
class PluginCallAccessTest {

    private fun dep(id: String, minVersion: String = "1.0.0") = PluginDependency(id, minVersion)

    private fun callee(
        id: String = "dev.example.base",
        version: String = "2.0.0",
        operations: Set<String> = setOf("status"),
    ) = PluginDepNode(id, version) to operations

    private fun verdict(
        callerId: String = "dev.example.app",
        callerDependencies: List<PluginDependency> = listOf(dep("dev.example.base")),
        callee: Pair<PluginDepNode, Set<String>>? = callee(),
        operation: String = "status",
    ): PluginCallVerdict {
        val (node, operations) = callee ?: return pluginCallPermitted(
            callerId, callerDependencies, null, emptySet(), operation,
        )
        return pluginCallPermitted(callerId, callerDependencies, node, operations, operation)
    }

    @Test
    fun declaredDependencyAndExportedOperationIsAllowed() {
        assertEquals(PluginCallVerdict.Allowed, verdict())
        assertTrue(verdict().allowed)
    }

    @Test
    fun missingCalleeIsUnknownPlugin() {
        assertEquals(
            PluginCallVerdict.Denied(PluginCallDenyReason.UnknownPlugin),
            verdict(callee = null),
        )
    }

    @Test
    fun callWithoutDeclaredDependencyIsDenied() {
        assertEquals(
            PluginCallVerdict.Denied(PluginCallDenyReason.NotDeclared),
            verdict(callerDependencies = emptyList()),
        )
        // A dependency on a different plugin does not open this callee.
        assertEquals(
            PluginCallVerdict.Denied(PluginCallDenyReason.NotDeclared),
            verdict(callerDependencies = listOf(dep("dev.example.other"))),
        )
    }

    @Test
    fun pluginCannotCallItself() {
        assertEquals(
            PluginCallVerdict.Denied(PluginCallDenyReason.NotDeclared),
            verdict(
                callerId = "dev.example.base",
                callerDependencies = listOf(dep("dev.example.base")),
            ),
        )
    }

    @Test
    fun installedVersionBelowMinimumIsDenied() {
        assertEquals(
            PluginCallVerdict.Denied(PluginCallDenyReason.VersionTooLow),
            verdict(
                callerDependencies = listOf(dep("dev.example.base", minVersion = "3.0.0")),
            ),
        )
        // The minimum itself is inclusive.
        assertEquals(
            PluginCallVerdict.Allowed,
            verdict(callerDependencies = listOf(dep("dev.example.base", minVersion = "2.0.0"))),
        )
    }

    @Test
    fun operationTheCalleeDoesNotExportIsDenied() {
        assertEquals(
            PluginCallVerdict.Denied(PluginCallDenyReason.NotExported),
            verdict(operation = "delete-everything"),
        )
        assertEquals(
            PluginCallVerdict.Denied(PluginCallDenyReason.NotExported),
            verdict(callee = callee(operations = emptySet())),
        )
    }
}
