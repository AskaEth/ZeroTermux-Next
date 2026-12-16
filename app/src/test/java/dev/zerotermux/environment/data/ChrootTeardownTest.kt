package dev.zerotermux.environment.data

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentFailure
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The delete-time teardown order and the foreground sweep's candidate filter.
 * The mount verdict itself lives in the su-side guard specs — the app's own
 * /proc/mounts cannot see the mount-master namespace's mounts — so there is
 * deliberately no app-side mounts check left to test here.
 */
class ChrootTeardownTest {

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
}
