package dev.zerotermux.ai

import androidx.annotation.StringRes
import dev.zerotermux.R
import dev.zerotermux.environment.Distribution
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.URISyntaxException
import java.net.UnknownHostException

/**
 * The two request formats nearly every AI service accepts: the Chat Completions shape OpenAI
 * introduced (also offered by many other providers and local servers) and the Messages shape
 * Anthropic introduced. The assistant is not tied to either company: no address or model is
 * filled in for the person, the address field only shows the shape an address takes.
 */
internal enum class AiFormat(
    val label: Int,
    /** Which services speak this format, shown under the choice so people can pick without knowing the term. */
    val description: Int,
    /** The shape of an address for this format, shown greyed in the empty field. */
    val addressHint: Int,
) {
    OpenAi(R.string.ai_format_openai, R.string.ai_format_openai_body, R.string.ai_address_hint_openai),
    Anthropic(R.string.ai_format_anthropic, R.string.ai_format_anthropic_body, R.string.ai_address_hint_anthropic),
}

/**
 * Where the assistant sends requests. The key itself never lives here: it is sealed with the
 * Android Keystore by `ai/data/AiKeyStore`, and [apiKeySet] only records that one is stored.
 */
internal data class AiConnection(
    val format: AiFormat,
    val address: String,
    val model: String,
    val apiKeySet: Boolean,
    /**
     * The model's context length in tokens, for formats whose model list does not report one
     * (OpenAI). Null means unknown: usage is still shown, but no percentage or auto-compaction.
     */
    val contextLength: Int? = null,
)

/**
 * [sendContext]: requests carry the environment's system and distribution. The output of
 * the commands the AI runs is always sent, since the AI decides each next step from it.
 */
internal data class AiSettings(
    val enabled: Boolean,
    val connection: AiConnection?,
    val sendContext: Boolean = true,
    val approval: AiApproval = AiApproval.ReadOnly,
) {
    /** The terminal offers the assistant only when it is on and has a usable connection. */
    val ready: Boolean get() = enabled && connection?.apiKeySet == true
}

/** How much the AI may run in the terminal before it stops and asks. */
internal enum class AiApproval(val label: Int) {
    /** Commands that only read run at once; anything that changes the system waits for the person. */
    ReadOnly(R.string.ai_approval_read_only),
    Every(R.string.ai_approval_every),
    None(R.string.ai_approval_none),
    ;

    /** Read-only is judged on this device from the command itself, see [isReadOnlyCommand]. */
    fun needsConfirmation(command: String): Boolean = when (this) {
        ReadOnly -> !isReadOnlyCommand(command)
        Every -> true
        // "Run everything" still asks for the two things no mode should send blind: commands
        // with invisible characters and commands that read keys or the environment.
        None -> alwaysRequiresConfirmation(command)
    }
}

/**
 * Text the person sees: either a fixed string resource, or a sentence the model wrote for this
 * reply. The real backend cannot name resources, so its text arrives as [Literal]; the terminal
 * resolves [Res] through the string resources and shows [Literal] as sent.
 */
internal sealed interface AgentText {
    data class Res(@StringRes val id: Int, val args: List<String> = emptyList()) : AgentText
    data class Literal(val text: String) : AgentText
}

/**
 * One command the AI runs through the `run_command` tool and what it is for.
 * [toolCallId] ties the command back to the [AiToolCall] it answers so the next request can
 * send its result.
 */
internal data class AgentStep(
    val command: String,
    val purpose: AgentText,
    val toolCallId: String? = null,
)

/**
 * What came back when the AI was asked for the next step: run a command the model called,
 * report that it has nothing more to do this turn, or say the request itself failed — each
 * failure kind has its own wording on screen. [meta] carries the reply's entries and token
 * accounting next to the action.
 */
internal sealed interface AgentReply {
    val meta: AgentReplyMeta
    data class Run(val step: AgentStep, override val meta: AgentReplyMeta = AgentReplyMeta()) : AgentReply
    data class Finished(val summary: AgentText, override val meta: AgentReplyMeta = AgentReplyMeta()) : AgentReply
    data class Failed(val failure: AiFailure, override val meta: AgentReplyMeta = AgentReplyMeta()) : AgentReply
}

/**
 * Where a task runs; sent only while "environment details" is on, and each part may be absent.
 * There is no working-directory field: the session record never learns the real cwd, so a
 * directory sent to the model would be a claim, not a reading — better absent than wrong.
 * [distribution] is the environment's bucket — it names the package manager in the request —
 * and stays null for an unknown or uncategorized system.
 */
internal data class AgentContext(
    val system: String?,
    val distribution: Distribution? = null,
)

/**
 * Why talking to the AI service failed. The UI maps each kind to its own wording, so no raw
 * exception text or provider error code ever reaches the person.
 */
internal enum class AiFailure(val label: Int) {
    /** No API key is stored for the saved connection. */
    NoKey(R.string.ai_check_no_key),
    /**
     * A key is stored but can no longer be opened (the Keystore key behind it is gone); the
     * remedy is entering it again, not adding one.
     */
    KeyUnreadable(R.string.ai_fail_key_unreadable),
    /** The connection was removed while a task was still running. */
    NoConnection(R.string.ai_fail_no_connection),
    /** DNS, refused connection, TLS or cleartext policy kept the request from arriving. */
    Unreachable(R.string.ai_fail_unreachable),
    /** The service accepted the connection but did not answer in time. */
    Timeout(R.string.ai_fail_timeout),
    /** The service rejected the API key (401/403 or the provider's auth error). */
    Unauthorized(R.string.ai_fail_unauthorized),
    /** The service asked the client to slow down (429 or its rate-limit error). */
    RateLimited(R.string.ai_fail_rate_limited),
    /** The service refused the request itself: a bad request, a redirect, or the model declining. */
    Rejected(R.string.ai_fail_rejected),
    /** The service answered with a server-side error (5xx or its overloaded error). */
    Server(R.string.ai_fail_server),
    /** The answer could not be read: not JSON, missing fields, or not the agreed reply shape. */
    Malformed(R.string.ai_fail_malformed),
    /** Anything else that went wrong on this device. */
    Unexpected(R.string.ai_fail_unexpected),
    ;
}

/** The result of trying a connection before relying on it. */
internal sealed interface AiCheck {
    data class Reachable(val latencyMs: Int) : AiCheck
    data class Failed(val failure: AiFailure) : AiCheck
}

/**
 * An https base address with a host. Plain http is allowed only where self-hosted model servers
 * usually listen, on networks the user runs: `localhost`; IP literals in loopback, private
 * (10/8, 172.16/12, 192.168/16, fc00::/7), link-local (169.254/16, fe80::/10) or carrier-grade
 * NAT (100.64/10, where Tailscale and similar overlay networks hand out addresses) ranges; and
 * names under suffixes reserved for local or private networks (.local mDNS, .home.arpa, .lan,
 * .internal, and Tailscale MagicDNS .ts.net). Other names are refused over http because they
 * can resolve anywhere.
 */
internal fun isValidAiAddress(address: String): Boolean {
    val uri = try {
        URI(address)
    } catch (_: URISyntaxException) {
        return false
    }
    val host = uri.host?.lowercase()?.removePrefix("[")?.removeSuffix("]")?.removeSuffix(".")
    if (host.isNullOrEmpty()) return false
    return when (uri.scheme?.lowercase()) {
        "https" -> true
        "http" -> host == "localhost" || isLocalNetworkLiteral(host) || isLocalNetworkName(host)
        else -> false
    }
}

private val IPV4_LITERAL = Regex("""\d{1,3}(\.\d{1,3}){3}""")

/** Suffixes reserved for local or private networks; a name under one stays off the public Internet. */
private val LOCAL_NETWORK_SUFFIXES = listOf(".local", ".home.arpa", ".lan", ".internal", ".ts.net")

private fun isLocalNetworkName(host: String): Boolean =
    LOCAL_NETWORK_SUFFIXES.any { suffix -> host.endsWith(suffix) && host.length > suffix.length }

/** Whether [host] is an IP literal on this device or a local network; never resolves a name. */
private fun isLocalNetworkLiteral(host: String): Boolean {
    if (!IPV4_LITERAL.matches(host) && ':' !in host) return false
    // A numeric literal is parsed in place by InetAddress, without any lookup.
    val address = try {
        InetAddress.getByName(host)
    } catch (_: UnknownHostException) {
        return false
    }
    if (address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress) return true
    // Carrier-grade NAT (100.64.0.0/10): Tailscale and other overlay networks address peers here.
    val bytes = address.address
    if (address is java.net.Inet4Address && (bytes[0].toInt() and 0xFF) == 100 && (bytes[1].toInt() and 0xC0) == 64) return true
    // IPv6 unique local addresses (fc00::/7) are the private range InetAddress does not name.
    return address is Inet6Address && (address.address[0].toInt() and 0xFE) == 0xFC
}
