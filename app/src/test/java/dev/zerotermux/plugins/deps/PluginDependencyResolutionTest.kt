package dev.zerotermux.plugins.deps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Install- and update-time dependency resolution: which plugins come along in
 * dependency order and which declared edges cannot be satisfied, with the reason each
 * failure carries.
 */
class PluginDependencyResolutionTest {

    private fun dep(id: String, minVersion: String = "1.0.0") = PluginDependency(id, minVersion)

    private fun node(
        id: String,
        version: String = "1.0.0",
        dependencies: List<PluginDependency> = emptyList(),
    ) = PluginDepNode(id, version, dependencies)

    private fun resolve(
        target: PluginDepNode,
        installed: List<PluginDepNode> = emptyList(),
        catalog: List<PluginDepNode> = emptyList(),
    ) = resolvePluginDependencies(target, installed, catalog)

    private fun PluginDependencyResolution.installOrder() = installs.map { it.id }

    @Test
    fun singleLevelDependencyInstallsFirst() {
        val result = resolve(
            target = node("dev.example.a", dependencies = listOf(dep("dev.example.b"))),
            catalog = listOf(node("dev.example.b", version = "1.2.0")),
        )
        assertTrue(result.satisfied)
        assertEquals(listOf("dev.example.b", "dev.example.a"), result.installOrder())
        assertEquals("1.2.0", result.installs[0].version)
    }

    @Test
    fun multiLevelChainOrdersEveryDependencyFirst() {
        val result = resolve(
            target = node("a", dependencies = listOf(dep("b"))),
            catalog = listOf(
                node("b", dependencies = listOf(dep("c"))),
                node("c", dependencies = listOf(dep("d"))),
                node("d"),
            ),
        )
        assertTrue(result.satisfied)
        assertEquals(listOf("d", "c", "b", "a"), result.installOrder())
    }

    @Test
    fun diamondDependencyInstallsSharedDependencyOnce() {
        val result = resolve(
            target = node("a", dependencies = listOf(dep("b"), dep("c"))),
            catalog = listOf(
                node("b", dependencies = listOf(dep("d"))),
                node("c", dependencies = listOf(dep("d"))),
                node("d"),
            ),
        )
        assertTrue(result.satisfied)
        assertEquals(listOf("d", "b", "c", "a"), result.installOrder())
    }

    @Test
    fun circularDependencyIsReportedWithItsCycle() {
        val result = resolve(
            target = node("a", dependencies = listOf(dep("b"))),
            catalog = listOf(node("b", dependencies = listOf(dep("a")))),
        )
        assertFalse(result.satisfied)
        assertEquals(1, result.unmet.size)
        val unmet = result.unmet.single()
        assertEquals("b", unmet.pluginId)
        assertEquals("a", unmet.dependency.pluginId)
        val reason = unmet.reason as UnmetDependencyReason.Circular
        assertEquals(listOf("a", "b", "a"), reason.cycle)
    }

    @Test
    fun selfDependencyIsACycleOfOne() {
        val result = resolve(target = node("a", dependencies = listOf(dep("a"))))
        assertFalse(result.satisfied)
        val reason = result.unmet.single().reason as UnmetDependencyReason.Circular
        assertEquals(listOf("a", "a"), reason.cycle)
    }

    @Test
    fun threeNodeCycleReportsTheClosingEdge() {
        // a -> b -> c -> b: the edge c -> b closes the loop.
        val result = resolve(
            target = node("a", dependencies = listOf(dep("b"))),
            catalog = listOf(
                node("b", dependencies = listOf(dep("c"))),
                node("c", dependencies = listOf(dep("b"))),
            ),
        )
        assertFalse(result.satisfied)
        val unmet = result.unmet.single()
        assertEquals("c", unmet.pluginId)
        val reason = unmet.reason as UnmetDependencyReason.Circular
        assertEquals(listOf("b", "c", "b"), reason.cycle)
    }

    @Test
    fun catalogVersionBelowMinimumIsVersionTooLow() {
        val result = resolve(
            target = node("a", dependencies = listOf(dep("b", minVersion = "2.0.0"))),
            catalog = listOf(node("b", version = "1.5.0")),
        )
        assertFalse(result.satisfied)
        val unmet = result.unmet.single()
        assertEquals("b", unmet.dependency.pluginId)
        val reason = unmet.reason as UnmetDependencyReason.VersionTooLow
        assertEquals("1.5.0", reason.availableVersion)
        // Only the target itself remains in the plan; the failing dep was never selected.
        assertEquals(listOf("a"), result.installOrder())
    }

    @Test
    fun bestKnownVersionWinsWhenInstalledIsNewerThanCatalog() {
        val result = resolve(
            target = node("a", dependencies = listOf(dep("b", minVersion = "2.0.0"))),
            installed = listOf(node("b", version = "1.8.0")),
            catalog = listOf(node("b", version = "1.5.0")),
        )
        val reason = result.unmet.single().reason as UnmetDependencyReason.VersionTooLow
        assertEquals("1.8.0", reason.availableVersion)
    }

    @Test
    fun installedVersionMeetingMinimumIsLeftAlone() {
        val result = resolve(
            target = node("a", dependencies = listOf(dep("b", minVersion = "1.5.0"))),
            installed = listOf(node("b", version = "2.0.0")),
            // The manifest offers newer, but the installed copy already satisfies: no update is pulled in.
            catalog = listOf(node("b", version = "3.0.0")),
        )
        assertTrue(result.satisfied)
        assertEquals(listOf("a"), result.installOrder())
    }

    @Test
    fun installedVersionBelowMinimumIsUpdatedFromCatalog() {
        val result = resolve(
            target = node("a", dependencies = listOf(dep("b", minVersion = "1.5.0"))),
            installed = listOf(node("b", version = "1.0.0")),
            catalog = listOf(node("b", version = "2.0.0")),
        )
        assertTrue(result.satisfied)
        assertEquals(listOf("b", "a"), result.installOrder())
        assertEquals("2.0.0", result.installs[0].version)
    }

    @Test
    fun dependencyMissingEverywhereIsNotFound() {
        val result = resolve(
            target = node("a", dependencies = listOf(dep("ghost"))),
        )
        assertFalse(result.satisfied)
        val unmet = result.unmet.single()
        assertEquals(UnmetDependencyReason.NotFound, unmet.reason)
    }

    @Test
    fun installedButNotInCatalogCannotBeUpdated() {
        // Sideloaded plugin too old, and the manifest has no entry to update it from.
        val result = resolve(
            target = node("a", dependencies = listOf(dep("b", minVersion = "2.0.0"))),
            installed = listOf(node("b", version = "1.0.0")),
        )
        assertFalse(result.satisfied)
        val reason = result.unmet.single().reason as UnmetDependencyReason.NotInCatalog
        assertEquals("1.0.0", reason.installedVersion)
    }

    @Test
    fun notInstalledAndCatalogTooOldIsVersionTooLow() {
        val result = resolve(
            target = node("a", dependencies = listOf(dep("b", minVersion = "2.0.0"))),
            catalog = listOf(node("b", version = "0.9.0")),
        )
        val reason = result.unmet.single().reason as UnmetDependencyReason.VersionTooLow
        assertEquals("0.9.0", reason.availableVersion)
    }

    @Test
    fun stricterEdgeLaterPromotesAnAlreadySatisfiedDependency() {
        // a needs d >= 1.0 (installed 1.5 satisfies) and e >= 2.0; e's own manifest needs d >= 2.0,
        // which pulls d's catalog update into the same transaction.
        val result = resolve(
            target = node("a", dependencies = listOf(dep("d", "1.0.0"), dep("e", "2.0.0"))),
            installed = listOf(node("d", version = "1.5.0")),
            catalog = listOf(
                node("d", version = "2.0.0"),
                node("e", version = "2.0.0", dependencies = listOf(dep("d", "2.0.0"))),
            ),
        )
        assertTrue(result.satisfied)
        assertEquals(listOf("d", "e", "a"), result.installOrder())
        assertEquals("2.0.0", result.installs[0].version)
    }

    @Test
    fun stricterEdgeOnResolvedDependencyIsVersionTooLow() {
        // a pulls in b and c; b needs d >= 1.0 (catalog d 1.5 is selected and resolved),
        // then c needs d >= 2.0 — the already-chosen d cannot satisfy both.
        val result = resolve(
            target = node("a", dependencies = listOf(dep("b"), dep("c"))),
            catalog = listOf(
                node("b", dependencies = listOf(dep("d", "1.0.0"))),
                node("c", dependencies = listOf(dep("d", "2.0.0"))),
                node("d", version = "1.5.0"),
            ),
        )
        assertFalse(result.satisfied)
        val unmet = result.unmet.single()
        assertEquals("c", unmet.pluginId)
        assertEquals("d", unmet.dependency.pluginId)
        val reason = unmet.reason as UnmetDependencyReason.VersionTooLow
        assertEquals("1.5.0", reason.availableVersion)
        // The resolvable part still lists d, b, c and a; the unmet edge blocks the install.
        assertEquals(listOf("d", "b", "c", "a"), result.installOrder())
    }

    @Test
    fun resolvablePlanSurvivesAlongsideUnmetDependencies() {
        val result = resolve(
            target = node("a", dependencies = listOf(dep("b"), dep("ghost"))),
            catalog = listOf(node("b")),
        )
        assertFalse(result.satisfied)
        assertEquals(listOf("b", "a"), result.installOrder())
        assertEquals(UnmetDependencyReason.NotFound, result.unmet.single().reason)
    }

    @Test
    fun pluginWithoutDependenciesResolvesToItself() {
        val result = resolve(target = node("a", version = "1.0.0"))
        assertTrue(result.satisfied)
        assertEquals(listOf("a"), result.installOrder())
    }
}
