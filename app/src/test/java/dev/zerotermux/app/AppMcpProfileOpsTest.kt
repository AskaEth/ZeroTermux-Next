package dev.zerotermux.app

import dev.zerotermux.environment.ROOTFS_RUNTIMES
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.data.FakePreferences
import dev.zerotermux.environment.data.RuntimeProfileStore
import dev.zerotermux.environment.defaultProfileId
import dev.zerotermux.mcp.McpDirectoryBind
import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpRuntimeProfile
import dev.zerotermux.mcp.McpToolError
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppMcpProfileOpsTest {
    private val forgottenProfiles = mutableListOf<String>()
    private val store = RuntimeProfileStore(FakePreferences(emptyMap()))
    private val ops = AppMcpProfileOps(store, forgottenProfiles::add)

    private fun <T> ok(result: McpOpResult<T>): T =
        (result as? McpOpResult.Ok)?.value ?: error("expected Ok, got $result")

    private fun invalidDetail(result: McpOpResult<*>): String {
        val failed = (result as? McpOpResult.Failed)?.error as? McpToolError.Failed
            ?: error("expected Failed, got $result")
        assertEquals(McpFailReason.InvalidArgument, failed.reason)
        return failed.detail.orEmpty()
    }

    private fun sampleProfile(
        id: String = "custom-1",
        runtime: String = "chroot",
        name: String? = "Isolated",
        builtIn: Boolean = false,
        binds: List<McpDirectoryBind> = emptyList(),
        dns: List<String> = emptyList(),
        isolate: Boolean = false,
        memoryLimitMb: Int? = null,
        cpuLimitPercent: Int? = null,
        hostname: String? = null,
    ) = McpRuntimeProfile(
        id = id,
        runtime = runtime,
        name = name,
        builtIn = builtIn,
        sharedStorage = true,
        binds = binds,
        dns = dns,
        fakeRoot = true,
        isolate = isolate,
        memoryLimitMb = memoryLimitMb,
        cpuLimitPercent = cpuLimitPercent,
        hostname = hostname,
        readOnlyRoot = false,
    )

    @Test
    fun `list includes every rootfs runtime default profile`() = runBlocking {
        val profiles = ok(ops.list())

        assertEquals(ROOTFS_RUNTIMES.size, profiles.size)
        assertTrue(profiles.all { it.builtIn })
        assertTrue(profiles.all { it.name == null })
        assertEquals(
            setOf("proot", "chroot-ng", "chroot"),
            profiles.map { it.runtime }.toSet(),
        )
    }

    @Test
    fun `list reports phone storage unreadable only for runtimes that run as the app`() = runBlocking {
        val denied = ok(AppMcpProfileOps(store, storageGranted = { false }).list())
        assertEquals(
            mapOf("proot" to false, "chroot-ng" to false, "chroot" to true),
            denied.associate { it.runtime to it.sharedStorageReadable },
        )
        val granted = ok(AppMcpProfileOps(store, storageGranted = { true }).list())
        assertTrue(granted.all { it.sharedStorageReadable })
    }

    @Test
    fun `save creates custom profile with fresh id when blank`() = runBlocking {
        val returned = ok(
            ops.save(
                sampleProfile(
                    id = "",
                    runtime = "chroot",
                    name = "  Sandboxed  ",
                    binds = listOf(McpDirectoryBind("/sdcard/work", "/work", readOnly = true)),
                    dns = listOf("1.1.1.1", "2606:4700:4700::1111"),
                    isolate = true,
                    memoryLimitMb = 512,
                    cpuLimitPercent = 50,
                    hostname = "devbox",
                ),
            ),
        )

        val saved = ok(ops.list()).first { !it.builtIn }
        assertEquals(saved, returned)
        assertTrue(saved.id.isNotBlank())
        assertEquals("Sandboxed", saved.name)
        assertEquals(1, saved.binds.size)
        assertEquals("/work", saved.binds.single().guest)
        assertTrue(saved.binds.single().readOnly)
        assertEquals(listOf("1.1.1.1", "2606:4700:4700::1111"), saved.dns)
        assertEquals(512, saved.memoryLimitMb)
        assertEquals(50, saved.cpuLimitPercent)
        assertEquals("devbox", saved.hostname)
    }

    @Test
    fun `save edits built-in default profile and keeps name null`() = runBlocking {
        val defaultId = defaultProfileId(RuntimeKind.PRoot)
        ok(
            ops.save(
                sampleProfile(
                    id = defaultId,
                    runtime = "proot",
                    name = "Ignored",
                    builtIn = true,
                    dns = listOf("8.8.8.8"),
                ),
            ),
        )

        val updated = ok(ops.list()).first { it.id == defaultId }
        assertTrue(updated.builtIn)
        assertNull(updated.name)
        assertEquals(listOf("8.8.8.8"), updated.dns)
    }

    @Test
    fun `save drops hostname when isolate is false`() = runBlocking {
        ok(
            ops.save(
                sampleProfile(
                    id = "no-iso",
                    isolate = false,
                    hostname = "ignored-host",
                ),
            ),
        )

        val saved = ok(ops.list()).first { it.id == "no-iso" }
        assertFalse(saved.isolate)
        assertNull(saved.hostname)
    }

    @Test
    fun `save rejects invalid runtime, name, binds, dns and limits`() = runBlocking {
        assertTrue(invalidDetail(ops.save(sampleProfile(runtime = "termux"))).isNotEmpty())
        assertTrue(invalidDetail(ops.save(sampleProfile(name = "  "))).isNotEmpty())
        assertTrue(
            invalidDetail(
                ops.save(
                    sampleProfile(
                        id = defaultProfileId(RuntimeKind.PRoot),
                        runtime = "chroot",
                    ),
                ),
            ).isNotEmpty(),
        )
        assertTrue(
            invalidDetail(
                ops.save(sampleProfile(binds = listOf(McpDirectoryBind("", "/mnt", false)))),
            ).isNotEmpty(),
        )
        assertTrue(
            invalidDetail(
                ops.save(sampleProfile(binds = listOf(McpDirectoryBind("/sdcard", "/", false)))),
            ).isNotEmpty(),
        )
        assertTrue(invalidDetail(ops.save(sampleProfile(dns = listOf("not-an-ip")))).isNotEmpty())
        assertTrue(invalidDetail(ops.save(sampleProfile(memoryLimitMb = 0))).isNotEmpty())
        assertTrue(invalidDetail(ops.save(sampleProfile(cpuLimitPercent = 101))).isNotEmpty())
    }

    @Test
    fun `save updates built-in default profile even when builtIn flag is false`() = runBlocking {
        val defaultId = defaultProfileId(RuntimeKind.Chroot)
        ok(
            ops.save(
                sampleProfile(
                    id = defaultId,
                    runtime = "chroot",
                    name = "Custom Name",
                    builtIn = false,
                    isolate = true,
                    hostname = "my-chroot",
                ),
            ),
        )

        val updated = ok(ops.list()).first { it.id == defaultId }
        assertTrue(updated.builtIn)
        assertNull(updated.name)
        assertEquals("chroot", updated.runtime)
        assertTrue(updated.isolate)
        assertEquals("my-chroot", updated.hostname)
    }

    @Test
    fun `save rejects changing runtime of an existing custom profile`() = runBlocking {
        ok(ops.save(sampleProfile(id = "custom-keep-rt", runtime = "proot", name = "PRoot box")))

        val result = ops.save(sampleProfile(id = "custom-keep-rt", runtime = "chroot", name = "PRoot box"))
        assertTrue(invalidDetail(result).isNotEmpty())
    }

    @Test
    fun `save reports io failure when stored profiles are unreadable`() = runBlocking {
        val corruptedStore = RuntimeProfileStore(FakePreferences(mapOf("profiles" to "{not-json")))
        val corruptedOps = AppMcpProfileOps(corruptedStore)

        val result = corruptedOps.save(sampleProfile(id = "custom-1", runtime = "proot", name = "Test"))
        val failed = (result as? McpOpResult.Failed)?.error as? McpToolError.Failed
            ?: error("expected Failed, got $result")
        assertEquals(McpFailReason.Io, failed.reason)
    }

    @Test
    fun `delete removes custom profile and forgets its id`() = runBlocking {
        ok(ops.save(sampleProfile(id = "custom-del", runtime = "proot", name = "Disposable")))

        ok(ops.delete("custom-del"))

        assertFalse(ok(ops.list()).any { it.id == "custom-del" })
        assertEquals(listOf("custom-del"), forgottenProfiles)
    }

    @Test
    fun `delete rejects built-in default profiles with invalid argument`() = runBlocking {
        val result = ops.delete(defaultProfileId(RuntimeKind.PRoot))
        assertTrue(invalidDetail(result).isNotEmpty())
        assertTrue(forgottenProfiles.isEmpty())
    }

    @Test
    fun `delete returns not found for unknown profile id`() = runBlocking {
        val result = ops.delete("missing-profile")
        val error = (result as? McpOpResult.Failed)?.error
        assertEquals(McpToolError.NotFound("profile missing-profile"), error)
        assertTrue(forgottenProfiles.isEmpty())
    }

    @Test
    fun `delete reports io failure when stored profiles are unreadable`() = runBlocking {
        val corruptedStore = RuntimeProfileStore(FakePreferences(mapOf("profiles" to "{not-json")))
        val corruptedOps = AppMcpProfileOps(corruptedStore)

        val result = corruptedOps.delete("custom-1")
        val failed = (result as? McpOpResult.Failed)?.error as? McpToolError.Failed
            ?: error("expected Failed, got $result")
        assertEquals(McpFailReason.Io, failed.reason)
    }
}
