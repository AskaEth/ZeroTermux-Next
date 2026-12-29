package dev.zerotermux.app

import dev.zerotermux.environment.BackupInspection
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentCreation
import dev.zerotermux.environment.EnvironmentRecordsFailure
import dev.zerotermux.environment.EnvironmentSnapshot
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.PluginRuntimeRef
import dev.zerotermux.environment.ProbedBackup
import dev.zerotermux.environment.RootfsSource
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.data.EnvironmentBackend
import dev.zerotermux.environment.data.EnvironmentCreateRequest
import dev.zerotermux.environment.data.LegacySpaceException
import dev.zerotermux.environment.data.PickedBackups
import dev.zerotermux.plugins.PluginServices
import dev.zerotermux.plugins.region.RegionCallOrigin
import dev.zerotermux.runtime.ElfArchitecture
import java.io.File
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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

        assertTrue(controller.start())
        val review = awaitState<LegacyMigrationState.Review>(controller.state)
        // 错误架构项被拒绝且临时文件已删除，其余 3 项进入 Review
        assertEquals(3, review.items.size)
        assertEquals(setOf(0, 1, 2), review.checked)
        assertEquals("x86.tar", review.incompatible.single().displayName)
        assertFalse(x86File.exists())
        assertTrue(observedStates.any { it is LegacyMigrationState.Waiting })
        assertTrue(observedStates.any { it is LegacyMigrationState.Receiving && it.bytes > 0L })

        // 仅导入第 0 项和第 2 项，验证可单选/部分选、唯一命名与独立运行时
        controller.setChecked(review, 1, false)
        val narrowed = awaitState<LegacyMigrationState.Review>(controller.state)
        assertEquals(setOf(0, 2), narrowed.checked)
        controller.importSelected(narrowed)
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
        controller.importSelected(narrowed)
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
        assertTrue(archCtrl.start())
        val failedArch = awaitState<LegacyMigrationState.Failed>(archCtrl.state)
        assertEquals(
            BackupInspection.ArchMismatch(ElfArchitecture.X86_64, ElfArchitecture.Arm64),
            failedArch.reason,
        )
        assertEquals(LegacyFailureStage.Inspection, failedArch.stage)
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
        assertTrue(timeoutCtrl.start())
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
        assertTrue(ioCtrl.start())
        val failedIo = awaitState<LegacyMigrationState.Failed>(ioCtrl.state)
        assertEquals(BackupInspection.Unreadable, failedIo.reason)
        assertEquals(LegacyFailureStage.Transfer, failedIo.stage)
        assertEquals(0, LegacyMigrationController.stagingRoot(filesDir).listFiles()?.size ?: 0)

        // 4. LegacySpaceException -> Failed(NoSpace, Transfer)，空间不足保持可见
        val spaceCtrl = LegacyMigrationController(
            backend = backend,
            scope = testScope,
            filesDir = filesDir,
            receiveArchive = { _, onReady, _ ->
                onReady("cmd")
                throw LegacySpaceException("no space left")
            },
        )
        assertTrue(spaceCtrl.start())
        val failedSpace = awaitState<LegacyMigrationState.Failed>(spaceCtrl.state)
        assertEquals(BackupInspection.NoSpace, failedSpace.reason)
        assertEquals(LegacyFailureStage.Transfer, failedSpace.stage)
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

        assertTrue(controller.start())
        assertTrue(started.await(5, TimeUnit.SECONDS))
        val waiting = awaitState<LegacyMigrationState.Waiting>(controller.state)
        assertEquals("one-time-cmd", waiting.command)

        // 进行中重复 start 与 importSelected 均忽略
        assertFalse(controller.start())
        controller.importSelected(LegacyMigrationState.Review(emptyList()))
        assertEquals(
            "one-time-cmd",
            (controller.state.value as LegacyMigrationState.Waiting).command,
        )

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
        assertFalse(controller.start())
        assertEquals(LegacyMigrationState.Idle, controller.state.value)
    }

    @Test
    fun startWithoutLaunchableSourceStaysIdle() = runBlocking {
        val backend = RecordingBackend()
        var receiveCalls = 0
        val controller = LegacyMigrationController(
            backend = backend,
            scope = testScope,
            filesDir = filesDir,
            sourceProbe = { false },
            receiveArchive = { _, onReady, _ ->
                receiveCalls++
                onReady("cmd")
            },
        )

        assertFalse(controller.sourceAvailable())
        assertFalse(controller.start())
        assertFalse(controller.start())
        assertEquals(LegacyMigrationState.Idle, controller.state.value)
        assertEquals(0, receiveCalls)
        assertEquals(0, LegacyMigrationController.stagingRoot(filesDir).listFiles()?.size ?: 0)
    }

    @Test
    fun startRechecksSourceBeforeRetrying() = runBlocking {
        val backend = RecordingBackend()
        val probe = AtomicBoolean(true)
        val gate = CompletableDeferred<Unit>()
        var receiveCalls = 0
        val controller = LegacyMigrationController(
            backend = backend,
            scope = testScope,
            filesDir = filesDir,
            sourceProbe = { probe.get() },
            receiveArchive = { _, onReady, _ ->
                receiveCalls++
                onReady("cmd-$receiveCalls")
                if (receiveCalls == 1) throw IOException("broken pipe")
                gate.await()
            },
        )

        assertTrue(controller.sourceAvailable())
        assertTrue(controller.start())
        val failed = awaitState<LegacyMigrationState.Failed>(controller.state)
        assertEquals(BackupInspection.Unreadable, failed.reason)
        assertEquals(LegacyFailureStage.Transfer, failed.stage)
        assertEquals(1, receiveCalls)

        // 来源在重试前消失：不得新开传输，停留在上次的失败上。
        probe.set(false)
        assertFalse(controller.sourceAvailable())
        assertFalse(controller.start())
        assertEquals(failed, controller.state.value)
        assertEquals(1, receiveCalls)

        // 来源恢复后同一入口可以重试并再次接收。
        probe.set(true)
        assertTrue(controller.start())
        awaitWaitingCommand(controller.state, "cmd-2")
        assertEquals(2, receiveCalls)

        controller.dismiss()
        assertEquals(LegacyMigrationState.Idle, controller.state.value)
    }

    @Test
    fun sourceLossDuringTransferDoesNotInterruptIt() = runBlocking {
        val backend = RecordingBackend()
        val probe = AtomicBoolean(true)
        val started = CountDownLatch(1)
        val gate = CompletableDeferred<Unit>()
        val controller = LegacyMigrationController(
            backend = backend,
            scope = testScope,
            filesDir = filesDir,
            sourceProbe = { probe.get() },
            receiveArchive = { target, onReady, onProgress ->
                onReady("cmd")
                onProgress(1)
                started.countDown()
                gate.await()
                target.writeText("archive")
            },
            splitArchive = { _, outputDir, _ ->
                val item = File(outputDir, "debian.tar").apply { writeText("d") }
                listOf(ProbedBackup(distroInspection("Debian"), item, "debian.tar"))
            },
        )

        assertTrue(controller.start())
        assertTrue(started.await(5, TimeUnit.SECONDS))
        assertEquals(LegacyMigrationState.Receiving(1), controller.state.value)

        // 接收途中来源消失不能丢弃已在传输的数据，被拒绝的 start 也不能改状态。
        probe.set(false)
        assertFalse(controller.sourceAvailable())
        assertFalse(controller.start())
        assertEquals(LegacyMigrationState.Receiving(1), controller.state.value)
        gate.complete(Unit)

        val review = awaitState<LegacyMigrationState.Review>(controller.state)
        assertEquals(1, review.items.size)
        controller.dismiss()
        assertEquals(LegacyMigrationState.Idle, controller.state.value)
    }

    @Test
    fun dismissIfWaitingOnlyCancelsBeforeSenderConnects() = runBlocking {
        val backend = RecordingBackend()
        val waitingGate = CompletableDeferred<Unit>()
        val receivingGate = CompletableDeferred<Unit>()
        val controller = LegacyMigrationController(
            backend = backend,
            scope = testScope,
            filesDir = filesDir,
            receiveArchive = { target, onReady, onProgress ->
                onReady("cmd")
                waitingGate.await()
                onProgress(64)
                receivingGate.await()
                target.writeText("archive")
            },
            splitArchive = { _, outputDir, _ ->
                val item = File(outputDir, "debian.tar").apply { writeText("d") }
                listOf(ProbedBackup(distroInspection("Debian"), item, "debian.tar"))
            },
        )

        // 发送端未连接（Waiting）时可以取消并清理暂存目录。
        assertTrue(controller.start())
        awaitWaitingCommand(controller.state, "cmd")
        controller.dismissIfWaiting()
        assertEquals(LegacyMigrationState.Idle, controller.state.value)
        withTimeout(TEST_TIMEOUT_MS) {
            while ((LegacyMigrationController.stagingRoot(filesDir).listFiles()?.size ?: 0) > 0) {
                delay(20)
            }
        }

        // 客户端已验证进入接收后，同一入口不得清掉已接收内容。
        assertTrue(controller.start())
        awaitWaitingCommand(controller.state, "cmd")
        waitingGate.complete(Unit)
        val receiving = awaitState<LegacyMigrationState.Receiving>(controller.state)
        assertEquals(64L, receiving.bytes)
        controller.dismissIfWaiting()
        assertEquals(LegacyMigrationState.Receiving(64), controller.state.value)

        receivingGate.complete(Unit)
        val review = awaitState<LegacyMigrationState.Review>(controller.state)
        assertEquals(1, review.items.size)
        // Review 同样不在 Waiting，选择结果保持不变。
        controller.dismissIfWaiting()
        assertEquals(review, controller.state.value)
        controller.dismiss()
        assertEquals(LegacyMigrationState.Idle, controller.state.value)
    }

    @Test
    fun reviewCheckedTogglesOnlyLegalIndicesAndLastsOneBatch() = runBlocking {
        val controller = LegacyMigrationController(
            backend = RecordingBackend(),
            scope = testScope,
            filesDir = filesDir,
            receiveArchive = { target, onReady, _ ->
                onReady("cmd")
                target.writeText("archive")
            },
            splitArchive = { _, outputDir, _ ->
                val a = File(outputDir, "a.tar").apply { writeText("a") }
                val b = File(outputDir, "b.tar").apply { writeText("b") }
                listOf(
                    ProbedBackup(distroInspection("Debian"), a, "a.tar"),
                    ProbedBackup(distroInspection("Debian"), b, "b.tar"),
                )
            },
        )

        assertTrue(controller.start())
        val review = awaitState<LegacyMigrationState.Review>(controller.state)
        // 所有可选项默认勾选；越界下标与非 Review 状态一律忽略
        assertEquals(setOf(0, 1), review.checked)
        controller.setChecked(review, 0, false)
        controller.setChecked(review, 7, false)
        controller.setChecked(review, -1, true)
        assertEquals(setOf(1), (controller.state.value as LegacyMigrationState.Review).checked)

        // 勾选属于本批传输；新一轮 Review 重新全选，旧勾选不跨传输
        controller.dismiss()
        assertTrue(controller.start())
        val second = awaitState<LegacyMigrationState.Review>(controller.state)
        assertEquals(setOf(0, 1), second.checked)
        controller.setChecked(review, 0, false)
        assertEquals(
            setOf(0, 1),
            (controller.state.value as LegacyMigrationState.Review).checked,
        )
        controller.dismiss()
        assertEquals(LegacyMigrationState.Idle, controller.state.value)
    }

    @Test
    fun staleImportCallbackAfterPartialCancelCannotCommitUncheckedItems() = runBlocking {
        val backend = RecordingBackend()
        val controller = LegacyMigrationController(
            backend = backend,
            scope = testScope,
            filesDir = filesDir,
            receiveArchive = { target, onReady, _ ->
                onReady("cmd")
                target.writeText("archive")
            },
            splitArchive = { _, outputDir, _ ->
                val a = File(outputDir, "a.tar").apply { writeText("a") }
                val b = File(outputDir, "b.tar").apply { writeText("b") }
                val c = File(outputDir, "c.tar").apply { writeText("c") }
                listOf(
                    ProbedBackup(distroInspection("Debian"), a, "a.tar"),
                    ProbedBackup(distroInspection("Debian"), b, "b.tar"),
                    ProbedBackup(distroInspection("Debian"), c, "c.tar"),
                )
            },
        )

        assertTrue(controller.start())
        val review = awaitState<LegacyMigrationState.Review>(controller.state)

        // 取消第 1 项后，取消前捕获的提交回调必须被拒绝，不能复活已取消项
        controller.setChecked(review, 1, false)
        val narrowed = controller.state.value as LegacyMigrationState.Review
        assertEquals(setOf(0, 2), narrowed.checked)
        controller.importSelected(review)
        assertTrue(controller.state.value === narrowed)
        assertTrue(backend.createdRequests.isEmpty())

        // 当前实例提交只创建勾选项，被取消项零创建
        controller.importSelected(narrowed)
        val submitted = awaitState<LegacyMigrationState.Submitted>(controller.state)
        assertEquals(LegacyMigrationState.Submitted(count = 2, failed = 0), submitted)
        assertEquals(2, backend.createdRequests.size)
        assertEquals(
            listOf("Debian", "Debian (2)"),
            backend.createdRequests.map { it.second.name },
        )
    }

    @Test
    fun emptyCheckedSelectionKeepsReviewWithoutSubmitting() = runBlocking {
        val backend = RecordingBackend()
        val controller = LegacyMigrationController(
            backend = backend,
            scope = testScope,
            filesDir = filesDir,
            receiveArchive = { target, onReady, _ ->
                onReady("cmd")
                target.writeText("archive")
            },
            splitArchive = { _, outputDir, _ ->
                val a = File(outputDir, "a.tar").apply { writeText("a") }
                val b = File(outputDir, "b.tar").apply { writeText("b") }
                listOf(
                    ProbedBackup(distroInspection("Debian"), a, "a.tar"),
                    ProbedBackup(distroInspection("Debian"), b, "b.tar"),
                )
            },
        )

        assertTrue(controller.start())
        val review = awaitState<LegacyMigrationState.Review>(controller.state)
        controller.setChecked(review, 0, false)
        controller.setChecked(review, 1, false)
        val emptied = controller.state.value as LegacyMigrationState.Review
        assertTrue(emptied.checked.isEmpty())

        // 全取消后提交不产生导入，停留在 Review 且已接收文件不被清理
        controller.importSelected(review)
        assertTrue(controller.state.value === emptied)
        controller.importSelected(emptied)
        assertTrue(controller.state.value === emptied)
        assertTrue(backend.createdRequests.isEmpty())
        assertTrue(review.items.all { it.file.isFile })
    }

    @Test
    fun staleCallbacksFromIdenticalPreviousBatchAreRejected() = runBlocking {
        val backend = RecordingBackend()
        val sharedFile = File(filesDir, "shared-debian.tar").apply { writeText("d") }
        val shared = ProbedBackup(distroInspection("Debian"), sharedFile, "debian.tar")
        var receiveCalls = 0
        val controller = LegacyMigrationController(
            backend = backend,
            scope = testScope,
            filesDir = filesDir,
            receiveArchive = { target, onReady, _ ->
                receiveCalls++
                onReady("cmd-$receiveCalls")
                target.writeText("archive")
            },
            splitArchive = { _, _, _ -> listOf(shared) },
        )

        assertTrue(controller.start())
        val first = awaitState<LegacyMigrationState.Review>(controller.state)
        controller.dismiss()
        assertEquals(LegacyMigrationState.Idle, controller.state.value)

        // 下一批内容完全相同：两个 Review 彼此 equals()，只能靠身份区分批次
        assertTrue(controller.start())
        val second = awaitState<LegacyMigrationState.Review>(controller.state)
        assertEquals(first, second)

        // 上一批迟到的改选与提交都被拒绝，本批不受影响
        controller.setChecked(first, 0, false)
        assertEquals(setOf(0), (controller.state.value as LegacyMigrationState.Review).checked)
        controller.importSelected(first)
        assertTrue(controller.state.value === second)
        assertTrue(backend.createdRequests.isEmpty())

        controller.importSelected(second)
        val submitted = awaitState<LegacyMigrationState.Submitted>(controller.state)
        assertEquals(LegacyMigrationState.Submitted(count = 1, failed = 0), submitted)
        assertEquals(1, backend.createdRequests.size)
    }

    @Test
    fun waitingDeadlineIsSingleWindowSharedWithListenerTimeout() = runBlocking {
        val firstReady = CountDownLatch(1)
        val releaseSecond = CompletableDeferred<Unit>()
        val releaseReceive = CompletableDeferred<Unit>()
        val controller = LegacyMigrationController(
            backend = RecordingBackend(),
            scope = testScope,
            filesDir = filesDir,
            receiveArchive = { target, onReady, onProgress ->
                onReady("cmd-1")
                firstReady.countDown()
                releaseSecond.await()
                onReady("cmd-2")
                // 挂起到测试放行，Waiting("cmd-2") 才不会被接收状态合并掉
                releaseReceive.await()
                target.writeText("archive")
                onProgress(target.length())
            },
            splitArchive = { _, outputDir, _ ->
                val item = File(outputDir, "debian.tar").apply { writeText("d") }
                listOf(ProbedBackup(distroInspection("Debian"), item, "debian.tar"))
            },
        )

        assertTrue(controller.start())
        val first = awaitWaitingCommand(controller.state, "cmd-1")
        assertTrue(firstReady.await(5, TimeUnit.SECONDS))
        // 命令就绪起单一 5 分钟有效期，与监听超时共用同一常量
        assertTrue(first.deadlineNanos > System.nanoTime())
        val remaining = controller.remainingSeconds(first)
        assertTrue("remaining=$remaining", remaining in 1..300)
        assertEquals(
            0,
            controller.remainingSeconds(first.copy(deadlineNanos = System.nanoTime() - 1)),
        )
        // 剩余秒数向上取整
        assertEquals(
            2,
            controller.remainingSeconds(first.copy(deadlineNanos = System.nanoTime() + 1_500_000_000L)),
        )

        // 重复命令就绪不延长同一有效期
        releaseSecond.complete(Unit)
        val second = awaitWaitingCommand(controller.state, "cmd-2")
        assertEquals(first.deadlineNanos, second.deadlineNanos)
        releaseReceive.complete(Unit)

        val review = awaitState<LegacyMigrationState.Review>(controller.state)
        assertEquals(1, review.items.size)
        controller.dismiss()
    }

    @Test
    fun recordsFailureRejectsEntryAndImportSubmit() = runBlocking {
        // 记录不可读时入口与 start 都被拒绝，不会发起传输；独立 filesDir 避免互相清理暂存
        val brokenBackend = RecordingBackend()
        brokenBackend.markRecordsUnreadable()
        val brokenCtrl = LegacyMigrationController(
            backend = brokenBackend,
            scope = testScope,
            filesDir = temporaryFolder.newFolder("files-broken"),
            receiveArchive = { _, onReady, _ -> onReady("cmd") },
        )
        assertFalse(brokenCtrl.sourceAvailable())
        assertFalse(brokenCtrl.start())
        assertEquals(LegacyMigrationState.Idle, brokenCtrl.state.value)

        // 记录在收到 Review 后才损坏：提交被拒，不能创建环境或计入成功
        val backend = RecordingBackend()
        val controller = LegacyMigrationController(
            backend = backend,
            scope = testScope,
            filesDir = filesDir,
            receiveArchive = { target, onReady, _ ->
                onReady("cmd")
                target.writeText("archive")
            },
            splitArchive = { _, outputDir, _ ->
                val item = File(outputDir, "debian.tar").apply { writeText("d") }
                listOf(ProbedBackup(distroInspection("Debian"), item, "debian.tar"))
            },
        )
        assertTrue(controller.start())
        val review = awaitState<LegacyMigrationState.Review>(controller.state)
        backend.markRecordsUnreadable()
        assertFalse(controller.sourceAvailable())
        controller.importSelected(review)
        val failed = awaitState<LegacyMigrationState.Failed>(controller.state)
        assertEquals(BackupInspection.Unreadable, failed.reason)
        assertEquals(LegacyFailureStage.Records, failed.stage)
        assertTrue(backend.createdRequests.isEmpty())
        withTimeout(TEST_TIMEOUT_MS) {
            while ((LegacyMigrationController.stagingRoot(filesDir).listFiles()?.size ?: 0) > 0) {
                delay(20)
            }
        }
    }

    @Test
    fun sourceLossDoesNotBlockReceivedReviewImport() = runBlocking {
        val backend = RecordingBackend()
        val probe = AtomicBoolean(true)
        val controller = LegacyMigrationController(
            backend = backend,
            scope = testScope,
            filesDir = filesDir,
            sourceProbe = { probe.get() },
            receiveArchive = { target, onReady, _ ->
                onReady("cmd")
                target.writeText("archive")
            },
            splitArchive = { _, outputDir, _ ->
                val item = File(outputDir, "debian.tar").apply { writeText("d") }
                listOf(ProbedBackup(distroInspection("Debian"), item, "debian.tar"))
            },
        )

        assertTrue(controller.start())
        val review = awaitState<LegacyMigrationState.Review>(controller.state)
        // 旧语义保留：来源消失只挡新传输，已收到的 Review 仍可正常提交
        probe.set(false)
        assertFalse(controller.sourceAvailable())
        controller.importSelected(review)
        val submitted = awaitState<LegacyMigrationState.Submitted>(controller.state)
        assertEquals(LegacyMigrationState.Submitted(count = 1, failed = 0), submitted)
        assertEquals(1, backend.createdRequests.size)
    }

    @Test
    fun recordsFreezeMidImportSkipsCreationAndKeepsPartialCount() = runBlocking {
        val backend = RecordingBackend()
        // 第一个环境创建成功后记录才冻结：第二项在创建前被拦下
        backend.afterCreateEnvironment = { backend.markRecordsUnreadable() }
        val controller = LegacyMigrationController(
            backend = backend,
            scope = testScope,
            filesDir = filesDir,
            receiveArchive = { target, onReady, _ ->
                onReady("cmd")
                target.writeText("archive")
            },
            splitArchive = { _, outputDir, _ ->
                val a = File(outputDir, "a.tar").apply { writeText("a") }
                val b = File(outputDir, "b.tar").apply { writeText("b") }
                listOf(
                    ProbedBackup(distroInspection("Debian"), a, "a.tar"),
                    ProbedBackup(distroInspection("Debian"), b, "b.tar"),
                )
            },
        )

        assertTrue(controller.start())
        val review = awaitState<LegacyMigrationState.Review>(controller.state)
        assertEquals(setOf(0, 1), review.checked)
        controller.importSelected(review)
        val submitted = awaitState<LegacyMigrationState.Submitted>(controller.state)
        assertEquals(LegacyMigrationState.Submitted(count = 1, failed = 1), submitted)
        assertEquals(1, backend.createdRequests.size)
    }

    @Test
    fun stagingFailureReportsPreparationStage() = runBlocking {
        val backend = RecordingBackend()
        // 暂存根被普通文件占位，workDir 建不出来
        File(filesDir, "legacy-migration").writeText("not a directory")
        val controller = LegacyMigrationController(
            backend = backend,
            scope = testScope,
            filesDir = filesDir,
            receiveArchive = { _, onReady, _ -> onReady("cmd") },
        )
        assertTrue(controller.start())
        val failed = awaitState<LegacyMigrationState.Failed>(controller.state)
        assertEquals(BackupInspection.Unreadable, failed.reason)
        assertEquals(LegacyFailureStage.Preparation, failed.stage)
        assertTrue(backend.createdRequests.isEmpty())
    }

    @Test
    fun receiveFailuresBeforeReadyCommandStayInPreparation() = runBlocking {
        val backend = RecordingBackend()

        // onReady 前本机监听创建/绑定失败：尚未产生命令，不能让人查原终端
        val ioBeforeReady = LegacyMigrationController(
            backend = backend,
            scope = testScope,
            filesDir = filesDir,
            receiveArchive = { _, _, _ -> throw IOException("cannot bind listener") },
        )
        assertTrue(ioBeforeReady.start())
        val failedIo = awaitState<LegacyMigrationState.Failed>(ioBeforeReady.state)
        assertEquals(BackupInspection.Unreadable, failedIo.reason)
        assertEquals(LegacyFailureStage.Preparation, failedIo.stage)

        val socketBeforeReady = LegacyMigrationController(
            backend = backend,
            scope = testScope,
            filesDir = filesDir,
            receiveArchive = { _, _, _ -> throw SocketException("address already in use") },
        )
        assertTrue(socketBeforeReady.start())
        val failedSocket = awaitState<LegacyMigrationState.Failed>(socketBeforeReady.state)
        assertEquals(BackupInspection.Unreadable, failedSocket.reason)
        assertEquals(LegacyFailureStage.Preparation, failedSocket.stage)

        // 有效命令展示后的失败仍归 Transfer
        val socketAfterReady = LegacyMigrationController(
            backend = backend,
            scope = testScope,
            filesDir = filesDir,
            receiveArchive = { _, onReady, _ ->
                onReady("cmd")
                throw SocketException("connection reset")
            },
        )
        assertTrue(socketAfterReady.start())
        val failedAfter = awaitState<LegacyMigrationState.Failed>(socketAfterReady.state)
        assertEquals(BackupInspection.Unreadable, failedAfter.reason)
        assertEquals(LegacyFailureStage.Transfer, failedAfter.stage)
    }

    @Test
    fun instantReceiveFailureStillCountsAsAcceptedStart() = runBlocking {
        val backend = RecordingBackend()
        // Unconfined runs the receive inline, so the failure lands before start() returns;
        // the transfer was still accepted and must surface through state, not a false return.
        val beforeReady = LegacyMigrationController(
            backend = backend,
            scope = testScope,
            filesDir = filesDir,
            ioDispatcher = Dispatchers.Unconfined,
            receiveArchive = { _, _, _ -> throw IOException("cannot bind listener") },
        )
        assertTrue(beforeReady.start())
        val failedIo = awaitState<LegacyMigrationState.Failed>(beforeReady.state)
        assertEquals(BackupInspection.Unreadable, failedIo.reason)
        assertEquals(LegacyFailureStage.Preparation, failedIo.stage)

        val afterReady = LegacyMigrationController(
            backend = backend,
            scope = testScope,
            filesDir = filesDir,
            ioDispatcher = Dispatchers.Unconfined,
            receiveArchive = { _, onReady, _ ->
                onReady("cmd")
                throw IOException("broken pipe")
            },
        )
        assertTrue(afterReady.start())
        val failedTransfer = awaitState<LegacyMigrationState.Failed>(afterReady.state)
        assertEquals(BackupInspection.Unreadable, failedTransfer.reason)
        assertEquals(LegacyFailureStage.Transfer, failedTransfer.stage)
    }

    @Test
    fun inspectionAndSubmissionFailuresCarryTheirStages() = runBlocking {
        val backend = RecordingBackend()

        // 拆分结果为空 -> Inspection
        val emptyCtrl = LegacyMigrationController(
            backend = backend,
            scope = testScope,
            filesDir = filesDir,
            receiveArchive = { target, onReady, _ ->
                onReady("cmd")
                target.writeText("archive")
            },
            splitArchive = { _, _, _ -> emptyList() },
        )
        assertTrue(emptyCtrl.start())
        val failedEmpty = awaitState<LegacyMigrationState.Failed>(emptyCtrl.state)
        assertEquals(BackupInspection.Unsupported, failedEmpty.reason)
        assertEquals(LegacyFailureStage.Inspection, failedEmpty.stage)

        // Review 里全部创建失败 -> Submission，而不是笼统的成功计数
        val submitCtrl = LegacyMigrationController(
            backend = backend,
            scope = testScope,
            filesDir = filesDir,
            receiveArchive = { target, onReady, _ ->
                onReady("cmd")
                target.writeText("archive")
            },
            splitArchive = { _, outputDir, _ ->
                val item = File(outputDir, "debian.tar").apply { writeText("d") }
                listOf(ProbedBackup(distroInspection("Debian"), item, "debian.tar"))
            },
        )
        assertTrue(submitCtrl.start())
        val review = awaitState<LegacyMigrationState.Review>(submitCtrl.state)
        review.items.forEach { it.file.delete() }
        submitCtrl.importSelected(review)
        val failedSubmit = awaitState<LegacyMigrationState.Failed>(submitCtrl.state)
        assertEquals(BackupInspection.Unreadable, failedSubmit.reason)
        assertEquals(LegacyFailureStage.Submission, failedSubmit.stage)
        assertTrue(backend.createdRequests.isEmpty())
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

    private suspend fun awaitWaitingCommand(
        flow: StateFlow<LegacyMigrationState>,
        command: String,
    ): LegacyMigrationState.Waiting = withTimeout(TEST_TIMEOUT_MS) {
        while (true) {
            val value = flow.value
            if (value is LegacyMigrationState.Waiting && value.command == command) {
                return@withTimeout value
            }
            delay(15)
        }
        @Suppress("UNREACHABLE_CODE")
        error("unreachable")
    }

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

        /** Test hook fired inside createEnvironment, after the record is written. */
        @Volatile
        var afterCreateEnvironment: (() -> Unit)? = null

        fun markRecordsUnreadable() {
            _snapshot.value = _snapshot.value.copy(
                recordsFailure = EnvironmentRecordsFailure.Unreadable,
            )
        }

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
            afterCreateEnvironment?.invoke()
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
