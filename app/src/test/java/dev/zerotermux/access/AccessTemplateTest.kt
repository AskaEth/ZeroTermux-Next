package dev.zerotermux.access

import dev.zerotermux.ai.AiApproval
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AccessTemplateTest {

    private val templates = listOf<AccessTemplate>(
        BuiltInAccessTemplate.ReadOnly,
        UserAccessTemplate("user-1", "team", AccessPermission(approval = AiApproval.Every)),
    )

    @Test
    fun templateRefResolvesToTheTemplatesPermission() {
        val ref = ServicePermission.TemplateRef("user-1")
        assertEquals(
            templates[1].permission,
            ref.resolve(templates),
        )
        val custom = ServicePermission.Custom(
            permission = AccessPermission(fullAccess = true),
            basedOnTemplateId = "user-1",
            basedOnName = "team",
        )
        assertEquals(custom.permission, custom.resolve(templates))
    }

    @Test
    fun danglingTemplateRefResolvesToNull() {
        // The template was deleted while still referenced: callers must surface this,
        // never silently fall back to a default permission.
        assertNull(ServicePermission.TemplateRef("gone").resolve(templates))
    }

    @Test
    fun templateUsersListsOnlyLiveReferences() {
        val services = listOf(
            McpService("s1", "one", "seg-1", ServicePermission.TemplateRef("user-1")),
            McpService("s2", "two", "seg-2", ServicePermission.TemplateRef("builtin-read-only")),
            // A custom copy remembers where it started but no longer follows the template.
            McpService(
                "s3", "three", "seg-3",
                ServicePermission.Custom(
                    permission = AccessPermission(),
                    basedOnTemplateId = "user-1",
                    basedOnName = "team",
                ),
            ),
        )
        val users = templateUsers("user-1", services, remoteAccess = null)
        assertEquals(listOf(TemplateUser.McpService("s1", "one")), users)

        val remoteRef = templateUsers(
            "builtin-read-only",
            services,
            remoteAccess = ServicePermission.TemplateRef("builtin-read-only"),
        )
        assertEquals(
            listOf(
                TemplateUser.McpService("s2", "two"),
                TemplateUser.RemoteAccess,
            ),
            remoteRef,
        )

        // A custom remote access permission does not count as a reference either:
        // only the service's live template reference remains.
        assertEquals(
            listOf(TemplateUser.McpService("s1", "one")),
            templateUsers(
                "user-1",
                services,
                remoteAccess = ServicePermission.Custom(
                    permission = AccessPermission(),
                    basedOnTemplateId = "user-1",
                ),
            ),
        )
    }
}
