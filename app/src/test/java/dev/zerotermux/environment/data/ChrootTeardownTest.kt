package dev.zerotermux.environment.data

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentFailure
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.runtime.data.ChrootLaunch
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The delete-time teardown order and the foreground sweep's candidate filter.
 * The mount verdict itself lives in the su-side guard specs — the app's own
 * /proc/mounts cannot see the mount-master namespace's mounts — so there is
 * deliberately no app-side mounts check left to test here.
 */
class ChrootTeardownTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    // region chrootTeardownCandidates

    private fun env(id: Long, status: EnvironmentStatus) = LinuxEnvironment(
        id = id,
        distribution = Distribution.Debian,
        runtime = RuntimeKind.Chroot,
        storageBytes = 0L,
        status = status,
    )

    @Test
    fun `foreground sweep only picks environments that cannot be live`() {
        // A force-stopped app leaves ruri's mounts in the mount-master namespace
        // with nothing left to run `ruri -U`; the foreground sweep undoes them.
        // But an environment that reads live — a session still attached, a start
        // in flight, a delete under way — owns its mounts: sweeping it would
        // kill a running container.
        val envs = listOf(
            env(1, EnvironmentStatus.Stopped),
            env(2, EnvironmentStatus.Failed),
            env(3, EnvironmentStatus.Ready),
            env(4, EnvironmentStatus.Running),
            env(5, EnvironmentStatus.Starting),
        )
        assertEquals(
            listOf(1L, 2L, 3L),
            chrootTeardownCandidates(envs, emptySet()).map { it.id },
        )
    }

    @Test
    fun `foreground sweep skips ids busy outside the status`() {
        // startingIds and deletingIds can lag the derived status; either way the
        // environment is not residue and must not be touched.
        val envs = listOf(env(1, EnvironmentStatus.Stopped), env(2, EnvironmentStatus.Stopped))
        assertEquals(
            listOf(1L),
            chrootTeardownCandidates(envs, setOf(2L)).map { it.id },
        )
    }

    // endregion

    // region prepareEnvironmentDelete

    @Test
    fun `delete preparation kills session processes before unmounting`() = runBlocking {
        // A container still inside mount_mountpoints is not yet chrooted, so ruri's
        // own process scan cannot find it: teardown must run only after every session
        // process is dead, or a mount can land after the probe verified empty.
        val order = mutableListOf<String>()
        val failure = prepareEnvironmentDelete(
            sessionIds = listOf(7L, 8L),
            closeSession = { id -> order += "close$id"; true },
            teardown = { order += "teardown"; true },
        )
        assertNull(failure)
        assertEquals(listOf("close7", "close8", "teardown"), order)
    }

    @Test
    fun `delete preparation stops at the first session that will not die`() = runBlocking {
        val calls = mutableListOf<String>()
        val failure = prepareEnvironmentDelete(
            sessionIds = listOf(7L, 8L),
            closeSession = { id -> calls += "close$id"; id != 7L },
            teardown = { calls += "teardown"; true },
        )
        assertEquals(EnvironmentFailure.Delete.Sessions, failure)
        assertEquals(listOf("close7"), calls)
    }

    @Test
    fun `delete preparation reports mounts when teardown fails`() = runBlocking {
        val failure = prepareEnvironmentDelete(
            sessionIds = listOf(7L),
            closeSession = { true },
            teardown = { false },
        )
        assertEquals(EnvironmentFailure.Delete.Mounts, failure)
    }

    // endregion

    // region executeChrootTeardown

    @Test
    fun `teardown skips su for new chroot and unrelated runtimes without tracking file`() = runBlocking {
        val envDir = temporaryFolder.newFolder("new-env")
        val rootfsDir = File(envDir, "rootfs").apply { mkdirs() }
        var suCalls = 0
        for (runtime in listOf(
            RuntimeKind.Chroot,
            RuntimeKind.PRoot,
            RuntimeKind.ChrootNg,
            RuntimeKind.Termux,
            RuntimeKind.Plugin,
        )) {
            val ok = executeChrootTeardown(
                envDir = envDir,
                rootfsDir = rootfsDir,
                runtime = runtime,
                verifyMounts = false,
                hasSu = { suCalls++; true },
                runProbe = { error("probe must not run") },
                runTeardownSteps = { error("steps must not run") },
            )
            assertTrue(ok)
        }
        assertEquals(0, suCalls)
    }

    @Test
    fun `teardown runs steps for unrelated runtime when tracking file lingers`() = runBlocking {
        val envDir = temporaryFolder.newFolder("proot-with-rurienv")
        val rootfsDir = File(envDir, "rootfs").apply { mkdirs() }
        File(rootfsDir, ChrootLaunch.RURI_ENV_FILE).writeText("pid=1\n")
        var stepsRan = 0
        val ok = executeChrootTeardown(
            envDir = envDir,
            rootfsDir = rootfsDir,
            runtime = RuntimeKind.PRoot,
            verifyMounts = false,
            hasSu = { true },
            runProbe = { error("tracked teardown uses steps directly") },
            runTeardownSteps = { stepsRan++; true },
        )
        assertTrue(ok)
        assertEquals(1, stepsRan)
    }

    @Test
    fun `teardown verifies old chroot without tracking file and recovers when mounts remain`() = runBlocking {
        val envDir = temporaryFolder.newFolder("legacy-chroot")
        val rootfsDir = File(envDir, "rootfs").apply { mkdirs() }
        File(envDir, ChrootOwnership.RESTORED_NAME).writeText("")

        var probeCalls = 0
        var stepsCalls = 0
        assertTrue(
            executeChrootTeardown(
                envDir = envDir,
                rootfsDir = rootfsDir,
                runtime = RuntimeKind.Chroot,
                verifyMounts = false,
                hasSu = { true },
                runProbe = { probeCalls++; true },
                runTeardownSteps = { stepsCalls++; true },
            ),
        )
        assertEquals(1, probeCalls)
        assertEquals(0, stepsCalls)

        // Counter-example: no .rurienv, but probe finds leftover mounts; must run teardown steps.
        assertFalse(
            executeChrootTeardown(
                envDir = envDir,
                rootfsDir = rootfsDir,
                runtime = RuntimeKind.Chroot,
                verifyMounts = false,
                hasSu = { true },
                runProbe = { probeCalls++; false },
                runTeardownSteps = { stepsCalls++; false },
            ),
        )
        assertEquals(2, probeCalls)
        assertEquals(1, stepsCalls)
    }

    @Test
    fun `teardown probes untracked legacy mounts even without owners-restored when verifyMounts is true`() = runBlocking {
        val envDir = temporaryFolder.newFolder("untracked-unrestored")
        val rootfsDir = File(envDir, "rootfs").apply { mkdirs() }
        var probeCalls = 0
        assertFalse(
            executeChrootTeardown(
                envDir = envDir,
                rootfsDir = rootfsDir,
                runtime = RuntimeKind.Chroot,
                verifyMounts = true,
                hasSu = { true },
                runProbe = { probeCalls++; false },
                runTeardownSteps = { false },
            ),
        )
        assertEquals(1, probeCalls)
    }

    @Test
    fun `teardown fails verification on missing rootfs or missing su`() = runBlocking {
        val envDir = temporaryFolder.newFolder("missing-rootfs")
        val missingRootfs = File(envDir, "rootfs")
        var suCalls = 0
        assertFalse(
            executeChrootTeardown(
                envDir = envDir,
                rootfsDir = missingRootfs,
                runtime = RuntimeKind.Chroot,
                verifyMounts = true,
                hasSu = { suCalls++; true },
                runProbe = { true },
                runTeardownSteps = { true },
            ),
        )
        assertEquals(0, suCalls)

        missingRootfs.mkdirs()
        assertFalse(
            executeChrootTeardown(
                envDir = envDir,
                rootfsDir = missingRootfs,
                runtime = RuntimeKind.Chroot,
                verifyMounts = true,
                hasSu = { false },
                runProbe = { true },
                runTeardownSteps = { true },
            ),
        )
    }

    // endregion

    // region prepareChrootStart

    @Test
    fun `prepareChrootStart rejects start and preserves original failure when prepareRootfs fails`() = runBlocking {
        var hostVerifyFailures = 0
        var failure: EnvironmentFailure? = null
        val prepared = prepareChrootStart(
            verifyHost = { true },
            prepareRootfs = {
                failure = EnvironmentFailure.Storage
                false
            },
            onHostVerifyFailed = { hostVerifyFailures++ },
        )
        assertFalse(prepared)
        assertEquals(0, hostVerifyFailures)
        assertEquals(EnvironmentFailure.Storage, failure)
    }

    @Test
    fun `prepareChrootStart rejects start with mounts failure when host verification fails`() = runBlocking {
        var hostVerifyFailures = 0
        var prepareRootfsCalls = 0
        val prepared = prepareChrootStart(
            verifyHost = { false },
            prepareRootfs = { prepareRootfsCalls++; true },
            onHostVerifyFailed = { hostVerifyFailures++ },
        )
        assertFalse(prepared)
        assertEquals(1, hostVerifyFailures)
        assertEquals(0, prepareRootfsCalls)
    }

    @Test
    fun `prepareChrootStart succeeds only when host verification and rootfs preparation both succeed`() = runBlocking {
        var hostVerifyFailures = 0
        val prepared = prepareChrootStart(
            verifyHost = { true },
            prepareRootfs = { true },
            onHostVerifyFailed = { hostVerifyFailures++ },
        )
        assertTrue(prepared)
        assertEquals(0, hostVerifyFailures)
    }

    // endregion

    // region session entry & live detection

    @Test
    fun `session entry blocks failed, busy, or unverified chroot environments`() {
        val envDir = temporaryFolder.newFolder("session-entry")
        File(envDir, ChrootOwnership.RESTORED_NAME).writeText("")

        assertTrue(
            canOpenEnvironmentSession(
                env = env(1, EnvironmentStatus.Ready),
                envDir = envDir,
                busy = false,
                exporting = false,
                hostVerified = true,
            ),
        )
        assertFalse(
            canOpenEnvironmentSession(
                env = env(1, EnvironmentStatus.Failed),
                envDir = envDir,
                busy = false,
                exporting = false,
                hostVerified = true,
                hasExistingSession = true,
            ),
        )
        assertFalse(
            canOpenEnvironmentSession(
                env = env(1, EnvironmentStatus.Running),
                envDir = envDir,
                busy = true,
                exporting = false,
                hostVerified = true,
                hasExistingSession = true,
            ),
        )
        assertFalse(
            canOpenEnvironmentSession(
                env = env(1, EnvironmentStatus.Ready),
                envDir = envDir,
                busy = false,
                exporting = false,
                hostVerified = false,
                hasExistingSession = true,
            ),
        )
        assertFalse(
            canOpenEnvironmentSession(
                env = env(1, EnvironmentStatus.Ready),
                envDir = envDir,
                busy = false,
                exporting = true,
                hostVerified = true,
                hasExistingSession = true,
            ),
        )
    }

    @Test
    fun `session entry keeps viewing stopped non-chroot tabs allowed while blocking new sessions`() {
        val envDir = temporaryFolder.newFolder("non-chroot-session-entry")
        val stoppedProot = LinuxEnvironment(
            id = 2L,
            distribution = Distribution.Debian,
            runtime = RuntimeKind.PRoot,
            storageBytes = 0L,
            status = EnvironmentStatus.Stopped,
        )
        assertTrue(
            canOpenEnvironmentSession(
                env = stoppedProot,
                envDir = envDir,
                busy = false,
                exporting = false,
                hostVerified = false,
                hasExistingSession = true,
            ),
        )
        assertFalse(
            canOpenEnvironmentSession(
                env = stoppedProot,
                envDir = envDir,
                busy = false,
                exporting = false,
                hostVerified = false,
                hasExistingSession = false,
            ),
        )
    }

    @Test
    fun `liveEnvironmentIds identifies active sessions from live pids`() {
        val sessions = listOf(
            TerminalSession(id = 10L, environmentId = 1L, number = 1, directory = "~", lastCommand = null, lastActiveAt = 1L),
            TerminalSession(id = 20L, environmentId = 2L, number = 1, directory = "~", lastCommand = null, lastActiveAt = 1L),
        )
        assertEquals(setOf(1L), liveEnvironmentIds(sessions, mapOf(10L to 1234)))
    }

    // endregion
}
