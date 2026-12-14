package dev.zerotermux.plugins

import dev.zerotermux.environment.OsReleaseInfo
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.plugins.data.PluginScriptProtocol
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PluginProtocolWireupTest {

    @Test
    fun `terminal context encodes cursorBlink, scrollbackLines and bellVibrate`() {
        val req = PluginRequest(
            kind = PluginKind.Action,
            locale = "en-US",
            environment = PluginEnvironmentInfo(1L, OsReleaseInfo.EMPTY, RuntimeKind.PRoot, root = true),
            terminal = PluginTerminalContext(
                colorScheme = PluginTerminalColors(0xFFFFFFFF.toInt(), 0xFF000000.toInt(), null, List(16) { 0xFF111111.toInt() }),
                extraKeys = listOf(listOf("ESC")),
                fontSize = 14,
                cursorBlink = false,
                scrollbackLines = 2000,
                bellVibrate = true,
            ),
        )
        val encoded = JSONObject(PluginScriptProtocol.encodeRequest(req))
        val term = encoded.getJSONObject("terminal")
        assertEquals(false, term.getBoolean("cursorBlink"))
        assertEquals(2000, term.getInt("scrollbackLines"))
        assertEquals(true, term.getBoolean("bellVibrate"))

        val env = PluginScriptProtocol.environmentVariables(req)
        assertEquals("0", env["ZT_TERMINAL_CURSOR_BLINK"])
        assertEquals("2000", env["ZT_TERMINAL_SCROLLBACK_LINES"])
        assertEquals("1", env["ZT_TERMINAL_BELL_VIBRATE"])
    }

    @Test
    fun `decodeTerminalStatus accepts valid status lines and rejects malformed ones`() {
        val withAction = PluginScriptProtocol.decodeTerminalStatus("""{"status":"VNC :1","action":"open-vnc"}""")
        assertNotNull(withAction)
        assertEquals("VNC :1", withAction?.status)
        assertEquals("open-vnc", withAction?.action)

        val statusOnly = PluginScriptProtocol.decodeTerminalStatus("""{"status":"Idle","action":null}""")
        assertNotNull(statusOnly)
        assertEquals("Idle", statusOnly?.status)
        assertNull(statusOnly?.action)

        assertNull(PluginScriptProtocol.decodeTerminalStatus("""{"action":"open"}"""))
        assertNull(PluginScriptProtocol.decodeTerminalStatus("""{"status":123}"""))
        assertNull(PluginScriptProtocol.decodeTerminalStatus("""{"status":"ok","action":42}"""))
        assertNull(PluginScriptProtocol.decodeTerminalStatus("""not json"""))
    }

    @Test
    fun `hook kinds have 10s default timeout and terminalStatus has none`() {
        assertEquals(10_000L, PluginScriptProtocol.defaultTimeoutMs(PluginKind.HookEnvironmentCreated))
        assertEquals(10_000L, PluginScriptProtocol.defaultTimeoutMs(PluginKind.HookEnvironmentBeforeStart))
        assertEquals(10_000L, PluginScriptProtocol.defaultTimeoutMs(PluginKind.HookEnvironmentStarted))
        assertEquals(10_000L, PluginScriptProtocol.defaultTimeoutMs(PluginKind.HookEnvironmentBeforeStop))
        assertEquals(10_000L, PluginScriptProtocol.defaultTimeoutMs(PluginKind.HookSessionOpened))
        assertNull(PluginScriptProtocol.defaultTimeoutMs(PluginKind.TerminalStatus))
        assertNull(PluginScriptProtocol.defaultTimeoutMs(PluginKind.Call))
    }
}
