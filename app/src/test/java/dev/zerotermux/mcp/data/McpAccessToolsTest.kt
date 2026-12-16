package dev.zerotermux.mcp.data

import dev.zerotermux.access.AccessLevel
import dev.zerotermux.access.AccessPermission
import dev.zerotermux.access.AccessZone
import dev.zerotermux.mcp.McpAccessInfo
import dev.zerotermux.mcp.McpAccessPermission
import dev.zerotermux.mcp.McpAccessTemplate
import dev.zerotermux.mcp.McpCaller
import dev.zerotermux.mcp.McpPairedBrowserInfo
import dev.zerotermux.mcp.McpRemoteCertificateInfo
import dev.zerotermux.mcp.McpReply
import dev.zerotermux.mcp.McpServiceInfo
import dev.zerotermux.mcp.McpServicePermission
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Permission gating, wire JSON shapes and full-access rejection for `access/*` tools.
 */
class McpAccessToolsTest {

    private fun callTool(
        handler: McpRequestHandler,
        caller: McpCaller,
        name: String,
        args: JSONObject = JSONObject(),
    ): JSONObject {
        val reply = post(
            handler,
            caller,
            "tools/call",
            FakeData.callParams(name, args),
            methodHeader = "tools/call",
            nameHeader = name,
        ) as McpReply.Json
        assertEquals(200, reply.status)
        return reply.json().result()
    }

    private fun toolNames(handler: McpRequestHandler, caller: McpCaller): Set<String> {
        val reply = post(handler, caller, "tools/list") as McpReply.Json
        assertEquals(200, reply.status)
        val tools = reply.json().result().getJSONArray("tools")
        return (0 until tools.length()).map { tools.getJSONObject(it).getString("name") }.toSet()
    }

    @Test
    fun `tools list exposes access tools by Settings zone level`() {
        val handler = fakeHandler(fakeBackend())

        val none = toolNames(handler, FakeData.caller(AccessPermission()))
        assertFalse(none.any { it.startsWith("access/") })

        val readOnly = toolNames(
            handler,
            FakeData.caller(AccessPermission(zones = mapOf(AccessZone.Settings to AccessLevel.ReadOnly))),
        )
        assertTrue(readOnly.containsAll(listOf("access/templates", "access/services", "access/info")))
        assertFalse(readOnly.contains("access/templates/save"))
        assertFalse(readOnly.contains("access/services/permission"))
        assertFalse(readOnly.contains("access/templates/delete"))

        val operate = toolNames(
            handler,
            FakeData.caller(AccessPermission(zones = mapOf(AccessZone.Settings to AccessLevel.Operate))),
        )
        assertTrue(operate.containsAll(listOf("access/templates/save", "access/services/permission")))
        assertFalse(operate.contains("access/templates/delete"))

        val manage = toolNames(
            handler,
            FakeData.caller(AccessPermission(zones = mapOf(AccessZone.Settings to AccessLevel.Manage))),
        )
        assertTrue(manage.contains("access/templates/delete"))
    }

    @Test
    fun `access tools deny calls above Settings level before reaching backend`() {
        val accessOps = FakeAccessOps()
        val handler = fakeHandler(fakeBackend(access = accessOps))
        val readOnlyCaller = FakeData.caller(
            AccessPermission(zones = mapOf(AccessZone.Settings to AccessLevel.ReadOnly)),
        )

        val saveDenied = callTool(
            handler,
            readOnlyCaller,
            "access/templates/save",
            JSONObject().put(
                "template",
                JSONObject()
                    .put("id", "t1")
                    .put("name", "Custom")
                    .put("permission", JSONObject().put("fullAccess", false)),
            ),
        )
        assertTrue(saveDenied.getBoolean("isError"))
        assertEquals(
            "permission_denied",
            saveDenied.getJSONObject("structuredContent").getJSONObject("error").getString("kind"),
        )
        assertTrue(accessOps.calls.isEmpty())

        val operateCaller = FakeData.caller(
            AccessPermission(zones = mapOf(AccessZone.Settings to AccessLevel.Operate)),
        )
        val deleteDenied = callTool(
            handler,
            operateCaller,
            "access/templates/delete",
            JSONObject().put("templateId", "t1"),
        )
        assertTrue(deleteDenied.getBoolean("isError"))
        assertEquals(
            "permission_denied",
            deleteDenied.getJSONObject("structuredContent").getJSONObject("error").getString("kind"),
        )
    }

    @Test
    fun `access services permission rejects full access with permission_denied`() {
        val handler = fakeHandler(fakeBackend())
        val caller = FakeData.caller(AccessPermission(zones = mapOf(AccessZone.Settings to AccessLevel.Operate)))

        val fullTemplateResult = callTool(
            handler,
            caller,
            "access/services/permission",
            JSONObject()
                .put("serviceId", "svc-1")
                .put("permission", JSONObject().put("templateId", "builtin-full-access")),
        )
        assertTrue(fullTemplateResult.getBoolean("isError"))
        assertEquals(
            "permission_denied",
            fullTemplateResult.getJSONObject("structuredContent").getJSONObject("error").getString("kind"),
        )

        val fullCustomResult = callTool(
            handler,
            caller,
            "access/services/permission",
            JSONObject()
                .put("serviceId", "svc-1")
                .put("permission", JSONObject().put("fullAccess", true)),
        )
        assertTrue(fullCustomResult.getBoolean("isError"))
        assertEquals(
            "permission_denied",
            fullCustomResult.getJSONObject("structuredContent").getJSONObject("error").getString("kind"),
        )
    }

    @Test
    fun `access read tools return expected wire shapes`() {
        val accessOps = FakeAccessOps(
            templates = listOf(
                McpAccessTemplate(
                    id = "builtin-read-only",
                    builtin = true,
                    name = null,
                    permission = McpAccessPermission(
                        fullAccess = false,
                        zones = mapOf("environments" to "readonly"),
                        approval = "read-only",
                    ),
                ),
            ),
            services = listOf(
                McpServiceInfo(
                    id = "svc-1",
                    name = "Claude",
                    pathSegment = "claude",
                    disabled = false,
                    tokenStatus = "set",
                    permission = McpServicePermission.TemplateRef("builtin-read-only"),
                ),
            ),
            info = McpAccessInfo(
                enabled = true,
                port = 8443,
                certificateSource = "generated",
                certificate = McpRemoteCertificateInfo("SHA-256:1234", "CN=ZT", "CN=ZT", 100L, 200L),
                pairedBrowsers = listOf(McpPairedBrowserInfo("br-1", "Chrome", 110L, 120L)),
            ),
        )
        val handler = fakeHandler(fakeBackend(access = accessOps))
        val caller = FakeData.caller(AccessPermission(zones = mapOf(AccessZone.Settings to AccessLevel.ReadOnly)))

        val templatesRes = callTool(handler, caller, "access/templates")
        assertFalse(templatesRes.getBoolean("isError"))
        val tpl = templatesRes.getJSONObject("structuredContent").getJSONArray("templates").getJSONObject(0)
        assertEquals("builtin-read-only", tpl.getString("id"))
        assertTrue(tpl.getBoolean("builtin"))

        val servicesRes = callTool(handler, caller, "access/services")
        assertFalse(servicesRes.getBoolean("isError"))
        val svc = servicesRes.getJSONObject("structuredContent").getJSONArray("services").getJSONObject(0)
        assertEquals("set", svc.getString("tokenStatus"))
        assertFalse(svc.has("token"))

        val infoRes = callTool(handler, caller, "access/info")
        assertFalse(infoRes.getBoolean("isError"))
        val infoJson = infoRes.getJSONObject("structuredContent")
        assertEquals(8443, infoJson.getInt("port"))
        assertEquals("SHA-256:1234", infoJson.getJSONObject("certificate").getString("fingerprint"))
        assertEquals("Chrome", infoJson.getJSONArray("pairedBrowsers").getJSONObject(0).getString("name"))
    }
}
