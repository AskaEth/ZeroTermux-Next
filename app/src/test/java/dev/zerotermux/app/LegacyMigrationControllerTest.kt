package dev.zerotermux.app

import dev.zerotermux.environment.BackupInspection
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentCreation
import dev.zerotermux.environment.EnvironmentSnapshot
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.PluginRuntimeRef
import dev.zerotermux.environment.ProbedBackup
import dev.zerotermux.environment.RootfsSource
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.data.EnvironmentBackend
import dev.zerotermux.environment.data.EnvironmentCreateRequest
import dev.zerotermux.environment.data.PickedBackups
import dev.zerotermux.plugins.PluginServices
import dev.zerotermux.plugins.region.RegionCallOrigin
import dev.zerotermux.runtime.ElfArchitecture
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private const val TEST_TIMEOUT_MS = 10_000L

class LegacyMigrationControllerTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val filesDir: File by lazy { temporaryFolder.newFolder("files") }
    private val testScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun tearDown() {
        testScope.cancel()
    }

    @Test
    fun receiveSplitFilterArchMismatchAndImportSelectedWithUniqueNames() = runBlocking {
        val existingDebian = LinuxEnvironment(
            id = 1L,
            distribution = Distribution.Debian,
            runtime = RuntimeKind.PRoot,
            storageBytes = 0L,
            status = EnvironmentStatus.Stopped,
            customName = "Debian",
        )
        val backend = RecordingBackend(listOf(existingDebian))
        val importedTermux = mutableListOf<Triple<Long, File, String>>()
        val observedStates = mutableListOf<LegacyMigrationState>()
        lateinit var x86File: File

        val controller = LegacyMigrationController(
            backend = backend,
            scope = testScope,
            filesDir = filesDir,
            receiveArchive = { target, onReady, onProgress ->
                onReady("nc 127.0.0.1 12345 < backup.tar")
                observedStates += LegacyMigrationState.Waiting("nc 127.0.0.1 12345 < backup.tar")
                target.writeText("legacy-archive")
                onProgress(target.length())
                observedStates += LegacyMigrationState.Receiving(target.length())
            },
            splitArchive = { _, outputDir, _ ->
                val d1 = File(outputDir, "debian-1.tar").apply { writeText("d1") }
                val d2 = File(outputDir, "debian-2.tar").apply { writeText("d2") }
                val termux = File(outputDir, "termux.tar").apply { writeText("t") }
                x86File = File(outputDir, "x86.tar").apply { writeText("bad") }
                listOf(
                    ProbedBackup(distroInspection("Debian"), d1, "debian-1.tar"),
                    ProbedBackup(distroInspection("Debian"), d2, "debian-2.tar"),
                    ProbedBackup(BackupInspection.TermuxEnv(name = null, createdAt = null), termux, "termux.tar"),
                    ProbedBackup(
                        BackupInspection.ArchMismatch(ElfArchitecture.X86_64, ElfArchitecture.Arm64),
                        x86File,
                        "x86.tar",
                    ),
                )
            },
            compressionDetector = { "gz" },
            termuxImporter = { id, file, _, entryPrefix ->
                importedTermux += Triple(id, file, entryPrefix)
            },
        )

        controller.start()
        val review = awaitState<LegacyMigrationState.Review>(controller.state)
        // 错误架构项被拒绝且临时文件已删除，其余 3 项进入 Review
        assertEquals(3, review.items.size)
        assertEquals("x86.tar", review.incompatible.single().displayName)
        assertFalse(x86File.exists())
        assertTrue(observedStates.any { it is LegacyMigrationState.Waiting })
        assertTrue(observedStates.any { it is LegacyMigrationState.Receiving && it.bytes > 0L })

        // 仅导入第 0 项和第 2 项，验证可单选/部分选、唯一命名与独立运行时
        controller.importSelected(setOf(0, 2))
        val submitted = awaitState<LegacyMigrationState.Submitted>(controller.state)
        assertEquals(LegacyMigrationState.Submitted(count = 2, failed = 0), submitted)

        assertEquals(2, backend.createdRequests.size)
        assertTrue(backend.createdRequests.all { it.first == RegionCallOrigin.Person })
        assertTrue(backend.startedIds.isEmpty())
        assertEquals(RuntimeKind.PRoot, backend.createdRequests[0].second.runtime)
        assertEquals("Debian (2)", backend.createdRequests[0].second.name)
        assertEquals(RuntimeKind.Termux, backend.createdRequests[1].second.runtime)
        assertEquals("Termux", backend.createdRequests[1].second.name)

        val (termuxId, termuxFile, _) = importedTermux.single()
        assertTrue(termuxFile.isFile)
        assertEquals(PickedBackups.dir(filesDir).absolutePath, termuxFile.parentFile?.absolutePath)
        assertEquals(0, LegacyMigrationController.stagingRoot(filesDir).listFiles()?.size ?: 0)

        // Submitted 后再次导入或重复调用不生效
        controller.importSelected(setOf(1))
        assertEquals(2, backend.createdRequests.size)
        PickedBackups.releaseTermux(filesDir, termuxId)
    }

    @Test
    fun pureArchMismatchTimeoutAndIoFailureTransitionAndCleanStaging() = runBlocking {
        val backend = RecordingBackend()

        // 1. 全为错误架构项 -> Failed(ArchMismatch)
        val archCtrl = LegacyMigrationController(
            backend = backend,
            scope = testScope,
            filesDir = filesDir,
            archProbe = { ElfArchitecture.Arm64 },
            receiveArchive = { target, onReady, _ ->
                onReady("cmd")
                target.writeText("raw")
            },
            splitArchive = { _, outputDir, _ ->
                val bad = File(outputDir, "x86.tar").apply { writeText("bad") }
                listOf(
                    ProbedBackup(
                        BackupInspection.ArchMismatch(ElfArchitecture.X86_64, ElfArchitecture.Arm64),
                        bad,
                        "x86.tar",
                    ),
                )
            },
        )
        archCtrl.start()
        val failedArch = awaitState<LegacyMigrationState.Failed>(archCtrl.state)
        assertEquals(
            BackupInspection.ArchMismatch(ElfArchitecture.X86_64, ElfArchitecture.Arm64),
            failedArch.reason,
        )
        assertEquals(0, LegacyMigrationController.stagingRoot(filesDir).listFiles()?.size ?: 0)

        // 2. SocketTimeoutException -> Expired
        val timeoutCtrl = LegacyMigrationController(
            backend = backend,
            scope = testScope,
            filesDir = filesDir,
            receiveArchive = { _, onReady, _ ->
                onReady("cmd")
                throw SocketTimeoutException("expired")
            },
        )
        timeoutCtrl.start()
        awaitState<LegacyMigrationState.Expired>(timeoutCtrl.state)
        assertEquals(0, LegacyMigrationController.stagingRoot(filesDir).listFiles()?.size ?: 0)

        // 3. IOException -> Failed(Unreadable)
        val ioCtrl = LegacyMigrationController(
            backend = backend,
            scope = testScope,
            filesDir = filesDir,
            receiveArchive = { _, onReady, _ ->
                onReady("cmd")
                throw IOException("broken pipe")
            },
        )
        ioCtrl.start()
        val failedIo = awaitState<LegacyMigrationState.Failed>(ioCtrl.state)
        assertEquals(BackupInspection.Unreadable, failedIo.reason)
        assertEquals(0, LegacyMigrationController.stagingRoot(filesDir).listFiles()?.size ?: 0)
    }

    @Test
    fun busyIgnoresDuplicateStartDismissCleansStagingAndCloseBlocksFurtherWork() = runBlocking {
        val pickedDir = PickedBackups.dir(filesDir).apply { mkdirs() }
        val otherBackup = File(pickedDir, "other.tar").apply { writeText("keep") }
        val otherEnv = LinuxEnvironment(
            id = 99L,
            distribution = Distribution.Alpine,
            runtime = RuntimeKind.PRoot,
            storageBytes = 0L,
            status = EnvironmentStatus.Stopped,
            rootfs = RootfsSource(
                itemId = "backup-import",
                url = "file://${otherBackup.absolutePath}",
                sha256 = "",
                size = 4L,
                chunkSize = null,
                chunkSha256 = emptyList(),
                format = "rootfs-tar",
                compression = "gz",
                distribution = "alpine",
                release = "",
                installedSize = 10L,
            ),
        )
        val backend = RecordingBackend(listOf(otherEnv))
        val gate = CompletableDeferred<Unit>()
        val started = CountDownLatch(1)

        val controller = LegacyMigrationController(
            backend = backend,
            scope = testScope,
            filesDir = filesDir,
            receiveArchive = { _, onReady, _ ->
                onReady("one-time-cmd")
                started.countDown()
                gate.await()
            },
        )

        controller.start()
        assertTrue(started.await(5, TimeUnit.SECONDS))
        val waiting = awaitState<LegacyMigrationState.Waiting>(controller.state)
        assertEquals("one-time-cmd", waiting.command)

        // 进行中重复 start 与 importSelected 均忽略
        controller.start()
        controller.importSelected(setOf(0))
        assertEquals(LegacyMigrationState.Waiting("one-time-cmd"), controller.state.value)

        // dismiss 取消并回到 Idle，保留其他 picked-backups
        controller.dismiss()
        assertEquals(LegacyMigrationState.Idle, controller.state.value)
        withTimeout(TEST_TIMEOUT_MS) {
            while ((LegacyMigrationController.stagingRoot(filesDir).listFiles()?.size ?: 0) > 0) {
                delay(20)
            }
        }
        assertTrue(otherBackup.isFile)

        // close 后不再接受 start
        controller.close()
        controller.start()
        assertEquals(LegacyMigrationState.Idle, controller.state.value)
    }

    private fun distroInspection(name: String): BackupInspection.Distro = BackupInspection.Distro(
        name = name,
        distribution = Distribution.Debian,
        distributionId = "debian",
        release = "trixie",
        runtime = RuntimeKind.Chroot,
        format = "rootfs-tar",
        compression = "gz",
        entryPrefix = null,
        installedSize = 1024L,
        termuxOffered = false,
        createdAt = null,
    )

    private suspend inline fun <reified T : LegacyMigrationState> awaitState(
        flow: StateFlow<LegacyMigrationState>,
    ): T = withTimeout(TEST_TIMEOUT_MS) {
        while (true) {
            val value = flow.value
            if (value is T) return@withTimeout value
            if (value is LegacyMigrationState.Failed && T::class != LegacyMigrationState.Failed::class) {
                throw AssertionError("unexpected Failed state: ${value.reason}")
            }
            delay(15)
        }
        @Suppress("UNREACHABLE_CODE")
        error("unreachable")
    }

    private class RecordingBackend(
        initialEnvironments: List<LinuxEnvironment> = emptyList(),
    ) : EnvironmentBackend {
        private val nextId = AtomicLong(100L)
        private val _snapshot = MutableStateFlow(EnvironmentSnapshot(environments = initialEnvironments))
        override val snapshot: StateFlow<EnvironmentSnapshot> = _snapshot
        override val pluginServices: PluginServices? = null

        val createdRequests = mutableListOf<Pair<RegionCallOrigin, EnvironmentCreateRequest>>()
        val startedIds = mutableListOf<Long>()

        override suspend fun start(id: Long) {
            startedIds += id
        }

        override suspend fun start(id: Long, origin: RegionCallOrigin) {
            startedIds += id
        }

        override fun stop(id: Long) = Unit
        override fun repair(id: Long) = Unit
        override fun openSession(id: Long): Long? = null
        override fun newSession(id: Long, title: String?, origin: RegionCallOrigin, fromSession: Long?): Long? = null
        override fun closeSession(sessionId: Long) = Unit
        override fun touchSession(sessionId: Long) = Unit
        override suspend fun sessionRunningProgram(sessionId: Long): String? = null

        override fun createEnvironment(
            distribution: Distribution,
            name: String,
            runtime: RuntimeKind,
            declaredRuntimes: Set<RuntimeKind>?,
            profileId: String?,
            rootfs: RootfsSource?,
            pluginRuntime: PluginRuntimeRef?,
        ): Long = throw UnsupportedOperationException()

        override suspend fun createEnvironment(
            origin: RegionCallOrigin,
            request: EnvironmentCreateRequest,
        ): EnvironmentCreation {
            val id = nextId.getAndIncrement()
            synchronized(createdRequests) {
                createdRequests += origin to request
            }
            val env = LinuxEnvironment(
                id = id,
                distribution = request.distribution,
                runtime = request.runtime,
                storageBytes = 0L,
                status = EnvironmentStatus.Stopped,
                customName = request.name,
                declaredRuntimes = request.declaredRuntimes,
                profileId = request.profileId,
                rootfs = request.rootfs,
                pluginRuntime = request.pluginRuntime,
            )
            _snapshot.value = _snapshot.value.copy(environments = _snapshot.value.environments + env)
            return EnvironmentCreation.Created(id)
        }

        override fun addTermuxEnvironment(): Long = throw UnsupportedOperationException()
        override fun cloneEnvironment(source: LinuxEnvironment, name: String): Long? = null
        override fun rename(id: Long, name: String) = Unit
        override fun clearName(id: Long) = Unit
        override fun setRuntime(id: Long, runtime: RuntimeKind): Boolean = false
        override fun setProfile(id: Long, profileId: String?) = Unit
        override fun forgetProfile(profileId: String) = Unit
        override suspend fun delete(id: Long): Boolean = false
        override suspend fun deleteAll(ids: Set<Long>): Boolean = false
        override suspend fun cancelInstall(id: Long) = Unit
        override fun install(id: Long) = Unit
        override fun resumeInstalls() = Unit
        override suspend fun availableShells(id: Long): List<String>? = null
        override suspend fun loginShell(id: Long): String? = null
        override suspend fun setLoginShell(id: Long, shell: String) = false
    }
}
