package dev.zerotermux.app

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentFailure
import dev.zerotermux.environment.EnvironmentSnapshot
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.PluginRuntimeRef
import dev.zerotermux.environment.RootfsInstall
import dev.zerotermux.environment.RootfsSource
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.environment.data.EnvironmentBackend
import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpToolError
import dev.zerotermux.plugins.PluginServices
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The app-side MCP environment mapping: list and details read the backend snapshot verbatim. */
class AppMcpEnvironmentOpsTest {

    private val rootfs = RootfsSource(
        itemId = "debian-trixie",
        url = "debian.tar.zst",
        sha256 = "abc",
        size = 100,
        chunkSize = null,
        chunkSha256 = emptyList(),
        format = "rootfs-tar",
        compression = "zst",
        distribution = "debian",
        release = "trixie",
        installedSize = 200,
    )

    private val environment = LinuxEnvironment(
        id = 7,
        distribution = Distribution.Debian,
        runtime = RuntimeKind.ChrootNg,
        storage = "1.2 GB",
        status = EnvironmentStatus.Running,
        customName = "work",
        startedAt = 111L,
        lastUsedAt = 222L,
        declaredRuntimes = setOf(RuntimeKind.Chroot, RuntimeKind.PRoot),
        profileId = "dev",
        rootfs = rootfs,
        install = RootfsInstall.Installing(RootfsInstall.Phase.Download),
        failure = EnvironmentFailure.Install.Download,
    )

    private val backend = FakeBackend(
        EnvironmentSnapshot(
            environments = listOf(environment),
            terminals = listOf(
                TerminalSession(
                    id = 42,
                    environmentId = 7,
                    number = 2,
                    directory = "~",
                    lastCommand = "ls",
                    lastActiveAt = 333L,
                    runningProgram = "htop",
                    title = "build",
                ),
            ),
        ),
    )

    private val ops = AppMcpEnvironmentOps(backend) { it.name }

    @Test
    fun listMapsTheSharedEnvironmentSnapshot() = runBlocking {
        val result = ops.list()
        val list = (result as McpOpResult.Ok).value
        assertEquals(1, list.size)
        val item = list.single()
        assertEquals(7L, item.id)
        assertEquals("work", item.name)
        assertEquals("debian", item.distribution)
        assertEquals("chroot-ng", item.runtime)
        assertEquals("running", item.status)
        assertEquals("debian-trixie", item.rootfsItemId)
        assertEquals("installing", item.install)
        assertEquals("install_download", item.failure)
        assertEquals(222L, item.lastUsedAt)
        assertEquals(1, item.sessionCount)
    }

    @Test
    fun detailsAddsShellsDeclaredRuntimesAndSessions() = runBlocking {
        val result = ops.details(7)
        val details = (result as McpOpResult.Ok).value
        assertEquals(listOf("proot", "chroot"), details.declaredRuntimes)
        assertEquals("/bin/sh", details.loginShell)
        assertEquals(listOf("/bin/sh", "/bin/bash"), details.availableShells)
        assertTrue(details.exportable)
        assertEquals(111L, details.startedAt)
        val session = details.sessions.single()
        assertEquals("42", session.id)
        assertEquals(2, session.number)
        assertEquals("build", session.title)
        assertEquals("htop", session.runningProgram)
    }

    @Test
    fun detailsUnknownEnvironmentIsNotFound() = runBlocking {
        val result = ops.details(99)
        val error = (result as McpOpResult.Failed).error
        assertEquals(McpToolError.NotFound("environment 99"), error)
    }

    @Test
    fun notYetImplementedOperationsKeepTheUnsupportedAnswer() = runBlocking {
        val result = ops.catalog()
        val error = (result as McpOpResult.Failed).error
        assertTrue(error is McpToolError.Failed)
        assertEquals(McpFailReason.Unsupported, (error as McpToolError.Failed).reason)
    }

    private class FakeBackend(
        snapshot: EnvironmentSnapshot,
    ) : EnvironmentBackend {
        override val snapshot: StateFlow<EnvironmentSnapshot> = MutableStateFlow(snapshot)
        override val pluginServices: PluginServices? get() = null
        override suspend fun start(id: Long) = Unit
        override fun stop(id: Long) = Unit
        override fun repair(id: Long) = Unit
        override fun openSession(id: Long): Long? = null
        override fun newSession(id: Long, title: String?): Long? = null
        override fun closeSession(sessionId: Long) = Unit
        override fun touchSession(sessionId: Long) = Unit
        override suspend fun sessionRunningProgram(sessionId: Long): String? = null
        override fun createEnvironment(
            distribution: Distribution,
            name: String,
            runtime: RuntimeKind,
            declaredRuntimes: Set<RuntimeKind>?,
            profileId: String?,
            rootfs: RootfsSource?,
            pluginRuntime: PluginRuntimeRef?,
        ): Long = 0
        override fun addTermuxEnvironment(): Long = 0
        override fun cloneEnvironment(source: LinuxEnvironment, name: String): Long? = null
        override fun rename(id: Long, name: String) = Unit
        override fun setRuntime(id: Long, runtime: RuntimeKind): Boolean = false
        override fun setProfile(id: Long, profileId: String?) = Unit
        override fun forgetProfile(profileId: String) = Unit
        override suspend fun delete(id: Long): Boolean = false
        override suspend fun deleteAll(ids: Set<Long>): Boolean = false
        override suspend fun cancelInstall(id: Long) = Unit
        override fun install(id: Long) = Unit
        override fun resumeInstalls() = Unit
        override suspend fun availableShells(id: Long): List<String>? = listOf("/bin/sh", "/bin/bash")
        override suspend fun loginShell(id: Long): String? = "/bin/sh"
        override suspend fun setLoginShell(id: Long, shell: String): Boolean = false
    }
}
