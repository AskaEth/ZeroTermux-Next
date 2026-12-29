package dev.zerotermux.sync.data

import dev.zerotermux.environment.data.FakePreferences
import dev.zerotermux.ssh.SshConnectException
import dev.zerotermux.ssh.SshKey
import dev.zerotermux.ssh.SshKeyOrigin
import dev.zerotermux.ssh.SshKeyType
import dev.zerotermux.sync.AutoSync
import dev.zerotermux.sync.SyncAppConfig
import dev.zerotermux.sync.SyncConfiguration
import dev.zerotermux.sync.SyncConflictChoice
import dev.zerotermux.sync.SyncConflictRequest
import dev.zerotermux.sync.SyncFailure
import dev.zerotermux.sync.SyncKeyMaterial
import dev.zerotermux.sync.SyncMethod
import dev.zerotermux.sync.SyncOutcome
import dev.zerotermux.sync.SyncPlan
import dev.zerotermux.sync.targetKey
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * End-to-end runs of [SyncEngine] against in-memory destinations: the baseline is kept per
 * sync target, so a destination never synced before starts from "no baseline" and switching
 * back does not resurrect the baseline of a target that has since been replaced.
 */
class SyncEngineTest {

    private lateinit var root: File
    private lateinit var baselineStore: SyncBaselineStore
    private lateinit var settings: LocalSyncSettings
    private lateinit var engine: SyncEngine

    private val configA = SyncConfiguration(SyncMethod.WebDav, "https://a.example.com/dav")
    private val configB = SyncConfiguration(SyncMethod.WebDav, "https://b.example.com/dav")

    private val remotes = mutableMapOf<String, MemoryStore>()
    private var localConfig = SyncAppConfig()
    private var importedConfig: SyncAppConfig? = null
    private var sawConflicts: SyncConflictRequest? = null
    private var lastPlan: SyncPlan? = null
    private var passphrase: String? = null
    private var passphraseRequests = 0
    private var localKeys = emptyList<SyncKeyMaterial>()
    private var importKeysFailure = false
    private val appliedOrder = mutableListOf<String>()
    private var clock = 1_000L
    private var storeFailure: SshConnectException? = null
    private var openFailure: SshConnectException? = null
    private var writeFault: (SyncObject) -> SyncException? = { null }
    private var beforeWrite: (suspend (SyncObject, SyncFileStore) -> Unit)? = null
    private var localWriteLock: suspend (suspend () -> Unit) -> Unit = { it() }

    @Before
    fun setUp() {
        root = Files.createTempDirectory("sync-engine-test").toFile()
        baselineStore = SyncBaselineStore(File(root, "baselines"))
        settings = LocalSyncSettings(FakePreferences(emptyMap()))
        engine = newEngine()
    }

    private fun newEngine() = SyncEngine(
        settings = settings,
        baselineStore = baselineStore,
        snapshotStore = SyncSnapshotStore(File(root, "snapshots")),
        exportConfig = { localConfig },
        importConfig = {
            appliedOrder += "config"
            importedConfig = it
            localConfig = it
        },
        exportKeys = { localKeys },
        importKeys = {
            check(!importKeysFailure)
            appliedOrder += "keys"
            localKeys = it
        },
        requestPassphrase = {
            passphraseRequests++
            passphrase
        },
        openStore = { config ->
            openFailure?.let { throw it }
            remoteFor(config)
        },
        openAutoStore = { config ->
            openFailure?.let { throw it }
            remoteFor(config)
        },
        now = { clock },
        withLocalWriteLock = { block -> localWriteLock(block) },
    )

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun remoteFor(config: SyncConfiguration): SyncFileStore {
        val store = remotes.getOrPut(config.targetKey()) { MemoryStore() }
        val base: SyncFileStore = storeFailure?.let { FailingWrites(store, it) } ?: store
        return object : SyncFileStore by base {
            override suspend fun write(obj: SyncObject, data: ByteArray, expect: SyncExpectation) {
                writeFault(obj)?.let { throw it }
                beforeWrite?.invoke(obj, base)
                base.write(obj, data, expect)
            }
        }
    }

    /**
     * One simulated device: its own settings, baseline and snapshot stores but the same
     * [remotes] map, so two devices can point at one destination like two phones would.
     * [clock] is the device's mutable time source — the automatic check's 24-hour gate only
     * opens once it moves past the last success.
     */
    private inner class Device(name: String) {
        val settings = LocalSyncSettings(FakePreferences(emptyMap()))
        var clock = 1_000L
        var config: SyncAppConfig = SyncAppConfig()
        var keys = emptyList<SyncKeyMaterial>()
        val engine = SyncEngine(
            settings = settings,
            baselineStore = SyncBaselineStore(File(root, "baselines-$name")),
            snapshotStore = SyncSnapshotStore(File(root, "snapshots-$name")),
            exportConfig = { config },
            importConfig = { incoming ->
                // Mirrors SshHostSync.import: a synced keyId naming a key this device does
                // not hold is dropped, so the host asks for a sign-in method again.
                val held = keys.mapTo(HashSet()) { it.key.id }
                val hosts = incoming.sshHostsJson?.let { raw ->
                    JSONArray(raw).also { array ->
                        for (index in 0 until array.length()) {
                            val entry = array.optJSONObject(index) ?: continue
                            val keyId = entry.optString("keyId")
                            if (keyId.isNotBlank() && keyId !in held) entry.remove("keyId")
                        }
                    }.toString()
                }
                config = incoming.copy(sshHostsJson = hosts)
            },
            exportKeys = { keys },
            importKeys = { keys = it },
            requestPassphrase = { passphrase },
            openStore = { config -> remoteFor(config) },
            openAutoStore = { config -> remoteFor(config) },
            now = { clock },
        )
    }

    private fun baselineFiles(): Int =
        File(root, "baselines").listFiles()?.size ?: 0

    private fun hostsJson(vararg entries: String): String =
        JSONArray(entries.map { JSONObject(it) }).toString()

    private fun host(id: String, name: String = id, keyId: String? = null): String =
        if (keyId == null) {
            """{"id":"$id","name":"$name","address":"10.0.0.$id"}"""
        } else {
            """{"id":"$id","name":"$name","address":"10.0.0.$id",""" +
                """"authentication":"Key","keyId":"$keyId"}"""
        }

    private fun hostIds(json: String?): Set<String> {
        val array = JSONArray(json ?: "[]")
        return (0 until array.length()).mapTo(HashSet()) { array.getJSONObject(it).getString("id") }
    }

    private fun config(hostsJson: String?) = SyncAppConfig(sshHostsJson = hostsJson)

    @Test(timeout = 60_000)
    fun `wrong restore passphrase still imports the remote configuration`() = runBlocking {
        val previousKeys = listOf(key("local"))
        localKeys = previousKeys
        val remoteConfig = config(hostsJson(host("h1")))
        seedRemote(remoteConfig)
        passphrase = "wrong passphrase"

        restore()

        assertEquals(remoteConfig, importedConfig)
        assertEquals(previousKeys, localKeys)
        assertEquals(SyncOutcome.Failed(SyncFailure.Passphrase), engine.status.value.outcome)
        assertTrue(engine.status.value.keysSkippedForPassphrase)

        passphrase = "correct passphrase"
        restore()
        assertEquals(2, passphraseRequests)
        assertEquals(SyncOutcome.Restored, engine.status.value.outcome)
        assertFalse(engine.status.value.keysSkippedForPassphrase)
        assertEquals(listOf("remote"), localKeys.map { it.key.id })
        // The wholesale restore deleted the local-only key; the plan named it up front.
        assertEquals(listOf("local"), lastPlan?.keysRemoved)
    }

    @Test(timeout = 60_000)
    fun `upload with a formerly valid passphrase leaves both remote files untouched`() = runBlocking {
        settings.save(configA)
        assertNull(engine.setSyncPassphrase("previous passphrase"))
        val envelope = seedRemote()
        localKeys = listOf(key("local"))
        localConfig = config(hostsJson(host("local")))

        assertEquals(SyncOutcome.Failed(SyncFailure.Passphrase), runSync())
        assertArrayEquals(envelope, remoteFor(configA).read(SyncObject.Keys)!!.data)
        assertEquals(SyncAppConfig(), SyncFileCodec.decodeConfig(remoteFor(configA).read(SyncObject.Config)!!.data))
    }

    @Test(timeout = 60_000)
    fun `setting verifies the remote and rotating re-seals only with the correct old passphrase`() = runBlocking {
        val previous = seedRemote()
        settings.setKeySyncEnabled(false)
        assertEquals(SyncFailure.Passphrase, engine.setSyncPassphrase("wrong passphrase"))
        assertFalse(settings.keySyncEnabled.value)
        assertNull(engine.setSyncPassphrase("correct passphrase"))
        assertEquals(SyncFailure.Passphrase, engine.changeSyncPassphrase("wrong passphrase", "new passphrase"))
        assertArrayEquals(previous, remoteFor(configA).read(SyncObject.Keys)!!.data)

        assertNull(engine.changeSyncPassphrase("correct passphrase", "new passphrase"))
        val updated = remoteFor(configA).read(SyncObject.Keys)!!.data
        assertArrayEquals(SyncCipher.open(previous, "correct passphrase"), SyncCipher.open(updated, "new passphrase"))
        val oldFailure = runCatching { SyncCipher.open(updated, "correct passphrase") }.exceptionOrNull()
        assertEquals(SyncFailure.Passphrase, (oldFailure as SyncException).failure)
        assertEquals(SyncOutcome.Synced, runSync())
        assertEquals(0, passphraseRequests)
    }

    @Test(timeout = 60_000)
    fun `the next sync takes remote keys after an incomplete restore even after restart`() = runBlocking {
        val envelope = seedRemote()
        localKeys = listOf(key("stale"))
        passphrase = "correct passphrase"
        importKeysFailure = true
        restore()
        assertEquals(SyncOutcome.Failed(SyncFailure.Local), engine.status.value.outcome)
        assertEquals(listOf("stale"), localKeys.map { it.key.id })

        importKeysFailure = false
        engine = newEngine()
        assertEquals(SyncOutcome.Synced, runSync())
        assertArrayEquals(envelope, remoteFor(configA).read(SyncObject.Keys)!!.data)
        assertEquals(listOf("remote"), localKeys.map { it.key.id })
        assertFalse(baselineStore.read(configA)!!.keyRestorePending)
    }

    @Test(timeout = 60_000)
    fun `the next sync never uploads stale keys skipped due to a wrong passphrase`() = runBlocking {
        val envelope = seedRemote()
        localKeys = listOf(key("stale"))
        passphrase = "wrong passphrase"
        restore()

        passphrase = "correct passphrase"
        assertEquals(SyncOutcome.Synced, runSync())
        assertEquals(2, passphraseRequests)
        assertArrayEquals(envelope, remoteFor(configA).read(SyncObject.Keys)!!.data)
        assertEquals(listOf("remote"), localKeys.map { it.key.id })
    }

    /** Answers each pending plan or conflict request, local side first, until [job] ends. */
    private suspend fun answerUntilDone(job: kotlinx.coroutines.Deferred<*>) {
        while (!job.isCompleted) {
            engine.plan.value?.let { engine.confirmPlan() }
            engine.conflicts.value?.let { request ->
                engine.resolveConflicts(request.conflicts.associate { it.key to SyncConflictChoice.Local })
            }
            delay(5)
        }
        job.await()
    }

    private suspend fun restore() {
        coroutineScope {
            lastPlan = null
            val restored = async { engine.restoreRemote() }
            val confirmed = async {
                engine.plan.filterNotNull().first().also { lastPlan = it }
                engine.confirmPlan()
            }
            restored.await()
            confirmed.cancel()
        }
    }

    private suspend fun seedRemote(remoteConfig: SyncAppConfig = SyncAppConfig()): ByteArray {
        settings.save(configA)
        settings.setKeySyncEnabled(true)
        val remote = remoteFor(configA)
        val envelope = SyncCipher.seal(
            SyncFileCodec.encodeKeys(listOf(key("remote"))), "correct passphrase",
        )
        remote.write(SyncObject.Config, SyncFileCodec.encodeConfig(remoteConfig), SyncExpectation.Absent)
        remote.write(SyncObject.Keys, envelope, SyncExpectation.Absent)
        return envelope
    }

    private fun key(id: String, name: String = id) = SyncKeyMaterial(
        SshKey(id, name, SshKeyType.Ed25519, SshKeyOrigin.Imported, false, 1L, blob = "blob-$id"),
        byteArrayOf(id.length.toByte()),
    )
    /**
     * Runs one manual sync to its end, answering the confirmation or conflict dialog the
     * moment it appears; conflicts are always resolved for the local side.
     */
    private suspend fun runSync(target: SyncEngine = engine): SyncOutcome = coroutineScope {
        sawConflicts = null
        lastPlan = null
        val job = async { target.syncNow() }
        while (!job.isCompleted) {
            target.plan.value?.let {
                lastPlan = it
                target.confirmPlan()
            }
            target.conflicts.value?.let { request ->
                sawConflicts = request
                target.resolveConflicts(
                    request.conflicts.associate { it.key to SyncConflictChoice.Local },
                )
            }
            delay(5)
        }
        job.await()
        target.status.value.outcome ?: error("the sync ended without an outcome")
    }

    @Test(timeout = 60_000)
    fun `the baseline follows the sync target`() = runBlocking {
        localConfig = config(hostsJson(host("h1", name = "one")))
        settings.save(configA)

        // First sync to A uploads and leaves A's baseline behind.
        assertEquals(SyncOutcome.Synced, runSync())
        assertNotNull(remoteFor(configA).read(SyncObject.Config))
        assertNotNull(baselineStore.read(configA))
        assertEquals(1, baselineFiles())

        // The same local config syncs to the empty target B; A's baseline is gone.
        settings.save(configB)
        assertEquals(SyncOutcome.Synced, runSync())
        assertNotNull(remoteFor(configB).read(SyncObject.Config))
        assertNull(baselineStore.read(configA))
        assertNotNull(baselineStore.read(configB))
        assertEquals(1, baselineFiles())

        // Back on A the baseline is gone, so the run merges against an empty one: the same
        // host edited differently on both sides is a first-sync conflict, not a silent win.
        localConfig = config(hostsJson(host("h1", name = "local-edit")))
        settings.save(configA)
        assertEquals(SyncOutcome.Synced, runSync())
        val request = sawConflicts
        assertNotNull(request)
        assertTrue(request!!.conflicts.any { it.key == "hosts:h1" })
        val written = SyncFileCodec.decodeConfig(
            remoteFor(configA).read(SyncObject.Config)!!.data,
        )
        assertEquals(setOf("h1"), hostIds(written.sshHostsJson))
        assertEquals(
            "local-edit",
            JSONArray(written.sshHostsJson).getJSONObject(0).getString("name"),
        )
        assertEquals(1, baselineFiles())
    }

    @Test(timeout = 60_000)
    fun `a never-synced target with remote content merges against an empty baseline`() = runBlocking {
        // Remote C already holds h2; this device holds h1 and has no baseline for C.
        val configC = SyncConfiguration(SyncMethod.WebDav, "https://c.example.com/dav")
        remoteFor(configC).write(
            SyncObject.Config,
            SyncFileCodec.encodeConfig(
                config(hostsJson(host("h2", name = "remote"))),
            ),
            SyncExpectation.Absent,
        )
        localConfig = config(hostsJson(host("h1", name = "local")))
        settings.save(configC)

        assertEquals(SyncOutcome.Synced, runSync())
        assertNull(sawConflicts)
        // First-sync merge is a union: the local import and the remote write both carry h1+h2.
        assertEquals(setOf("h1", "h2"), hostIds(importedConfig?.sshHostsJson))
        val written = SyncFileCodec.decodeConfig(
            remoteFor(configC).read(SyncObject.Config)!!.data,
        )
        assertEquals(setOf("h1", "h2"), hostIds(written.sshHostsJson))
    }

    @Test(timeout = 60_000)
    fun `auto sync reports a remote another device changed instead of uploading over it`() = runBlocking {
        val deviceA = Device("a")
        val deviceB = Device("b")
        deviceA.settings.save(configA)
        deviceB.settings.save(configA)
        deviceA.settings.setAutoSyncEnabled(true)

        // Both devices sync the shared destination once; B's run merges its host in.
        deviceA.config = config(hostsJson(host("h-a", name = "a")))
        assertEquals(SyncOutcome.Synced, runSync(deviceA.engine))
        deviceB.config = config(hostsJson(host("h-b", name = "b")))
        assertEquals(SyncOutcome.Synced, runSync(deviceB.engine))

        // A edits its configuration and the automatic check runs after the interval.
        deviceA.config = config(hostsJson(host("h-a", name = "a-edit"), host("h-a2", name = "a2")))
        deviceA.clock = 1_000L + AutoSync.INTERVAL_MS + 1
        deviceA.engine.autoSync()

        // The remote still holds exactly what B's sync left; A's edit never left the device.
        assertEquals(SyncOutcome.RemoteNewer, deviceA.engine.status.value.outcome)
        val remote = SyncFileCodec.decodeConfig(
            remoteFor(configA).read(SyncObject.Config)!!.data,
        )
        assertEquals(setOf("h-a", "h-b"), hostIds(remote.sshHostsJson))
        val names = JSONArray(remote.sshHostsJson).let { array ->
            (0 until array.length()).map { array.getJSONObject(it).getString("name") }
        }
        assertEquals(setOf("a", "b"), names.toSet())
        assertEquals(setOf("h-a", "h-a2"), hostIds(deviceA.config.sshHostsJson))
    }

    @Test(timeout = 60_000)
    fun `first sync unions the key sets instead of dropping local keys`() = runBlocking {
        settings.save(configA)
        settings.setKeySyncEnabled(true)
        passphrase = "correct passphrase"
        localKeys = listOf(key("local"))
        seedRemote()

        assertEquals(SyncOutcome.Synced, runSync())

        // The first sync merges against an empty baseline, so both keys survive on both sides.
        assertEquals(setOf("local", "remote"), localKeys.map { it.key.id }.toSet())
        val remoteKeys = SyncFileCodec.decodeKeys(
            SyncCipher.open(remoteFor(configA).read(SyncObject.Keys)!!.data, "correct passphrase"),
        )
        assertEquals(setOf("local", "remote"), remoteKeys.map { it.key.id }.toSet())
        assertTrue(lastPlan?.keysRemoved.isNullOrEmpty())
    }

    @Test(timeout = 60_000)
    fun `the plan names the local keys a sync deletes`() = runBlocking {
        settings.save(configA)
        settings.setKeySyncEnabled(true)
        passphrase = "correct passphrase"
        localKeys = listOf(key("k1", name = "first-key"))
        assertEquals(SyncOutcome.Synced, runSync())

        // Another device deleted k1 on the remote: rewrite the keys file without it.
        val remote = remoteFor(configA)
        val current = remote.read(SyncObject.Keys)!!
        remote.write(
            SyncObject.Keys,
            SyncCipher.seal(SyncFileCodec.encodeKeys(emptyList()), "correct passphrase"),
            SyncExpectation.Match(current.version),
        )

        assertEquals(SyncOutcome.Synced, runSync())

        assertEquals(listOf("first-key"), lastPlan?.keysRemoved)
        assertTrue(localKeys.isEmpty())
    }

    @Test(timeout = 60_000)
    fun `the conflict request names keys the remote deleted while others are contested`() = runBlocking {
        settings.save(configA)
        settings.setKeySyncEnabled(true)
        passphrase = "correct passphrase"
        localKeys = listOf(key("k1", name = "first-key"), key("k2", name = "second-key"))
        assertEquals(SyncOutcome.Synced, runSync())

        // The remote dropped k1 outright and changed k2; this device changed k2 its own way.
        localKeys = listOf(key("k1", name = "first-key"), key("k2", name = "local-edit"))
        val remote = remoteFor(configA)
        val current = remote.read(SyncObject.Keys)!!
        remote.write(
            SyncObject.Keys,
            SyncCipher.seal(
                SyncFileCodec.encodeKeys(listOf(key("k2", name = "remote-edit"))),
                "correct passphrase",
            ),
            SyncExpectation.Match(current.version),
        )

        assertEquals(SyncOutcome.Synced, runSync())

        // k2 is a conflict the person resolves; k1's deletion needs no answer, only the warning.
        val request = sawConflicts
        assertNotNull(request)
        assertTrue(request!!.conflicts.any { it.key == "keys:k2" })
        assertEquals(listOf("first-key"), request.keysRemoved)
        assertEquals(listOf("k2"), localKeys.map { it.key.id })
    }

    @Test(timeout = 60_000)
    fun `a keys file with an unreadable entry fails the run and touches nothing`() = runBlocking {
        settings.save(configA)
        settings.setKeySyncEnabled(true)
        passphrase = "correct passphrase"
        localKeys = listOf(key("local"))
        val remote = remoteFor(configA)
        remote.write(
            SyncObject.Config,
            SyncFileCodec.encodeConfig(SyncAppConfig()),
            SyncExpectation.Absent,
        )
        val plain = JSONObject()
            .put(
                "keys",
                JSONArray()
                    .put(JSONObject().put("id", "remote").put("type", "Ed25519").put("material", "a2V5"))
                    .put(JSONObject().put("id", "broken")),
            )
            .toString()
            .toByteArray()
        val envelope = SyncCipher.seal(plain, "correct passphrase")
        remote.write(SyncObject.Keys, envelope, SyncExpectation.Absent)

        assertEquals(SyncOutcome.Failed(SyncFailure.Format), runSync())

        // Nothing was applied and nothing was written back over the corrupt file.
        assertEquals(listOf("local"), localKeys.map { it.key.id })
        assertArrayEquals(envelope, remote.read(SyncObject.Keys)!!.data)
    }

    @Test(timeout = 60_000)
    fun `keys land before the configuration that can reference them`() = runBlocking {
        settings.save(configA)
        settings.setKeySyncEnabled(true)
        passphrase = "correct passphrase"
        localKeys = listOf(key("local"))
        localConfig = config(hostsJson(host("h-local", name = "local")))
        seedRemote(config(hostsJson(host("h-remote", name = "remote"))))

        assertEquals(SyncOutcome.Synced, runSync())

        // A synced host may name a synced key; the key set must be in place first.
        assertEquals(listOf("keys", "config"), appliedOrder)
    }

    @Test(timeout = 60_000)
    fun `a server refusal during the write fails as remote, not a local error`() = runBlocking {
        settings.save(configA)
        localConfig = config(hostsJson(host("h1")))
        // The SFTP store reports a refused request as SshConnectException; the run must
        // classify it by kind instead of letting it land on the local catch-all.
        storeFailure = SshConnectException(SshConnectException.Kind.Session, "FAILURE: rename refused")

        assertEquals(SyncOutcome.Failed(SyncFailure.Remote), runSync())
    }

    @Test(timeout = 60_000)
    fun `a permission refusal during the write fails as write-denied`() = runBlocking {
        settings.save(configA)
        localConfig = config(hostsJson(host("h1")))
        storeFailure = SshConnectException(
            SshConnectException.Kind.PermissionDenied,
            "PERMISSION_DENIED: permission denied",
        )

        assertEquals(SyncOutcome.Failed(SyncFailure.WriteDenied), runSync())
    }

    @Test(timeout = 60_000)
    fun `first sync to an empty destination creates the remote and succeeds`() = runBlocking {
        settings.save(configA)
        localConfig = config(hostsJson(host("h1", name = "local")))

        // No baseline and no remote objects: the run creates the collection and uploads.
        assertEquals(SyncOutcome.Synced, runSync())
        val written = SyncFileCodec.decodeConfig(
            remoteFor(configA).read(SyncObject.Config)!!.data,
        )
        assertEquals(setOf("h1"), hostIds(written.sshHostsJson))
    }

    @Test(timeout = 60_000)
    fun `an automatic run classifies a dropped connection as network`() = runBlocking {
        settings.save(configA)
        settings.setAutoSyncEnabled(true)
        localConfig = config(hostsJson(host("h1")))
        storeFailure = SshConnectException(SshConnectException.Kind.Connect, "the SFTP connection failed")
        clock = 1_000L + AutoSync.INTERVAL_MS + 1

        engine.autoSync()

        assertEquals(SyncOutcome.Failed(SyncFailure.Network), engine.status.value.outcome)
    }

    @Test(timeout = 60_000)
    fun `sync re-merges and re-confirms when a key is created while awaiting confirmation`() = runBlocking {
        settings.save(configA)
        settings.setKeySyncEnabled(true)
        passphrase = "correct passphrase"
        localKeys = listOf(key("k1"))
        seedRemote(config(hostsJson(host("h-remote"))))

        coroutineScope {
            val job = async { engine.syncNow() }
            val firstPlan = engine.plan.filterNotNull().first()
            assertEquals(setOf("k1", "remote").size, firstPlan.keysIncoming)

            // A key is created on the device while the confirmation waits.
            localKeys = listOf(key("k1"), key("created-while-waiting"))
            engine.confirmPlan()

            // The sync merges again and asks again, and the new plan includes the new key.
            // The flow goes null and straight to the next value; a StateFlow collector may never
            // see the null in between, so wait for a value that is not the first one.
            val secondPlan = engine.plan.filterNotNull().first { it !== firstPlan }
            assertEquals(3, secondPlan.keysIncoming)
            assertEquals(3, secondPlan.keysOutgoing)
            engine.confirmPlan()
            job.await()
        }

        assertEquals(SyncOutcome.Synced, engine.status.value.outcome)
        assertEquals(setOf("k1", "remote", "created-while-waiting"), localKeys.map { it.key.id }.toSet())
        val remoteKeys = SyncFileCodec.decodeKeys(
            SyncCipher.open(remoteFor(configA).read(SyncObject.Keys)!!.data, "correct passphrase"),
        )
        assertEquals(setOf("k1", "remote", "created-while-waiting"), remoteKeys.map { it.key.id }.toSet())
    }

    @Test(timeout = 60_000)
    fun `sync re-merges and re-confirms when config changes while awaiting confirmation`() = runBlocking {
        settings.save(configA)
        localConfig = config(hostsJson(host("h1")))
        remoteFor(configA).write(
            SyncObject.Config,
            SyncFileCodec.encodeConfig(config(hostsJson(host("h2")))),
            SyncExpectation.Absent,
        )

        coroutineScope {
            val job = async { engine.syncNow() }
            engine.plan.filterNotNull().first()

            // The device's config changes while the confirmation waits.
            localConfig = config(hostsJson(host("h1"), host("h3")))
            engine.confirmPlan()

            // The sync merges again and asks again. The second plan equals the first, and a
            // StateFlow does not emit an equal value to a collector that missed the null in
            // between, so the second prompt cannot be waited for: answer whatever is pending
            // until the run ends. An answer to a stale prompt is a no-op. That the change was
            // merged is checked by the final state below.
            answerUntilDone(job)
        }

        assertEquals(SyncOutcome.Synced, engine.status.value.outcome)
        assertEquals(setOf("h1", "h2", "h3"), hostIds(localConfig.sshHostsJson))
        val remote = SyncFileCodec.decodeConfig(remoteFor(configA).read(SyncObject.Config)!!.data)
        assertEquals(setOf("h1", "h2", "h3"), hostIds(remote.sshHostsJson))
    }

    @Test(timeout = 60_000)
    fun `restore re-computes plan and re-confirms when local keys or config change while awaiting confirmation`() = runBlocking {
        settings.save(configA)
        settings.setKeySyncEnabled(true)
        passphrase = "correct passphrase"
        localKeys = listOf(key("k1"))
        localConfig = config(hostsJson(host("h1")))
        seedRemote(config(hostsJson(host("h-remote"))))

        coroutineScope {
            val job = async { engine.restoreRemote() }
            val firstPlan = engine.plan.filterNotNull().first()
            assertEquals(listOf("k1"), firstPlan.keysRemoved)

            // A key is created and the config changed while the confirmation waits.
            localKeys = listOf(key("k1"), key("created-while-waiting"))
            localConfig = config(hostsJson(host("h1"), host("h2")))
            engine.confirmPlan()

            // The flow goes null and straight to the next value; a StateFlow collector may never
            // see the null in between, so wait for a value that is not the first one.
            val secondPlan = engine.plan.filterNotNull().first { it !== firstPlan }
            assertEquals(listOf("k1", "created-while-waiting"), secondPlan.keysRemoved)
            engine.confirmPlan()
            job.await()
        }

        assertEquals(SyncOutcome.Restored, engine.status.value.outcome)
        assertEquals(listOf("remote"), localKeys.map { it.key.id })
        assertEquals(setOf("h-remote"), hostIds(localConfig.sshHostsJson))
    }

    @Test(timeout = 60_000)
    fun `sync re-merges when local config changes while awaiting conflict resolution`() = runBlocking {
        settings.save(configA)
        localConfig = config(hostsJson(host("h1", name = "local")))
        remoteFor(configA).write(
            SyncObject.Config,
            SyncFileCodec.encodeConfig(config(hostsJson(host("h1", name = "remote")))),
            SyncExpectation.Absent,
        )

        coroutineScope {
            val job = async { engine.syncNow() }
            val firstConflicts = engine.conflicts.filterNotNull().first()
            assertTrue(firstConflicts.conflicts.any { it.key == "hosts:h1" })

            // Host h2 is added on the device while the conflict waits.
            localConfig = config(hostsJson(host("h1", name = "local"), host("h2", name = "added")))
            engine.resolveConflicts(firstConflicts.conflicts.associate { it.key to SyncConflictChoice.Local })

            // The second request equals the first, which a StateFlow does not emit again to a
            // collector that missed the null in between: answer until the run ends instead.
            answerUntilDone(job)
        }

        assertEquals(SyncOutcome.Synced, engine.status.value.outcome)
        assertEquals(setOf("h1", "h2"), hostIds(localConfig.sshHostsJson))
        val remote = SyncFileCodec.decodeConfig(remoteFor(configA).read(SyncObject.Config)!!.data)
        assertEquals(setOf("h1", "h2"), hostIds(remote.sshHostsJson))
    }

    @Test(timeout = 60_000)
    fun `sync holds local write lock across re-read and apply so concurrent key creation is not overwritten`() = runBlocking {
        settings.save(configA)
        settings.setKeySyncEnabled(true)
        passphrase = "correct passphrase"
        localKeys = listOf(key("k1"))
        seedRemote(config(hostsJson(host("h-remote"))))

        val lockMutex = kotlinx.coroutines.sync.Mutex()
        var injectedBeforeFirstApply = false
        localWriteLock = { block ->
            lockMutex.withLock {
                if (!injectedBeforeFirstApply) {
                    injectedBeforeFirstApply = true
                    // A key is created after the confirmation, just before the local write lock is taken.
                    localKeys = localKeys + key("created-before-lock")
                }
                block()
            }
        }
        engine = newEngine()

        assertEquals(SyncOutcome.Synced, runSync())
        assertEquals(
            setOf("k1", "remote", "created-before-lock"),
            localKeys.map { it.key.id }.toSet(),
        )
    }

    @Test(timeout = 60_000)
    fun `a failed keys write after the config write keeps the baseline and converges on retry`() = runBlocking {
        settings.save(configA)
        settings.setKeySyncEnabled(true)
        passphrase = "correct passphrase"
        localKeys = listOf(key("k1"))
        localConfig = config(hostsJson(host("h1")))
        assertEquals(SyncOutcome.Synced, runSync())
        val before = baselineStore.read(configA)!!

        // The run writes config.json first and keys.ztenc second; the second write dies.
        localKeys = listOf(key("k1"), key("k2"))
        localConfig = config(hostsJson(host("h1"), host("h2")))
        writeFault = { obj ->
            if (obj == SyncObject.Keys) SyncException(SyncFailure.Network, "the connection dropped") else null
        }

        assertEquals(SyncOutcome.Failed(SyncFailure.Network), runSync())

        // The config half landed remotely, but the run failed before the local apply, so
        // the baseline must still describe the pre-run exchange.
        assertEquals(before, baselineStore.read(configA))
        val remoteConfig = SyncFileCodec.decodeConfig(
            remoteFor(configA).read(SyncObject.Config)!!.data,
        )
        assertEquals(setOf("h1", "h2"), hostIds(remoteConfig.sshHostsJson))
        val remoteKeys = SyncFileCodec.decodeKeys(
            SyncCipher.open(remoteFor(configA).read(SyncObject.Keys)!!.data, "correct passphrase"),
        )
        assertEquals(listOf("k1"), remoteKeys.map { it.key.id })

        // The retry sees the half-written remote, re-merges and only rewrites what is missing.
        writeFault = { null }
        assertEquals(SyncOutcome.Synced, runSync())
        val after = baselineStore.read(configA)!!
        assertEquals(setOf("h1", "h2"), hostIds(after.config.sshHostsJson))
        assertEquals(setOf("k1", "k2"), after.keyFingerprints.keys)
        val finalKeys = SyncFileCodec.decodeKeys(
            SyncCipher.open(remoteFor(configA).read(SyncObject.Keys)!!.data, "correct passphrase"),
        )
        assertEquals(setOf("k1", "k2"), finalKeys.map { it.key.id }.toSet())
    }

    @Test(timeout = 60_000)
    fun `a remote that moves between read and write is re-read and merged once`() = runBlocking {
        settings.save(configA)
        localConfig = config(hostsJson(host("h1")))
        assertEquals(SyncOutcome.Synced, runSync())

        // Another client adds h3 after this run read the remote but before it writes.
        localConfig = config(hostsJson(host("h1"), host("h2")))
        var moved = false
        beforeWrite = { obj, store ->
            if (!moved && obj == SyncObject.Config) {
                moved = true
                val current = store.read(SyncObject.Config)!!
                store.write(
                    SyncObject.Config,
                    SyncFileCodec.encodeConfig(config(hostsJson(host("h1"), host("h3")))),
                    SyncExpectation.Match(current.version),
                )
            }
        }

        assertEquals(SyncOutcome.Synced, runSync())
        assertTrue(moved)
        val remote = SyncFileCodec.decodeConfig(remoteFor(configA).read(SyncObject.Config)!!.data)
        assertEquals(setOf("h1", "h2", "h3"), hostIds(remote.sshHostsJson))
        assertEquals(setOf("h1", "h2", "h3"), hostIds(localConfig.sshHostsJson))
    }

    @Test(timeout = 60_000)
    fun `a remote rejected on both write attempts fails without touching baseline or remote`() = runBlocking {
        settings.save(configA)
        localConfig = config(hostsJson(host("h1")))
        assertEquals(SyncOutcome.Synced, runSync())
        val before = baselineStore.read(configA)
        val remoteBefore = remoteFor(configA).read(SyncObject.Config)!!.data

        localConfig = config(hostsJson(host("h1"), host("h2")))
        writeFault = { SyncException(SyncFailure.RemoteChanged, "the remote moved") }

        assertEquals(SyncOutcome.Failed(SyncFailure.RemoteChanged), runSync())
        assertEquals(before, baselineStore.read(configA))
        assertArrayEquals(remoteBefore, remoteFor(configA).read(SyncObject.Config)!!.data)
        assertEquals(setOf("h1", "h2"), hostIds(localConfig.sshHostsJson))
    }

    @Test(timeout = 60_000)
    fun `a destination that cannot be opened fails as network and writes nothing`() = runBlocking {
        settings.save(configA)
        localConfig = config(hostsJson(host("h1")))
        openFailure = SshConnectException(SshConnectException.Kind.Connect, "the connection failed")

        assertEquals(SyncOutcome.Failed(SyncFailure.Network), runSync())
        assertNull(baselineStore.read(configA))
        assertNull(remoteFor(configA).read(SyncObject.Config))
    }

    @Test(timeout = 60_000)
    fun `a peer that synced the half-written remote keeps the key reference once keys arrive`() = runBlocking {
        val deviceA = Device("a")
        val deviceB = Device("b")
        deviceA.settings.save(configA)
        deviceB.settings.save(configA)
        deviceA.settings.setKeySyncEnabled(true)
        deviceB.settings.setKeySyncEnabled(true)
        passphrase = "correct passphrase"

        // Both devices hold h1 signed in with k1; one sync each establishes the shared baseline.
        deviceA.config = config(hostsJson(host("h1", keyId = "k1")))
        deviceA.keys = listOf(key("k1"))
        deviceB.config = config(hostsJson(host("h1", keyId = "k1")))
        deviceB.keys = listOf(key("k1"))
        assertEquals(SyncOutcome.Synced, runSync(deviceA.engine))
        // B already holds exactly what A uploaded, so its run is up to date — and still
        // records the baseline the later merges compare against.
        assertEquals(SyncOutcome.UpToDate, runSync(deviceB.engine))

        // A adds k2 and a host that signs in with it; the keys write dies after config lands.
        deviceA.config = config(hostsJson(host("h1", keyId = "k1"), host("h2", keyId = "k2")))
        deviceA.keys = listOf(key("k1"), key("k2"))
        writeFault = { obj ->
            if (obj == SyncObject.Keys) SyncException(SyncFailure.Network, "the connection dropped") else null
        }
        assertEquals(SyncOutcome.Failed(SyncFailure.Network), runSync(deviceA.engine))
        writeFault = { null }

        // B syncs inside the window: it takes h2 but cannot resolve k2 yet, so the import
        // drops the reference exactly like SshHostSync.import does on a real device.
        assertEquals(SyncOutcome.Synced, runSync(deviceB.engine))

        // A retries: only the keys file is missing remotely, so it lands and A is consistent.
        assertEquals(SyncOutcome.Synced, runSync(deviceA.engine))

        // B syncs once more. Its local h2 lost the reference its baseline still records, so
        // the merge reads the drop as a local edit and uploads it. The secure outcome is
        // that the remote keeps naming k2 — the key the keys file now holds.
        assertEquals(SyncOutcome.Synced, runSync(deviceB.engine))
        val remote = SyncFileCodec.decodeConfig(remoteFor(configA).read(SyncObject.Config)!!.data)
        val h2 = JSONArray(remote.sshHostsJson ?: "[]").let { array ->
            (0 until array.length()).map { array.getJSONObject(it) }
                .first { it.getString("id") == "h2" }
        }
        assertEquals("k2", h2.optString("keyId"))
    }

    @Test(timeout = 60_000)
    fun `a peer that synced the half-written remote keeps a replaced key reference once keys arrive`() = runBlocking {
        val deviceA = Device("a")
        val deviceB = Device("b")
        deviceA.settings.save(configA)
        deviceB.settings.save(configA)
        deviceA.settings.setKeySyncEnabled(true)
        deviceB.settings.setKeySyncEnabled(true)
        passphrase = "correct passphrase"

        // Both devices hold h1 signed in with k1; one sync each establishes the shared baseline.
        deviceA.config = config(hostsJson(host("h1", keyId = "k1")))
        deviceA.keys = listOf(key("k1"))
        deviceB.config = config(hostsJson(host("h1", keyId = "k1")))
        deviceB.keys = listOf(key("k1"))
        assertEquals(SyncOutcome.Synced, runSync(deviceA.engine))
        assertEquals(SyncOutcome.UpToDate, runSync(deviceB.engine))

        // A repoints h1 at the new k2; the keys write dies after config lands.
        deviceA.config = config(hostsJson(host("h1", keyId = "k2")))
        deviceA.keys = listOf(key("k1"), key("k2"))
        writeFault = { obj ->
            if (obj == SyncObject.Keys) SyncException(SyncFailure.Network, "the connection dropped") else null
        }
        assertEquals(SyncOutcome.Failed(SyncFailure.Network), runSync(deviceA.engine))
        writeFault = { null }

        // B syncs inside the window: h1's new reference cannot resolve yet and is dropped on import.
        assertEquals(SyncOutcome.Synced, runSync(deviceB.engine))

        // A retries: only the keys file is missing remotely, so it lands and A is consistent.
        assertEquals(SyncOutcome.Synced, runSync(deviceA.engine))

        // B syncs once more: the remote's k2 reference must survive — the keys file now holds it.
        assertEquals(SyncOutcome.Synced, runSync(deviceB.engine))
        val remote = SyncFileCodec.decodeConfig(remoteFor(configA).read(SyncObject.Config)!!.data)
        val h1 = JSONArray(remote.sshHostsJson ?: "[]").let { array ->
            (0 until array.length()).map { array.getJSONObject(it) }
                .first { it.getString("id") == "h1" }
        }
        assertEquals("k2", h1.optString("keyId"))
    }

    @Test(timeout = 60_000)
    fun `a key reference cleared by hand propagates and is not resurrected`() = runBlocking {
        val deviceA = Device("a")
        val deviceB = Device("b")
        deviceA.settings.save(configA)
        deviceB.settings.save(configA)
        deviceA.settings.setKeySyncEnabled(true)
        deviceB.settings.setKeySyncEnabled(true)
        passphrase = "correct passphrase"

        deviceA.config = config(hostsJson(host("h1", keyId = "k1")))
        deviceA.keys = listOf(key("k1"))
        deviceB.config = config(hostsJson(host("h1", keyId = "k1")))
        deviceB.keys = listOf(key("k1"))
        assertEquals(SyncOutcome.Synced, runSync(deviceA.engine))
        assertEquals(SyncOutcome.UpToDate, runSync(deviceB.engine))

        // A switches h1 to password sign-in: the cleared reference is a real local edit and
        // must reach the remote even though k1 itself stays in the keys file.
        deviceA.config = config(
            hostsJson("""{"id":"h1","name":"h1","address":"10.0.0.h1","authentication":"Password"}"""),
        )
        assertEquals(SyncOutcome.Synced, runSync(deviceA.engine))

        assertEquals(SyncOutcome.Synced, runSync(deviceB.engine))
        val remote = SyncFileCodec.decodeConfig(remoteFor(configA).read(SyncObject.Config)!!.data)
        val h1 = JSONArray(remote.sshHostsJson ?: "[]").let { array ->
            (0 until array.length()).map { array.getJSONObject(it) }
                .first { it.getString("id") == "h1" }
        }
        assertFalse(h1.has("keyId"))
        val remoteKeys = SyncFileCodec.decodeKeys(
            SyncCipher.open(remoteFor(configA).read(SyncObject.Keys)!!.data, "correct passphrase"),
        )
        assertEquals(listOf("k1"), remoteKeys.map { it.key.id })

        // Once the clear is exchanged, later runs change nothing: the held key does not
        // resurrect the reference.
        assertEquals(SyncOutcome.UpToDate, runSync(deviceB.engine))
        val after = SyncFileCodec.decodeConfig(remoteFor(configA).read(SyncObject.Config)!!.data)
        val h1After = JSONArray(after.sshHostsJson ?: "[]").let { array ->
            (0 until array.length()).map { array.getJSONObject(it) }
                .first { it.getString("id") == "h1" }
        }
        assertFalse(h1After.has("keyId"))
    }

    @Test(timeout = 60_000)
    fun `an automatic run does not upload over a reference the remote still holds`() = runBlocking {
        val deviceA = Device("a")
        val deviceB = Device("b")
        deviceA.settings.save(configA)
        deviceB.settings.save(configA)
        deviceA.settings.setKeySyncEnabled(true)
        deviceB.settings.setKeySyncEnabled(true)
        deviceB.settings.setAutoSyncEnabled(true)
        passphrase = "correct passphrase"

        deviceA.config = config(hostsJson(host("h1", keyId = "k1")))
        deviceA.keys = listOf(key("k1"))
        deviceB.config = config(hostsJson(host("h1", keyId = "k1")))
        deviceB.keys = listOf(key("k1"))
        assertEquals(SyncOutcome.Synced, runSync(deviceA.engine))
        assertEquals(SyncOutcome.UpToDate, runSync(deviceB.engine))

        // A adds h2 signed in with k2; the keys write dies after config lands.
        deviceA.config = config(hostsJson(host("h1", keyId = "k1"), host("h2", keyId = "k2")))
        deviceA.keys = listOf(key("k1"), key("k2"))
        writeFault = { obj ->
            if (obj == SyncObject.Keys) SyncException(SyncFailure.Network, "the connection dropped") else null
        }
        assertEquals(SyncOutcome.Failed(SyncFailure.Network), runSync(deviceA.engine))
        writeFault = { null }

        // B syncs inside the window: h2 arrives but its k2 reference cannot resolve yet.
        assertEquals(SyncOutcome.Synced, runSync(deviceB.engine))

        // A retries so the remote keys file holds k2; the remote config still names it.
        assertEquals(SyncOutcome.Synced, runSync(deviceA.engine))

        // B adds a host of its own, so its automatic run has something to upload — but the
        // remote moved since B's baseline, so the run must report it instead of writing the
        // locally dropped reference over the remote's k2.
        deviceB.config = config(
            hostsJson(
                host("h1", keyId = "k1"),
                """{"id":"h2","name":"h2","address":"10.0.0.h2","authentication":"Key"}""",
                host("h-b", name = "b"),
            ),
        )
        deviceB.clock = 1_000L + AutoSync.INTERVAL_MS + 1
        deviceB.engine.autoSync()

        assertEquals(SyncOutcome.RemoteNewer, deviceB.engine.status.value.outcome)
        val remote = SyncFileCodec.decodeConfig(remoteFor(configA).read(SyncObject.Config)!!.data)
        val h2 = JSONArray(remote.sshHostsJson ?: "[]").let { array ->
            (0 until array.length()).map { array.getJSONObject(it) }
                .first { it.getString("id") == "h2" }
        }
        assertEquals("k2", h2.optString("keyId"))
        assertFalse(hostIds(remote.sshHostsJson).contains("h-b"))
    }

    /** A store whose writes fail the way an SFTP server refusal does mid-run. */
    private class FailingWrites(
        private val delegate: SyncFileStore,
        private val error: SshConnectException,
    ) : SyncFileStore by delegate {
        override suspend fun write(obj: SyncObject, data: ByteArray, expect: SyncExpectation) {
            throw error
        }
    }

    /** An in-memory [SyncFileStore]; the version token is a counter, like the real transports'. */
    private class MemoryStore : SyncFileStore {
        private val objects = mutableMapOf<SyncObject, SyncFileRead>()
        private var nextVersion = 0

        override suspend fun read(obj: SyncObject): SyncFileRead? = objects[obj]

        override suspend fun write(obj: SyncObject, data: ByteArray, expect: SyncExpectation) {
            val current = objects[obj]
            val accepted = when (expect) {
                is SyncExpectation.Absent -> current == null
                is SyncExpectation.Match -> current != null && current.version == expect.version
            }
            if (!accepted) {
                throw SyncException(SyncFailure.RemoteChanged, "the precondition failed")
            }
            objects[obj] = SyncFileRead(data.copyOf(), "v${++nextVersion}")
        }

        override suspend fun makeDirectories() = Unit
    }
}
