package dev.zerotermux.plugins.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Plugin secrets keep one keyspace per plugin id: [AndroidPluginSecrets.read] returns null
 * only when nothing is stored and throws [PluginSecretUnreadable] when a stored value can
 * no longer be opened, while [names] and [unreadable] tell the two states apart without
 * ever handing values to the UI.
 */
class PluginSecretsTest {

    private class MemoryStorage : PluginSecretStorage {
        val values = mutableMapOf<String, String>()
        override fun all(): Map<String, String> = values.toMap()
        override fun get(key: String): String? = values[key]
        override fun put(key: String, value: String) {
            values[key] = value
        }
        override fun remove(key: String) {
            values.remove(key)
        }
    }

    /** Reverses the bytes like the Keystore sealer's stand-in; [broken] makes every open fail. */
    private class ReversingSealer(private val broken: Boolean = false) : PluginSecretSealer {
        override fun seal(plain: ByteArray): ByteArray = plain.reversedArray()
        override fun open(sealed: ByteArray): ByteArray {
            if (broken) throw IllegalStateException("the keystore is unavailable")
            return sealed.reversedArray()
        }
    }

    /** Every operation fails, like a device whose Keystore refuses to seal or open. */
    private class DeadSealer : PluginSecretSealer {
        override fun seal(plain: ByteArray): ByteArray =
            throw IllegalStateException("the keystore is unavailable")
        override fun open(sealed: ByteArray): ByteArray =
            throw IllegalStateException("the keystore is unavailable")
    }

    private fun secrets(
        storage: MemoryStorage = MemoryStorage(),
        sealer: PluginSecretSealer = ReversingSealer(),
    ) = AndroidPluginSecrets(storage, sealer)

    @Test
    fun `read returns null and lists nothing when nothing is stored`() {
        val secrets = secrets()
        assertNull(secrets.read("dev.example.one", "api_key"))
        assertFalse(secrets.has("dev.example.one", "api_key"))
        assertTrue(secrets.names("dev.example.one").isEmpty())
        assertTrue(secrets.unreadable("dev.example.one").isEmpty())
    }

    @Test
    fun `write then read round-trips and reports the name as set`() {
        val storage = MemoryStorage()
        val secrets = secrets(storage)
        secrets.write("dev.example.one", "api_key", "sk-123")
        secrets.write("dev.example.one", "endpoint", "https://example.com")
        secrets.write("dev.example.two", "api_key", "other")

        assertEquals("sk-123", secrets.read("dev.example.one", "api_key"))
        assertEquals("https://example.com", secrets.read("dev.example.one", "endpoint"))
        assertEquals("other", secrets.read("dev.example.two", "api_key"))
        assertTrue(secrets.has("dev.example.one", "api_key"))
        assertEquals(
            setOf("api_key", "endpoint"),
            secrets.names("dev.example.one"),
        )
        assertEquals(setOf("api_key"), secrets.names("dev.example.two"))
        assertTrue(secrets.unreadable("dev.example.one").isEmpty())
        // Stored values are sealed: no plaintext secret reaches the backing file.
        assertTrue(storage.values.values.none { it.contains("sk-123") })
        assertTrue(storage.values.values.none { it.contains("https://example.com") })
    }

    @Test
    fun `write null or empty removes the secret`() {
        val secrets = secrets()
        secrets.write("dev.example.one", "api_key", "sk-123")
        secrets.write("dev.example.one", "api_key", null)
        assertNull(secrets.read("dev.example.one", "api_key"))
        assertTrue(secrets.names("dev.example.one").isEmpty())

        secrets.write("dev.example.one", "api_key", "sk-456")
        secrets.write("dev.example.one", "api_key", "")
        assertNull(secrets.read("dev.example.one", "api_key"))
    }

    @Test
    fun `delete removes one secret and leaves the rest`() {
        val secrets = secrets()
        secrets.write("dev.example.one", "api_key", "sk-123")
        secrets.write("dev.example.one", "endpoint", "https://example.com")
        secrets.delete("dev.example.one", "api_key")
        assertNull(secrets.read("dev.example.one", "api_key"))
        assertEquals("https://example.com", secrets.read("dev.example.one", "endpoint"))
        assertEquals(setOf("endpoint"), secrets.names("dev.example.one"))
        // Deleting an absent name is a no-op.
        secrets.delete("dev.example.one", "missing")
        secrets.delete("dev.example.absent", "api_key")
    }

    @Test
    fun `plugins cannot see each other's secrets`() {
        val secrets = secrets()
        secrets.write("dev.example.one", "api_key", "sk-123")

        assertTrue(secrets.names("dev.example.two").isEmpty())
        assertTrue(secrets.unreadable("dev.example.two").isEmpty())
        assertFalse(secrets.has("dev.example.two", "api_key"))
        assertNull(secrets.read("dev.example.two", "api_key"))

        // The same secret name under another plugin is an independent entry.
        secrets.write("dev.example.two", "api_key", "other")
        assertEquals("sk-123", secrets.read("dev.example.one", "api_key"))
        assertEquals("other", secrets.read("dev.example.two", "api_key"))
    }

    @Test
    fun `plugin ids that share a prefix do not leak into each other`() {
        val secrets = secrets()
        // "dev.example" is a valid plugin id and a string prefix of "dev.example.sub";
        // the "/" key separator keeps their keyspaces apart.
        secrets.write("dev.example", "api_key", "outer")
        secrets.write("dev.example.sub", "api_key", "inner")

        assertEquals(setOf("api_key"), secrets.names("dev.example"))
        assertEquals(setOf("api_key"), secrets.names("dev.example.sub"))
        assertEquals("outer", secrets.read("dev.example", "api_key"))
        assertEquals("inner", secrets.read("dev.example.sub", "api_key"))
    }

    @Test
    fun `deletePlugin removes the whole keyspace and only that plugin's`() {
        val secrets = secrets()
        secrets.write("dev.example.one", "api_key", "sk-123")
        secrets.write("dev.example.one", "endpoint", "https://example.com")
        secrets.write("dev.example.two", "api_key", "other")

        secrets.deletePlugin("dev.example.one")

        assertTrue(secrets.names("dev.example.one").isEmpty())
        assertTrue(secrets.unreadable("dev.example.one").isEmpty())
        assertNull(secrets.read("dev.example.one", "api_key"))
        assertFalse(secrets.has("dev.example.one", "api_key"))
        assertEquals("other", secrets.read("dev.example.two", "api_key"))

        // A second call and an unknown plugin are no-ops.
        secrets.deletePlugin("dev.example.one")
        secrets.deletePlugin("dev.example.absent")
        assertEquals("other", secrets.read("dev.example.two", "api_key"))
    }

    @Test
    fun `a stored value that is not sealed data is unreadable, not absent`() {
        val storage = MemoryStorage()
        val secrets = secrets(storage)
        secrets.write("dev.example.one", "api_key", "sk-123")
        // A lost Keystore key or a damaged blob leaves bytes the sealer cannot open.
        storage.values["dev.example.one/api_key"] = "!!!not-sealed-data!!!"

        assertThrows(PluginSecretUnreadable::class.java) {
            secrets.read("dev.example.one", "api_key")
        }
        assertFalse(secrets.has("dev.example.one", "api_key"))
        assertTrue(secrets.names("dev.example.one").isEmpty())
        assertEquals(setOf("api_key"), secrets.unreadable("dev.example.one"))
    }

    @Test
    fun `a sealer that cannot open marks every stored secret unreadable`() {
        val secrets = secrets(sealer = ReversingSealer(broken = true))
        secrets.write("dev.example.one", "api_key", "sk-123")
        secrets.write("dev.example.one", "endpoint", "https://example.com")

        assertTrue(secrets.names("dev.example.one").isEmpty())
        assertEquals(setOf("api_key", "endpoint"), secrets.unreadable("dev.example.one"))
        assertFalse(secrets.has("dev.example.one", "api_key"))
        assertThrows(PluginSecretUnreadable::class.java) {
            secrets.read("dev.example.one", "api_key")
        }
    }

    @Test
    fun `writing again repairs an unreadable secret`() {
        val storage = MemoryStorage()
        val secrets = secrets(storage)
        secrets.write("dev.example.one", "api_key", "old")
        storage.values["dev.example.one/api_key"] = "junk"

        secrets.write("dev.example.one", "api_key", "new")

        assertEquals("new", secrets.read("dev.example.one", "api_key"))
        assertEquals(setOf("api_key"), secrets.names("dev.example.one"))
        assertTrue(secrets.unreadable("dev.example.one").isEmpty())
    }

    @Test
    fun `a sealer that cannot seal fails the write and stores nothing`() {
        val storage = MemoryStorage()
        val secrets = secrets(storage, DeadSealer())

        assertThrows(IllegalStateException::class.java) {
            secrets.write("dev.example.one", "api_key", "sk-123")
        }
        assertTrue(storage.values.isEmpty())
        assertNull(secrets.read("dev.example.one", "api_key"))
    }

    @Test
    fun `invalid plugin ids and secret names are rejected`() {
        val storage = MemoryStorage()
        val secrets = secrets(storage)

        listOf("", "ab", "no-dot", "Dev.Example", "-dev.example", "dev example.com").forEach { id ->
            assertThrows(IllegalArgumentException::class.java) {
                secrets.write(id, "api_key", "sk-123")
            }
            assertThrows(IllegalArgumentException::class.java) {
                secrets.names(id)
            }
            assertThrows(IllegalArgumentException::class.java) {
                secrets.deletePlugin(id)
            }
        }

        listOf("", "API_KEY", "api key", "api.key", "api/key", "密钥", "a".repeat(101)).forEach { name ->
            assertThrows(IllegalArgumentException::class.java) {
                secrets.write("dev.example.one", name, "sk-123")
            }
            assertThrows(IllegalArgumentException::class.java) {
                secrets.read("dev.example.one", name)
            }
            assertThrows(IllegalArgumentException::class.java) {
                secrets.delete("dev.example.one", name)
            }
        }
        assertTrue(storage.values.isEmpty())
    }

    @Test
    fun `boundary names and ids are accepted`() {
        val secrets = secrets()
        secrets.write("a.b", "a", "v")
        secrets.write("dev.example.one", "a".repeat(100), "v")
        secrets.write("dev.example.one", "0-9_x-y", "v")

        assertEquals("v", secrets.read("a.b", "a"))
        assertEquals(setOf("a".repeat(100), "0-9_x-y"), secrets.names("dev.example.one"))
    }
}
