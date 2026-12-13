package dev.zerotermux.access.data

import dev.zerotermux.access.AccessLevel
import dev.zerotermux.access.AccessPermission
import dev.zerotermux.access.AccessScope
import dev.zerotermux.access.AccessZone
import dev.zerotermux.access.BuiltInAccessTemplate
import dev.zerotermux.access.McpSettings
import dev.zerotermux.access.RemoteAccessConfig
import dev.zerotermux.access.ServicePermission
import dev.zerotermux.ai.AiApproval
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AccessJsonTest {

    @Test
    fun emptySelectedScopeStaysSelectedNotAll() {
        // "No environments picked yet" must not decode as "all environments".
        val permission = AccessPermission(environments = AccessScope.Selected(emptySet()))
        val decoded = AccessJson.decodePermission(AccessJson.encodePermission(permission))
        assertEquals(AccessScope.Selected(emptySet<Long>()), decoded.environments)
        assertTrue(decoded.environments is AccessScope.Selected)
    }

    @Test
    fun permissionRoundTripsZonesScopesApprovalAndFullAccess() {
        val permission = AccessPermission(
            zones = mapOf(
                AccessZone.Environments to AccessLevel.Operate,
                AccessZone.Sessions to AccessLevel.Manage,
            ),
            environments = AccessScope.Selected(setOf(3L, 1L)),
            sshHosts = AccessScope.Selected(setOf("a", "b")),
            approval = AiApproval.Every,
            fullAccess = false,
        )
        val decoded = AccessJson.decodePermission(AccessJson.encodePermission(permission))
        assertEquals(permission, decoded)
    }

    @Test
    fun unknownZoneNamesAreIgnoredOnDecode() {
        val json = JSONObject()
            .put("zones", JSONObject().put("Environments", "Operate").put("RetiredZone", "Manage"))
        val decoded = AccessJson.decodePermission(json)
        assertEquals(AccessLevel.Operate, decoded.level(AccessZone.Environments))
        assertEquals(AccessLevel.Unavailable, decoded.level(AccessZone.Settings))
    }

    @Test
    fun servicePermissionRoundTripsBothKinds() {
        val ref = ServicePermission.TemplateRef(BuiltInAccessTemplate.Everyday.id)
        assertEquals(ref, AccessJson.decodeServicePermission(AccessJson.encodeServicePermission(ref)))

        val custom = ServicePermission.Custom(
            permission = AccessPermission(fullAccess = true),
            basedOnTemplateId = "user-9",
            basedOnName = "team",
        )
        assertEquals(custom, AccessJson.decodeServicePermission(AccessJson.encodeServicePermission(custom)))

        // A from-scratch copy carries no source.
        val plain = ServicePermission.Custom(AccessPermission())
        assertEquals(plain, AccessJson.decodeServicePermission(AccessJson.encodeServicePermission(plain)))
    }

    @Test
    fun missingFieldsFallBackToDefaults() {
        assertEquals(AccessPermission(), AccessJson.decodePermission(null))
        assertEquals(McpSettings(), AccessJson.decodeSettings(null))
        assertEquals(RemoteAccessConfig(), AccessJson.decodeRemoteAccess(null))
        val broken = JSONObject().put("zones", "not-an-object")
        assertEquals(AccessPermission(), AccessJson.decodePermission(broken))
        // Absent or null members still decode: no certificate, no browsers, switches off.
        for (json in listOf(JSONObject(), JSONObject().put("certificate", JSONObject.NULL).put("browsers", JSONObject.NULL))) {
            val decoded = AccessJson.decodeRemoteAccess(json)
            assertEquals(false, decoded.enabled)
            assertNull(decoded.certificate)
            assertTrue(decoded.pairedBrowsers.isEmpty())
        }
    }

    @Test
    fun remoteAccessDecodeThrowsOnUndecodableEntries() {
        // Each of these would previously decode to a partial config and let the next save
        // drop the unreadable part; now they surface as damage for the store to report.
        for (json in listOf(
            JSONObject().put("certificate", "not-an-object"),
            JSONObject().put("certificate", JSONObject().put("kind", "mystery")),
            JSONObject().put("browsers", "not-an-array"),
            JSONObject().put("browsers", org.json.JSONArray().put("not-an-object")),
            JSONObject().put("browsers", org.json.JSONArray().put(JSONObject().put("name", "no-id"))),
        )) {
            try {
                AccessJson.decodeRemoteAccess(json)
                fail("expected JSONException for $json")
            } catch (expected: JSONException) {
            }
        }
    }
}
