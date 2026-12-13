package dev.zerotermux.access.data

import dev.zerotermux.access.AccessLevel
import dev.zerotermux.access.AccessPermission
import dev.zerotermux.access.AccessScope
import dev.zerotermux.access.AccessZone
import dev.zerotermux.access.CertificateMetadata
import dev.zerotermux.access.CertificateSource
import dev.zerotermux.access.DEFAULT_MCP_PORT
import dev.zerotermux.access.DEFAULT_REMOTE_ACCESS_PORT
import dev.zerotermux.access.McpService
import dev.zerotermux.access.McpSettings
import dev.zerotermux.access.PairedBrowser
import dev.zerotermux.access.RemoteAccessConfig
import dev.zerotermux.access.RemoteCertificate
import dev.zerotermux.access.ServicePermission
import dev.zerotermux.access.UserAccessTemplate
import dev.zerotermux.ai.AiApproval
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * The JSON codec every access store shares, so a permission, service or remote access entry
 * reads and writes the same shape no matter which store holds it. Sealed secrets — MCP access
 * tokens and the uploaded TLS private key — are not part of the codec: each store keeps them in
 * its own sealed-bytes map and writes them as a base64 field next to the plain data, the same
 * way `SshKeyStore` embeds sealed key material.
 *
 * Field-level decoding stays lenient — an unknown enum name or a missing optional field falls
 * back to a default, and forward-compatible unknown zone names are ignored. What is not lenient
 * is structure that would silently drop stored data: list entries that are not objects or miss
 * their identity fields decode to null for the store to report as damage, and the remote access
 * document's certificate and paired-browser entries throw [JSONException] when they cannot be
 * read, so the store reports the document as damaged instead of writing a partial copy back.
 */
internal object AccessJson {

    // --- AccessPermission -------------------------------------------------

    fun encodePermission(permission: AccessPermission): JSONObject = JSONObject()
        .put("fullAccess", permission.fullAccess)
        .put("approval", permission.approval.name)
        .put("zones", JSONObject().also { zones ->
            permission.zones.forEach { (zone, level) -> zones.put(zone.name, level.name) }
        })
        .put("environments", encodeScope(permission.environments))
        .put("sshHosts", encodeScope(permission.sshHosts))

    fun decodePermission(json: JSONObject?): AccessPermission {
        json ?: return AccessPermission()
        val zones = json.optJSONObject("zones")
        val zoneLevels = if (zones == null) {
            emptyMap()
        } else {
            AccessZone.entries.mapNotNull { zone ->
                AccessLevel.entries.firstOrNull { it.name == zones.optString(zone.name) }
                    ?.let { zone to it }
            }.toMap()
        }
        return AccessPermission(
            zones = zoneLevels,
            environments = decodeLongScope(json.optJSONObject("environments")),
            sshHosts = decodeStringScope(json.optJSONObject("sshHosts")),
            approval = AiApproval.entries.firstOrNull { it.name == json.optString("approval") }
                ?: AiApproval.ReadOnly,
            fullAccess = json.optBoolean("fullAccess", false),
        )
    }

    private fun <Id : Any> encodeScope(scope: AccessScope<Id>): JSONObject = when (scope) {
        AccessScope.All -> JSONObject().put("all", true)
        is AccessScope.Selected -> JSONObject().put(
            "ids",
            JSONArray().also { ids -> scope.ids.forEach { ids.put(it) } },
        )
    }

    private fun decodeLongScope(json: JSONObject?): AccessScope<Long> {
        json ?: return AccessScope.All
        if (json.optBoolean("all", false)) return AccessScope.All
        val ids = json.optJSONArray("ids") ?: return AccessScope.Selected(emptySet())
        return AccessScope.Selected(
            (0 until ids.length()).mapNotNull { index ->
                when (val raw = ids.opt(index)) {
                    is Number -> raw.toLong()
                    is String -> raw.toLongOrNull()
                    else -> null
                }
            }.toSet(),
        )
    }

    private fun decodeStringScope(json: JSONObject?): AccessScope<String> {
        json ?: return AccessScope.All
        if (json.optBoolean("all", false)) return AccessScope.All
        val ids = json.optJSONArray("ids") ?: return AccessScope.Selected(emptySet())
        return AccessScope.Selected(
            (0 until ids.length()).mapNotNull { ids.optString(it).takeIf(String::isNotEmpty) }.toSet(),
        )
    }

    // --- ServicePermission -----------------------------------------------

    fun encodeServicePermission(permission: ServicePermission): JSONObject = when (permission) {
        is ServicePermission.TemplateRef -> JSONObject()
            .put("kind", "template")
            .put("templateId", permission.templateId)
        is ServicePermission.Custom -> JSONObject()
            .put("kind", "custom")
            .put("permission", encodePermission(permission.permission))
            .put("basedOnTemplateId", permission.basedOnTemplateId ?: JSONObject.NULL)
            .put("basedOnName", permission.basedOnName ?: JSONObject.NULL)
    }

    fun decodeServicePermission(json: JSONObject?): ServicePermission {
        json ?: return ServicePermission.Custom(AccessPermission())
        return when (json.optString("kind")) {
            "template" -> ServicePermission.TemplateRef(json.optString("templateId"))
            else -> ServicePermission.Custom(
                permission = decodePermission(json.optJSONObject("permission")),
                basedOnTemplateId = json.optString("basedOnTemplateId")
                    .takeIf { it.isNotEmpty() && !json.isNull("basedOnTemplateId") },
                basedOnName = json.optString("basedOnName")
                    .takeIf { it.isNotEmpty() && !json.isNull("basedOnName") },
            )
        }
    }

    // --- Templates ---------------------------------------------------------

    fun encodeTemplate(template: UserAccessTemplate): JSONObject = JSONObject()
        .put("id", template.id)
        .put("name", template.name)
        .put("permission", encodePermission(template.permission))

    fun decodeTemplate(json: JSONObject?): UserAccessTemplate? {
        json ?: return null
        val id = json.optString("id").takeIf { it.isNotBlank() } ?: return null
        return UserAccessTemplate(
            id = id,
            name = json.optString("name"),
            permission = decodePermission(json.optJSONObject("permission")),
        )
    }

    // --- MCP services ------------------------------------------------------

    fun encodeService(service: McpService): JSONObject = JSONObject()
        .put("id", service.id)
        .put("name", service.name)
        .put("pathSegment", service.pathSegment)
        .put("permission", encodeServicePermission(service.permission))
        .put("disabled", service.disabled)

    fun decodeService(json: JSONObject?): McpService? {
        json ?: return null
        val id = json.optString("id").takeIf { it.isNotBlank() } ?: return null
        val pathSegment = json.optString("pathSegment").takeIf { it.isNotBlank() } ?: return null
        return McpService(
            id = id,
            name = json.optString("name"),
            pathSegment = pathSegment,
            permission = decodeServicePermission(json.optJSONObject("permission")),
            disabled = json.optBoolean("disabled", false),
        )
    }

    // --- MCP settings ------------------------------------------------------

    fun encodeSettings(settings: McpSettings): JSONObject = JSONObject()
        .put("enabled", settings.enabled)
        .put("port", settings.port)

    fun decodeSettings(json: JSONObject?): McpSettings {
        json ?: return McpSettings()
        return McpSettings(
            enabled = json.optBoolean("enabled", false),
            port = json.optInt("port", DEFAULT_MCP_PORT),
        )
    }

    // --- Remote access -----------------------------------------------------

    fun encodeRemoteAccess(config: RemoteAccessConfig): JSONObject = JSONObject()
        .put("enabled", config.enabled)
        .put("port", config.port)
        .put("permission", encodeServicePermission(config.permission))
        .put("certSource", config.certificateSource.name.lowercase())
        .put("certificate", config.certificate?.let { encodeCertificate(it) } ?: JSONObject.NULL)
        .put("browsers", JSONArray().also { list ->
            config.pairedBrowsers.forEach { list.put(encodeBrowser(it)) }
        })

    /**
     * Decodes the remote access document. Throws [JSONException] when the certificate or a
     * paired-browser entry cannot be read: dropping them would silently lose stored data the
     * next save would overwrite, so the store reports the document as damaged instead.
     */
    fun decodeRemoteAccess(json: JSONObject?): RemoteAccessConfig {
        json ?: return RemoteAccessConfig()
        return RemoteAccessConfig(
            enabled = json.optBoolean("enabled", false),
            port = json.optInt("port", DEFAULT_REMOTE_ACCESS_PORT),
            permission = decodeServicePermission(json.optJSONObject("permission")),
            certificateSource = CertificateSource.entries.firstOrNull {
                it.name.equals(json.optString("certSource"), ignoreCase = true)
            } ?: CertificateSource.Generated,
            certificate = decodeCertificateField(json),
            pairedBrowsers = decodeBrowsers(json),
        )
    }

    /** The certificate member: absent or JSON null means "no certificate"; anything else must decode. */
    private fun decodeCertificateField(json: JSONObject): RemoteCertificate? =
        when (val value = json.opt("certificate")) {
            null, JSONObject.NULL -> null
            is JSONObject -> decodeCertificate(value)
            else -> throw JSONException("certificate is not an object")
        }

    private fun encodeCertificate(certificate: RemoteCertificate): JSONObject = JSONObject()
        .put("kind", if (certificate is RemoteCertificate.Generated) "generated" else "uploaded")
        .put("fingerprint", certificate.metadata.fingerprint)
        .put("subject", certificate.metadata.subject)
        .put("issuer", certificate.metadata.issuer)
        .put("notBefore", certificate.metadata.notBefore)
        .put("notAfter", certificate.metadata.notAfter)
        .put("data", certificate.data)

    /**
     * Reads the certificate fields; the sealed private key rides in the same object under "key"
     * and is lifted out by the store, which owns sealed material. An unknown kind throws
     * [JSONException]: returning null would read as "no certificate" and the next save would
     * drop the stored one.
     */
    private fun decodeCertificate(json: JSONObject): RemoteCertificate {
        val metadata = CertificateMetadata(
            fingerprint = json.optString("fingerprint"),
            subject = json.optString("subject"),
            issuer = json.optString("issuer"),
            notBefore = json.optLong("notBefore"),
            notAfter = json.optLong("notAfter"),
        )
        val data = json.optString("data")
        return when (json.optString("kind")) {
            "generated" -> RemoteCertificate.Generated(metadata, data)
            "uploaded" -> RemoteCertificate.Uploaded(metadata, data)
            else -> throw JSONException("unknown certificate kind")
        }
    }

    private fun encodeBrowser(browser: PairedBrowser): JSONObject = JSONObject()
        .put("id", browser.id)
        .put("name", browser.displayName)
        .put("pairedAt", browser.pairedAt)
        .put("lastAccessAt", browser.lastAccessAt ?: JSONObject.NULL)
        .put("digest", browser.credentialDigest)

    /**
     * Reads the paired-browser list; absent or JSON null means none. A member that is not an
     * object or has no id throws [JSONException] — skipping it would drop a paired browser the
     * next save would never write back.
     */
    private fun decodeBrowsers(json: JSONObject): List<PairedBrowser> {
        return when (val value = json.opt("browsers")) {
            null, JSONObject.NULL -> emptyList()
            is JSONArray -> (0 until value.length()).map { index -> decodeBrowser(value, index) }
            else -> throw JSONException("browsers is not an array")
        }
    }

    private fun decodeBrowser(array: JSONArray, index: Int): PairedBrowser {
        val entry = array.optJSONObject(index)
            ?: throw JSONException("browsers[$index] is not an object")
        val id = entry.optString("id").takeIf { it.isNotBlank() }
            ?: throw JSONException("browsers[$index] has no id")
        return PairedBrowser(
            id = id,
            displayName = entry.optString("name"),
            pairedAt = entry.optLong("pairedAt"),
            lastAccessAt = if (entry.isNull("lastAccessAt")) null else entry.optLong("lastAccessAt"),
            credentialDigest = entry.optString("digest"),
        )
    }
}
