package dev.zerotermux.plugins.deps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Runtime dependency health: which installed plugins count as enabled once declared
 * dependencies are checked, and which plugins an uninstall or disable would break.
 */
class PluginDependencyRuntimeTest {

    private fun dep(id: String, minVersion: String = "1.0.0") = PluginDependency(id, minVersion)

    private fun node(
        id: String,
        version: String = "1.0.0",
        runnable: Boolean = true,
        dependencies: List<PluginDependency> = emptyList(),
    ) = InstalledDepNode(id, version, dependencies, runnable)

    private fun reasons(issues: List<PluginDependencyIssue>) = issues.map { it.reason }

    @Test
    fun missingDependencyMarksPluginInactive() {
        val report = evaluatePluginDependencies(listOf(node("a", dependencies = listOf(dep("b")))))
        assertFalse("a" in report.active)
        assertEquals(
            listOf(PluginDependencyIssue(dep("b"), RuntimeDependencyReason.NotInstalled)),
            report.issues["a"],
        )
    }

    @Test
    fun tooOldDependencyMarksPluginInactive() {
        val report = evaluatePluginDependencies(
            listOf(
                node("a", dependencies = listOf(dep("b", "2.0.0"))),
                node("b", version = "1.0.0"),
            ),
        )
        assertEquals(setOf("b"), report.active)
        assertEquals(
            listOf(PluginDependencyIssue(dep("b", "2.0.0"), RuntimeDependencyReason.VersionTooLow)),
            report.issues["a"],
        )
    }

    @Test
    fun satisfiedChainKeepsEveryPluginActive() {
        val report = evaluatePluginDependencies(
            listOf(
                node("a", dependencies = listOf(dep("b"))),
                node("b", dependencies = listOf(dep("c"))),
                node("c"),
            ),
        )
        assertEquals(setOf("a", "b", "c"), report.active)
        assertTrue(report.issues.isEmpty())
    }

    @Test
    fun missingDependencyCascadesDownTheChain() {
        // a -> b -> c, and c is not installed: b fails on c, then a fails on the now-inactive b.
        val report = evaluatePluginDependencies(
            listOf(
                node("a", dependencies = listOf(dep("b"))),
                node("b", dependencies = listOf(dep("c"))),
            ),
        )
        assertTrue(report.active.isEmpty())
        assertEquals(
            listOf(PluginDependencyIssue(dep("c"), RuntimeDependencyReason.NotInstalled)),
            report.issues["b"],
        )
        assertEquals(
            listOf(PluginDependencyIssue(dep("b"), RuntimeDependencyReason.DependencyInactive)),
            report.issues["a"],
        )
    }

    @Test
    fun userDisabledDependencyCascadesAsInactive() {
        val report = evaluatePluginDependencies(
            listOf(
                node("a", dependencies = listOf(dep("b"))),
                node("b", runnable = false),
            ),
        )
        assertTrue(report.active.isEmpty())
        assertEquals(
            listOf(PluginDependencyIssue(dep("b"), RuntimeDependencyReason.DependencyInactive)),
            report.issues["a"],
        )
    }

    @Test
    fun mutualCycleWithSatisfiedVersionsStaysActive() {
        // Sideloaded or legacy packages can carry a cycle the installer would reject;
        // when every edge is version-satisfied the set is self-consistent and stays active.
        val report = evaluatePluginDependencies(
            listOf(
                node("a", dependencies = listOf(dep("b"))),
                node("b", dependencies = listOf(dep("a"))),
            ),
        )
        assertEquals(setOf("a", "b"), report.active)
        assertTrue(report.issues.isEmpty())
    }

    @Test
    fun nonRunnablePluginStillReportsItsUnmetDependencies() {
        // A disabled plugin's broken dependencies are still facts worth showing.
        val report = evaluatePluginDependencies(
            listOf(
                node("a", runnable = false, dependencies = listOf(dep("ghost"))),
            ),
        )
        assertTrue(report.active.isEmpty())
        assertEquals(
            listOf(PluginDependencyIssue(dep("ghost"), RuntimeDependencyReason.NotInstalled)),
            report.issues["a"],
        )
    }

    @Test
    fun minimumVersionBoundaryIsInclusive() {
        val report = evaluatePluginDependencies(
            listOf(
                node("a", dependencies = listOf(dep("b", "1.0.0"))),
                node("b", version = "1.0.0"),
            ),
        )
        assertEquals(setOf("a", "b"), report.active)
    }

    @Test
    fun prereleaseBelowReleaseDoesNotSatisfy() {
        val report = evaluatePluginDependencies(
            listOf(
                node("a", dependencies = listOf(dep("b", "2.0.0"))),
                node("b", version = "2.0.0-rc.1"),
            ),
        )
        assertEquals(setOf("b"), report.active)
        assertEquals(
            listOf(RuntimeDependencyReason.VersionTooLow),
            reasons(report.issues.getValue("a")),
        )
    }

    @Test
    fun uninstallListsDirectDependents() {
        val installed = listOf(
            node("a", dependencies = listOf(dep("b"))),
            node("c", dependencies = listOf(dep("b"))),
            node("b"),
            node("d"),
        )
        val affected = pluginsAffectedByUninstall(installed, "b")
        assertEquals(listOf("a", "c"), affected.map { it.pluginId })
        affected.forEach {
            assertEquals(
                listOf(PluginDependencyIssue(dep("b"), RuntimeDependencyReason.NotInstalled)),
                it.issues,
            )
        }
    }

    @Test
    fun uninstallCascadesToTransitiveDependents() {
        // a -> b -> c; removing c breaks b, which in turn breaks a.
        val installed = listOf(
            node("a", dependencies = listOf(dep("b"))),
            node("b", dependencies = listOf(dep("c"))),
            node("c"),
        )
        val affected = pluginsAffectedByUninstall(installed, "c")
        assertEquals(listOf("a", "b"), affected.map { it.pluginId })
        assertEquals(
            listOf(PluginDependencyIssue(dep("c"), RuntimeDependencyReason.NotInstalled)),
            affected.first { it.pluginId == "b" }.issues,
        )
        assertEquals(
            listOf(PluginDependencyIssue(dep("b"), RuntimeDependencyReason.DependencyInactive)),
            affected.first { it.pluginId == "a" }.issues,
        )
    }

    @Test
    fun disableReportsInactiveRatherThanMissing() {
        val installed = listOf(
            node("a", dependencies = listOf(dep("b"))),
            node("b"),
        )
        val affected = pluginsAffectedByDisable(installed, "b")
        assertEquals(listOf("a"), affected.map { it.pluginId })
        assertEquals(
            listOf(PluginDependencyIssue(dep("b"), RuntimeDependencyReason.DependencyInactive)),
            affected.single().issues,
        )
    }

    @Test
    fun alreadyBrokenDependentsAreNotListedAgain() {
        // b is already dependency-blocked (c missing), so a already fails on it:
        // removing b changes a's reason but not its broken state — nothing newly fails.
        val installed = listOf(
            node("a", dependencies = listOf(dep("b"))),
            node("b", dependencies = listOf(dep("c"))),
        )
        assertTrue(pluginsAffectedByUninstall(installed, "b").isEmpty())
    }

    @Test
    fun disablingAnAlreadyDisabledPluginAffectsNothing() {
        val installed = listOf(
            node("a", dependencies = listOf(dep("b"))),
            node("b", runnable = false),
        )
        assertTrue(pluginsAffectedByDisable(installed, "b").isEmpty())
    }

    @Test
    fun uninstallOfUnknownPluginAffectsNothing() {
        val installed = listOf(node("a", dependencies = listOf(dep("b"))), node("b"))
        assertTrue(pluginsAffectedByUninstall(installed, "ghost").isEmpty())
    }

    @Test
    fun nonRunnableDependentIsNotListedAsAffected() {
        // a is already off by the user's choice; its dependency breaking changes nothing visible.
        val installed = listOf(
            node("a", runnable = false, dependencies = listOf(dep("b"))),
            node("b"),
        )
        assertTrue(pluginsAffectedByUninstall(installed, "b").isEmpty())
    }

    @Test
    fun disablingThePluginItselfIsNeverListed() {
        // Edge case: a depends on b and b on a would be a cycle; here simply ensure the
        // target never appears in its own impact list even if it gains an issue.
        val installed = listOf(
            node("a", dependencies = listOf(dep("b"))),
            node("b", dependencies = listOf(dep("a"))),
        )
        // The pair is self-consistent today; disabling a makes b fail, and b's failure
        // would make a fail too — but a is the target, so only b is listed.
        val affected = pluginsAffectedByDisable(installed, "a")
        assertEquals(listOf("b"), affected.map { it.pluginId })
    }
}
