package dev.zerotermux.access.data

import dev.zerotermux.access.AccessLevel
import dev.zerotermux.access.AccessPermission
import dev.zerotermux.access.AccessScope
import dev.zerotermux.access.AccessZone
import dev.zerotermux.access.BuiltInAccessTemplate
import dev.zerotermux.access.CertificateMetadata
import dev.zerotermux.access.CertificateSource
import dev.zerotermux.access.McpService
import dev.zerotermux.access.PairedBrowser
import dev.zerotermux.access.RemoteAccessConfig
import dev.zerotermux.access.RemoteCertificate
import dev.zerotermux.access.ServicePermission
import dev.zerotermux.access.UserAccessTemplate
import dev.zerotermux.ai.AiApproval

/**
 * The debug tools' mock-data examples for the access stores: several MCP services including a
 * full-access one and one holding a template reference (so deleting the example template shows
 * its "in use" list), and remote access states a single saved config cannot show at once —
 * an expired uploaded certificate with several paired browsers, and a generated certificate
 * about to expire. Ids carry the `example-` prefix; stores merge them into their flows only
 * while the mock-data switch is on and never persist them.
 */
internal object AccessExamples {

    const val EXAMPLE_PREFIX = "example-"

    const val EXAMPLE_TEMPLATE = "${EXAMPLE_PREFIX}tpl-team"
    const val EXAMPLE_SERVICE_CLAUDE = "${EXAMPLE_PREFIX}mcp-claude"
    const val EXAMPLE_SERVICE_CODEX = "${EXAMPLE_PREFIX}mcp-codex"
    const val EXAMPLE_SERVICE_STATUS = "${EXAMPLE_PREFIX}mcp-status"

    /** A user template the example services reference, so the "template in use" state shows. */
    fun templates(): List<UserAccessTemplate> = listOf(
        UserAccessTemplate(
            id = EXAMPLE_TEMPLATE,
            name = "example-team",
            permission = AccessPermission(
                zones = AccessZone.entries.associateWith {
                    when (it) {
                        AccessZone.Environments, AccessZone.Sessions -> AccessLevel.Operate
                        else -> AccessLevel.Unavailable
                    }
                },
                environments = AccessScope.Selected(setOf(1L, 2L)),
                approval = AiApproval.Every,
            ),
        ),
    )

    /** Several services: a template reference, a disabled one, a full-access one, one on the example template. */
    fun mcpServices(): List<McpService> = listOf(
        McpService(
            id = EXAMPLE_SERVICE_CLAUDE,
            name = "example-claude",
            pathSegment = "example-claude",
            permission = ServicePermission.TemplateRef(BuiltInAccessTemplate.Everyday.id),
        ),
        McpService(
            id = EXAMPLE_SERVICE_CODEX,
            name = "example-codex",
            pathSegment = "example-codex",
            permission = ServicePermission.Custom(
                permission = AccessPermission(approval = AiApproval.None, fullAccess = true),
                basedOnTemplateId = BuiltInAccessTemplate.FullAccess.id,
            ),
        ),
        McpService(
            id = EXAMPLE_SERVICE_STATUS,
            name = "example-status",
            pathSegment = "example-status",
            permission = ServicePermission.TemplateRef(EXAMPLE_TEMPLATE),
            disabled = true,
        ),
    )

    /** The fake token an example service answers with; sealed in memory like a real one. */
    fun serviceToken(serviceId: String): String = "example-token-$serviceId"

    /**
     * Remote access running with an uploaded certificate that already expired and three paired
     * browsers — the state the settings row flags and the device list shows.
     */
    fun remoteAccess(): RemoteAccessConfig {
        val now = System.currentTimeMillis()
        val day = 24 * 60 * 60 * 1000L
        return RemoteAccessConfig(
            enabled = true,
            port = 8443,
            permission = ServicePermission.Custom(
                permission = AccessPermission(approval = AiApproval.None, fullAccess = true),
                basedOnTemplateId = BuiltInAccessTemplate.FullAccess.id,
            ),
            certificateSource = CertificateSource.Uploaded,
            certificate = RemoteCertificate.Uploaded(
                metadata = CertificateMetadata(
                    fingerprint = "SHA256:exampleExpiredFingerprint0000000000000000000000000000000000000000000000000000",
                    subject = "CN=example-old.local",
                    issuer = "CN=example-old-CA",
                    notBefore = now - 400 * day,
                    notAfter = now - day,
                ),
                data = "ZXhhbXBsZS1leHBpcmVkLWNlcnQ=",
            ),
            pairedBrowsers = listOf(
                PairedBrowser(
                    id = "${EXAMPLE_PREFIX}browser-chrome",
                    displayName = "example-Chrome on Android",
                    pairedAt = now - 3 * day,
                    lastAccessAt = now - 3_600_000,
                    credentialDigest = "example".padEnd(64, '0'),
                ),
                PairedBrowser(
                    id = "${EXAMPLE_PREFIX}browser-edge",
                    displayName = "example-Edge on Windows",
                    pairedAt = now - 9 * day,
                    lastAccessAt = now - 2 * day,
                    credentialDigest = "example".padEnd(64, '1'),
                ),
                PairedBrowser(
                    id = "${EXAMPLE_PREFIX}browser-safari",
                    displayName = "example-Safari on iOS",
                    pairedAt = now - 20 * day,
                    lastAccessAt = null,
                    credentialDigest = "example".padEnd(64, '2'),
                ),
            ),
        )
    }

    /** Remote access whose generated certificate expires within the warning window. */
    fun remoteAccessExpiring(): RemoteAccessConfig {
        val now = System.currentTimeMillis()
        val day = 24 * 60 * 60 * 1000L
        val base = remoteAccess()
        return base.copy(
            permission = ServicePermission.TemplateRef(BuiltInAccessTemplate.Everyday.id),
            certificateSource = CertificateSource.Generated,
            certificate = RemoteCertificate.Generated(
                metadata = CertificateMetadata(
                    fingerprint = "SHA256:exampleExpiringFingerprint000000000000000000000000000000000000000000000000000",
                    subject = "CN=example-phone.local",
                    issuer = "CN=example-phone.local",
                    notBefore = now - 300 * day,
                    notAfter = now + 10 * day,
                ),
                data = "ZXhhbXBsZS1leHBpcmluZy1jZXJ0",
            ),
            pairedBrowsers = base.pairedBrowsers.take(1),
        )
    }
}
