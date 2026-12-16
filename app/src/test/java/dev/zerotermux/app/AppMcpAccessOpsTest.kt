package dev.zerotermux.app

import dev.zerotermux.access.AccessPermission
import dev.zerotermux.access.BuiltInAccessTemplate
import dev.zerotermux.access.CertificateMetadata
import dev.zerotermux.access.ServicePermission
import dev.zerotermux.access.UserAccessTemplate
import dev.zerotermux.access.data.AccessSealer
import dev.zerotermux.access.data.AccessTemplateStore
import dev.zerotermux.access.data.McpServiceStore
import dev.zerotermux.access.data.RemoteAccessStore
import dev.zerotermux.mcp.McpAccessPermission
import dev.zerotermux.mcp.McpAccessTemplate
import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpServicePermission
import dev.zerotermux.mcp.McpToolError
import dev.zerotermux.ssh.data.KeyValueStorage
import dev.zerotermux.ssh.data.PrivateKeySealer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppMcpAccessOpsTest {

    private class MemoryStorage(initial: Map<String, String> = emptyMap()) : KeyValueStorage {
        val values = initial.toMutableMap()
        override fun getString(key: String): String? = values[key]
        override fun putString(key: String, value: String) {
            values[key] = value
        }
        override fun remove(key: String) {
            values.remove(key)
        }
    }

    private class ReversingSealer : PrivateKeySealer {
        override fun seal(plain: ByteArray): ByteArray = plain.reversedArray()
        override fun open(sealed: ByteArray): ByteArray = sealed.reversedArray()
    }

    private fun createOps(
        templateStorage: KeyValueStorage = MemoryStorage(),
        mcpStorage: KeyValueStorage = MemoryStorage(),
        remoteStorage: KeyValueStorage = MemoryStorage(),
    ): Triple<AppMcpAccessOps, McpServiceStore, RemoteAccessStore> {
        val templateStore = AccessTemplateStore(templateStorage)
        val mcpStore = McpServiceStore(mcpStorage, AccessSealer(ReversingSealer()))
        val remoteStore = RemoteAccessStore(remoteStorage, AccessSealer(ReversingSealer()))
        return Triple(AppMcpAccessOps(templateStore, mcpStore, remoteStore), mcpStore, remoteStore)
    }

    private fun <T> ok(result: McpOpResult<T>): T =
        (result as? McpOpResult.Ok)?.value ?: error("expected Ok, got $result")

    private fun failedReason(result: McpOpResult<*>): McpFailReason {
        val err = (result as? McpOpResult.Failed)?.error as? McpToolError.Failed
            ?: error("expected Failed, got $result")
        return err.reason
    }

    @Test
    fun `listTemplates includes built-in and user templates`() = runBlocking {
        val (ops, _, _) = createOps()
        val templates = ok(ops.listTemplates())

        assertEquals(BuiltInAccessTemplate.entries.size, templates.size)
        assertTrue(templates.all { it.builtin })
        assertTrue(templates.all { it.name == null })
    }

    @Test
    fun `saveTemplate creates and updates user template while rejecting built-in and fullAccess`() = runBlocking {
        val (ops, _, _) = createOps()
        val saved = ok(
            ops.saveTemplate(
                McpAccessTemplate(
                    id = "",
                    builtin = false,
                    name = "  Team view  ",
                    permission = McpAccessPermission(
                        fullAccess = false,
                        zones = mapOf("environments" to "readonly", "sessions" to "operate"),
                        environments = listOf(1L, 2L),
                        sshHosts = null,
                        approval = "read-only",
                    ),
                ),
            ),
        )
        assertTrue(saved.id.isNotBlank())
        assertFalse(saved.builtin)
        assertEquals("Team view", saved.name)
        assertEquals(listOf(1L, 2L), saved.permission.environments)
        assertNull(saved.permission.sshHosts)

        val builtInReject = ops.saveTemplate(
            McpAccessTemplate(
                id = BuiltInAccessTemplate.ReadOnly.id,
                builtin = false,
                name = "Hack",
                permission = McpAccessPermission(),
            ),
        )
        assertEquals(McpFailReason.InvalidArgument, failedReason(builtInReject))

        val fullAccessReject = ops.saveTemplate(
            McpAccessTemplate(
                id = "custom-full",
                builtin = false,
                name = "Full",
                permission = McpAccessPermission(fullAccess = true),
            ),
        )
        assertEquals(McpToolError.PermissionDenied, (fullAccessReject as McpOpResult.Failed).error)
    }

    @Test
    fun `deleteTemplate removes user template and rejects built-in or missing`() = runBlocking {
        val (ops, _, _) = createOps()
        val saved = ok(
            ops.saveTemplate(
                McpAccessTemplate(
                    id = "tpl-1",
                    builtin = false,
                    name = "Temp",
                    permission = McpAccessPermission(),
                ),
            ),
        )
        ok(ops.deleteTemplate(saved.id))
        assertTrue(ok(ops.listTemplates()).none { it.id == saved.id })

        val missing = ops.deleteTemplate("non-existent")
        assertEquals(McpToolError.NotFound("template"), (missing as McpOpResult.Failed).error)

        val builtIn = ops.deleteTemplate(BuiltInAccessTemplate.Everyday.id)
        assertEquals(McpFailReason.InvalidArgument, failedReason(builtIn))
    }

    @Test
    fun `listServices omits tokens and reports tokenStatus`() = runBlocking {
        val (ops, mcpStore, _) = createOps()
        val service = mcpStore.addService("Claude", ServicePermission.TemplateRef(BuiltInAccessTemplate.ReadOnly.id))

        val listed = ok(ops.listServices())
        assertEquals(1, listed.size)
        assertEquals(service.id, listed.single().id)
        assertEquals("set", listed.single().tokenStatus)
        assertEquals(
            McpServicePermission.TemplateRef(BuiltInAccessTemplate.ReadOnly.id, null),
            listed.single().permission,
        )
    }

    @Test
    fun `updateServicePermission updates template and rejects full access`() = runBlocking {
        val (ops, mcpStore, _) = createOps()
        val service = mcpStore.addService("Claude", ServicePermission.TemplateRef(BuiltInAccessTemplate.ReadOnly.id))

        ok(
            ops.updateServicePermission(
                service.id,
                McpServicePermission.TemplateRef(BuiltInAccessTemplate.Everyday.id),
            ),
        )
        assertEquals(
            ServicePermission.TemplateRef(BuiltInAccessTemplate.Everyday.id),
            mcpStore.service(service.id)?.permission,
        )

        val fullTemplate = ops.updateServicePermission(
            service.id,
            McpServicePermission.TemplateRef(BuiltInAccessTemplate.FullAccess.id),
        )
        assertEquals(McpToolError.PermissionDenied, (fullTemplate as McpOpResult.Failed).error)

        val fullCustom = ops.updateServicePermission(
            service.id,
            McpServicePermission.Custom(McpAccessPermission(fullAccess = true)),
        )
        assertEquals(McpToolError.PermissionDenied, (fullCustom as McpOpResult.Failed).error)
        assertEquals(
            ServicePermission.TemplateRef(BuiltInAccessTemplate.Everyday.id),
            mcpStore.service(service.id)?.permission,
        )
    }

    @Test
    fun `accessInfo returns config, certificate metadata and paired browsers`() = runBlocking {
        val (ops, _, remoteStore) = createOps()
        remoteStore.setEnabled(true)
        remoteStore.setPort(9443)
        remoteStore.setGeneratedCertificate(
            metadata = CertificateMetadata(
                fingerprint = "SHA-256:AABB",
                subject = "CN=ZeroTermux",
                issuer = "CN=ZeroTermux",
                notBefore = 1000L,
                notAfter = 2000L,
            ),
            data = "Y2VydA==",
            privateKey = byteArrayOf(1, 2, 3),
        )
        remoteStore.addPairedBrowser("Chrome", "digest-secret")

        val info = ok(ops.accessInfo())
        assertTrue(info.enabled)
        assertEquals(9443, info.port)
        assertEquals("generated", info.certificateSource)
        assertEquals("SHA-256:AABB", info.certificate?.fingerprint)
        assertEquals(1, info.pairedBrowsers.size)
        assertEquals("Chrome", info.pairedBrowsers.single().name)
    }

    private fun corruptStorage(populate: (KeyValueStorage) -> Unit): MemoryStorage {
        val storage = MemoryStorage()
        populate(storage)
        val keys = storage.values.keys.toList()
        check(keys.isNotEmpty()) { "expected store to write at least one key" }
        return MemoryStorage(keys.associateWith { "{not-json" })
    }

    @Test
    fun `damaged stores fail with Io instead of returning empty`() = runBlocking {
        val sealer = AccessSealer(ReversingSealer())
        val (ops, _, _) = createOps(
            templateStorage = corruptStorage { storage ->
                AccessTemplateStore(storage).save(
                    UserAccessTemplate("tpl-1", "Temp", AccessPermission()),
                )
            },
            mcpStorage = corruptStorage { storage ->
                McpServiceStore(storage, sealer).addService(
                    "Claude",
                    ServicePermission.TemplateRef(BuiltInAccessTemplate.ReadOnly.id),
                )
            },
            remoteStorage = corruptStorage { storage ->
                RemoteAccessStore(storage, sealer).setEnabled(true)
            },
        )

        assertEquals(McpFailReason.Io, failedReason(ops.listTemplates()))
        assertEquals(McpFailReason.Io, failedReason(ops.listServices()))
        assertEquals(McpFailReason.Io, failedReason(ops.accessInfo()))
    }
}
