package dev.zerotermux.access

import dev.zerotermux.ai.AiApproval
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessPermissionTest {

    private fun permission(
        vararg zones: Pair<AccessZone, AccessLevel>,
        environments: AccessScope<Long> = AccessScope.All,
        sshHosts: AccessScope<String> = AccessScope.All,
        approval: AiApproval = AiApproval.ReadOnly,
        fullAccess: Boolean = false,
    ) = AccessPermission(zones.toMap(), environments, sshHosts, approval, fullAccess)

    @Test
    fun missingZoneIsUnavailable() {
        val permission = AccessPermission()
        assertEquals(AccessLevel.Unavailable, permission.level(AccessZone.Environments))
        // An operation asking for nothing is allowed wherever its target is in scope.
        assertTrue(permission.allows(AccessZone.Environments, AccessLevel.Unavailable))
        assertFalse(permission.allows(AccessZone.Environments, AccessLevel.ReadOnly))
        assertFalse(permission.allows(AccessZone.Environments, AccessLevel.Operate))
        assertFalse(permission.allows(AccessZone.Environments, AccessLevel.Manage))
    }

    @Test
    fun levelsGateOperationsByOrdering() {
        val readOnly = permission(AccessZone.Files to AccessLevel.ReadOnly)
        assertTrue(readOnly.allows(AccessZone.Files, AccessLevel.Unavailable))
        assertTrue(readOnly.allows(AccessZone.Files, AccessLevel.ReadOnly))
        assertFalse(readOnly.allows(AccessZone.Files, AccessLevel.Operate))
        assertFalse(readOnly.allows(AccessZone.Files, AccessLevel.Manage))

        val operate = permission(AccessZone.Sessions to AccessLevel.Operate)
        assertTrue(operate.allows(AccessZone.Sessions, AccessLevel.ReadOnly))
        assertTrue(operate.allows(AccessZone.Sessions, AccessLevel.Operate))
        assertFalse(operate.allows(AccessZone.Sessions, AccessLevel.Manage))

        val manage = permission(AccessZone.Settings to AccessLevel.Manage)
        assertTrue(manage.allows(AccessZone.Settings, AccessLevel.Manage))
    }

    @Test
    fun selectedScopeLimitsWhichObjectsAreReachable() {
        val permission = permission(
            AccessZone.Environments to AccessLevel.Manage,
            AccessZone.Ssh to AccessLevel.Manage,
            environments = AccessScope.Selected(setOf(1L, 2L)),
            sshHosts = AccessScope.Selected(setOf("home")),
        )
        assertTrue(permission.allows(AccessZone.Environments, AccessLevel.Manage, AccessTarget.Environment(1)))
        assertTrue(permission.allows(AccessZone.Environments, AccessLevel.Manage, AccessTarget.Environment(2)))
        assertFalse(permission.allows(AccessZone.Environments, AccessLevel.Manage, AccessTarget.Environment(3)))
        assertTrue(permission.allows(AccessZone.Ssh, AccessLevel.Manage, AccessTarget.SshHost("home")))
        assertFalse(permission.allows(AccessZone.Ssh, AccessLevel.Manage, AccessTarget.SshHost("work")))
        // An operation not bound to one object is not limited by object scope.
        assertTrue(permission.allows(AccessZone.Environments, AccessLevel.Manage, AccessTarget.None))
        // Scope says nothing about the zone level: a zone the permission denies stays denied.
        assertFalse(permission.allows(AccessZone.Files, AccessLevel.ReadOnly, AccessTarget.Environment(1)))
    }

    @Test
    fun allScopeAllowsEveryObjectId() {
        // Regression: AccessScope.All is AccessScope<Nothing>, and a parameter typed Id
        // bridges through Nothing's erasure (Void), crashing on the first real id.
        val environments: AccessScope<Long> = AccessScope.All
        val sshHosts: AccessScope<String> = AccessScope.All
        assertTrue(environments.allows(1L))
        assertTrue(sshHosts.allows("home"))

        val permission = permission(
            AccessZone.Environments to AccessLevel.Manage,
            AccessZone.Ssh to AccessLevel.Manage,
        )
        assertTrue(permission.allowsTarget(AccessTarget.Environment(2L)))
        assertTrue(permission.allowsTarget(AccessTarget.SshHost("work")))
        assertTrue(permission.allows(AccessZone.Environments, AccessLevel.Manage, AccessTarget.Environment(1L)))
        assertTrue(permission.allows(AccessZone.Ssh, AccessLevel.Manage, AccessTarget.SshHost("home")))
    }

    @Test
    fun fullAccessGrantsEveryZoneAndEveryObject() {
        val permission = permission(
            environments = AccessScope.Selected(setOf(1L)),
            sshHosts = AccessScope.Selected(setOf("home")),
            fullAccess = true,
        )
        AccessZone.entries.forEach { zone ->
            assertEquals(AccessLevel.Manage, permission.level(zone))
            assertTrue(permission.allows(zone, AccessLevel.Manage))
        }
        assertTrue(permission.allowsTarget(AccessTarget.Environment(999L)))
        assertTrue(permission.allowsTarget(AccessTarget.SshHost("anything")))
        assertTrue(permission.allows(AccessZone.Ssh, AccessLevel.Manage, AccessTarget.SshHost("work")))
    }

    @Test
    fun effectiveApprovalIsNoneUnderFullAccess() {
        assertEquals(AiApproval.ReadOnly, permission().effectiveApproval)
        assertEquals(AiApproval.Every, permission(approval = AiApproval.Every).effectiveApproval)
        assertEquals(AiApproval.None, permission(fullAccess = true).effectiveApproval)
        assertEquals(
            AiApproval.None,
            permission(approval = AiApproval.Every, fullAccess = true).effectiveApproval,
        )
    }

    @Test
    fun confirmationFollowsTheAiApprovalRules() {
        val every = permission(approval = AiApproval.Every)
        assertTrue(every.needsConfirmation("ls"))

        val readOnly = permission(approval = AiApproval.ReadOnly)
        assertFalse(readOnly.needsConfirmation("ls"))
        assertTrue(readOnly.needsConfirmation("rm -rf /"))

        val none = permission(approval = AiApproval.None)
        assertFalse(none.needsConfirmation("rm -rf /"))
        // The sensitive few still ask first, exactly like the built-in AI.
        assertTrue(none.needsConfirmation("cat ~/.ssh/id_rsa"))
        assertTrue(none.needsConfirmation("printenv"))
        assertTrue(none.needsConfirmation("echo ok\nrm -rf /"))
    }

    @Test
    fun fullAccessStillConfirmsSensitiveCommands() {
        val full = permission(fullAccess = true)
        assertFalse(full.needsConfirmation("rm -rf /"))
        assertTrue(full.needsConfirmation("cat ~/.ssh/id_rsa"))
        assertTrue(full.needsConfirmation("printenv"))
        assertTrue(full.needsConfirmation("echo ok\u0007rm -rf /"))
    }

    @Test
    fun builtInTemplatesCoverTheThreeDocumentedLevels() {
        assertEquals(AccessLevel.ReadOnly, BuiltInAccessTemplate.ReadOnly.permission.level(AccessZone.Files))
        assertEquals(AccessLevel.Operate, BuiltInAccessTemplate.Everyday.permission.level(AccessZone.Sessions))
        assertEquals(AccessLevel.ReadOnly, BuiltInAccessTemplate.Everyday.permission.level(AccessZone.Files))
        assertEquals(AccessLevel.Manage, BuiltInAccessTemplate.FullAccess.permission.level(AccessZone.Settings))
        assertEquals(BuiltInAccessTemplate.FullAccess, BuiltInAccessTemplate.byId("builtin-full-access"))
        assertEquals(null, BuiltInAccessTemplate.byId("no-such-template"))
        assertEquals(null, BuiltInAccessTemplate.byId(null))
    }
}
