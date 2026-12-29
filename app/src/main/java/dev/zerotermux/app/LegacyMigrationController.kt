package dev.zerotermux.app

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.util.Log
import dev.zerotermux.common.deleteTree
import dev.zerotermux.common.plainText
import dev.zerotermux.environment.BackupInspection
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentCreation
import dev.zerotermux.environment.ProbedBackup
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.label
import dev.zerotermux.environment.data.BackupImportJobs
import dev.zerotermux.environment.data.BackupProbe
import dev.zerotermux.environment.data.EnvironmentBackend
import dev.zerotermux.environment.data.EnvironmentCreateRequest
import dev.zerotermux.environment.data.EnvironmentExports
import dev.zerotermux.environment.data.LegacyMigration
import dev.zerotermux.environment.data.LegacySpaceException
import dev.zerotermux.environment.data.LegacyTransfer
import dev.zerotermux.environment.data.LegacyTransferActivity
import dev.zerotermux.environment.data.PickedBackups
import dev.zerotermux.environment.toSource
import dev.zerotermux.plugins.region.RegionCallOrigin
import dev.zerotermux.runtime.ElfArchitecture
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal sealed interface LegacyMigrationState {
    data object Idle : LegacyMigrationState
    data class Waiting(val command: String) : LegacyMigrationState
    data class Receiving(val bytes: Long) : LegacyMigrationState
    data object Reading : LegacyMigrationState
    data class Review(
        val items: List<ProbedBackup>,
        val incompatible: List<ProbedBackup> = emptyList(),
    ) : LegacyMigrationState
    data object Importing : LegacyMigrationState
    data object Expired : LegacyMigrationState
    data class Failed(val reason: BackupInspection) : LegacyMigrationState
    data class Submitted(val count: Int, val failed: Int) : LegacyMigrationState
}

internal class LegacyMigrationController(
    private val backend: EnvironmentBackend,
    private val scope: CoroutineScope,
    private val filesDir: File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val distributionLabel: (Distribution) -> String = { it.name },
    private val archProbe: () -> ElfArchitecture = { ElfArchitecture.Arm64 },
    private val sourceProbe: () -> Boolean = { true },
    private val receiveArchive: suspend (File, (String) -> Unit, (Long) -> Unit) -> Unit =
        { target, onReady, onProgress -> LegacyTransfer.receive(target, onReady, onProgress) },
    private val splitArchive: suspend (File, File, ElfArchitecture) -> List<ProbedBackup> =
        { archive, outputDir, arch -> LegacyMigration.split(archive, outputDir, arch) },
    private val compressionDetector: (File) -> String = { BackupProbe.detectCompression(it) },
    private val termuxImporter: (Long, File, String, String) -> Unit = { _, _, _, _ -> },
    private val serviceContext: Context? = null,
) {
    constructor(context: Context, backend: EnvironmentBackend, scope: CoroutineScope) : this(
        backend = backend,
        scope = scope,
        filesDir = context.applicationContext.filesDir,
        serviceContext = context.applicationContext,
        distributionLabel = { context.applicationContext.getString(it.label) },
        archProbe = { EnvironmentExports.deviceArchProbe(context.applicationContext) },
        sourceProbe = { legacySourceAvailable(context.applicationContext.packageManager) },
        termuxImporter = { id, file, compression, entryPrefix ->
            BackupImportJobs.imports(context.applicationContext)
                .importTermux(id, file, compression, entryPrefix)
        },
    )

    private val mutableState = MutableStateFlow<LegacyMigrationState>(LegacyMigrationState.Idle)
    val state: StateFlow<LegacyMigrationState> = mutableState.asStateFlow()

    private val lock = Any()
    private var activeJob: Job? = null
    private var currentWorkDir: File? = null
    private var closed = false

    // Only remove directories that existed before this controller could start a transfer.
    private val initialCleanup = scope.launch(ioDispatcher) {
        val stale = stagingRoot(filesDir).listFiles().orEmpty()
        for (dir in stale) {
            if (dir != synchronized(lock) { currentWorkDir }) deleteTree(dir.toPath())
        }
    }

    private fun isBusy(s: LegacyMigrationState): Boolean =
        s is LegacyMigrationState.Waiting || s is LegacyMigrationState.Receiving ||
            s is LegacyMigrationState.Reading || s is LegacyMigrationState.Importing

    /** The old ZeroTermux and Termux share com.termux; only a launchable package can run the transfer. */
    internal fun sourceAvailable(): Boolean = sourceProbe()

    /** Returns true only when the transfer was accepted; busy, closed or missing sources return false. */
    fun start(): Boolean {
        val workDir: File
        val previousDir: File?
        synchronized(lock) {
            if (closed || isBusy(mutableState.value) || mutableState.value is LegacyMigrationState.Review) return false
            // The source may have been uninstalled, disabled or suspended since the entry was shown.
            if (!sourceAvailable()) return false
            activeJob?.cancel()
            previousDir = currentWorkDir
            workDir = File(stagingRoot(filesDir), "run-${UUID.randomUUID()}")
            currentWorkDir = workDir
            mutableState.value = LegacyMigrationState.Waiting("")
        }
        serviceContext?.let { LegacyTransferActivity.begin(it, ::dismiss) }
        val job = scope.launch(ioDispatcher) {
            try {
                initialCleanup.join()
                previousDir?.let { deleteTree(it.toPath()) }
                if (!workDir.mkdirs()) throw IOException("Cannot create migration staging directory")
                val archive = File(workDir, "source.tar")
                val outputDir = File(workDir, "split").apply { mkdirs() }
                receiveArchive(
                    archive,
                    { cmd -> updateIfOwned(workDir, LegacyMigrationState.Waiting(cmd)) },
                    { bytes -> updateIfOwned(workDir, LegacyMigrationState.Receiving(bytes)) },
                )
                if (!updateIfOwned(workDir, LegacyMigrationState.Reading)) {
                    deleteTree(workDir.toPath())
                    return@launch
                }
                if (!archive.isFile || archive.length() == 0L) {
                    finishReceiveFailure(workDir, LegacyMigrationState.Failed(BackupInspection.Unreadable))
                    return@launch
                }
                val rawItems = splitArchive(archive, outputDir, archProbe())
                archive.delete()

                val importable = rawItems.filter { isImportable(it.inspection) }
                rawItems.forEach { if (!isImportable(it.inspection)) it.file.delete() }
                if (importable.isEmpty()) {
                    finishReceiveFailure(workDir, LegacyMigrationState.Failed(failureReason(rawItems)))
                    return@launch
                }
                val incompatible = rawItems.filter { it.inspection is BackupInspection.ArchMismatch }
                if (!updateIfOwned(workDir, LegacyMigrationState.Review(importable, incompatible))) {
                    deleteTree(workDir.toPath())
                }
            } catch (e: CancellationException) {
                releaseWorkDir(workDir)
                throw e
            } catch (_: SocketTimeoutException) {
                finishReceiveFailure(workDir, LegacyMigrationState.Expired)
            } catch (_: LegacySpaceException) {
                finishReceiveFailure(workDir, LegacyMigrationState.Failed(BackupInspection.NoSpace))
            } catch (_: IllegalArgumentException) {
                finishReceiveFailure(workDir, LegacyMigrationState.Failed(BackupInspection.Unsupported))
            } catch (e: IOException) {
                val reason = if (LegacyTransfer.mapWriteException(e) is LegacySpaceException) {
                    BackupInspection.NoSpace
                } else BackupInspection.Unreadable
                finishReceiveFailure(workDir, LegacyMigrationState.Failed(reason))
            }
        }
        job.invokeOnCompletion {
            synchronized(lock) {
                if (serviceContext != null && (currentWorkDir == workDir || currentWorkDir == null)) {
                    LegacyTransferActivity.end()
                }
            }
        }
        return synchronized(lock) {
            if (currentWorkDir == workDir && !closed) {
                activeJob = job
                true
            } else {
                job.cancel()
                false
            }
        }
    }

    fun importSelected(indices: Set<Int>) {
        val review: LegacyMigrationState.Review
        val workDir: File?
        val selectedIndices: List<Int>
        synchronized(lock) {
            if (closed) return
            val current = mutableState.value as? LegacyMigrationState.Review ?: return
            selectedIndices = indices.filter { it in current.items.indices }.distinct().sorted()
            if (selectedIndices.isEmpty()) return
            review = current
            workDir = currentWorkDir
            mutableState.value = LegacyMigrationState.Importing
        }
        val selectedSet = selectedIndices.toSet()
        val job = scope.launch(ioDispatcher) {
            review.items.forEachIndexed { idx, item -> if (idx !in selectedSet) item.file.delete() }
            val pickedDir = PickedBackups.dir(filesDir).apply { mkdirs() }
            val takenNames = backend.snapshot.value.environments
                .map { (it.customName ?: distributionLabel(it.distribution)).plainText() }
                .toMutableSet()
            var succeeded = 0
            var failed = 0
            try {
                for (idx in selectedIndices) {
                    currentCoroutineContext().ensureActive()
                    if (importItem(review.items[idx], pickedDir, takenNames)) succeeded++ else failed++
                }
            } catch (e: CancellationException) {
                workDir?.let(::releaseWorkDir)
                throw e
            }
            workDir?.let { deleteTree(it.toPath()) }
            synchronized(lock) {
                if (!closed && currentWorkDir == workDir) {
                    currentWorkDir = null
                    mutableState.value = LegacyMigrationState.Submitted(count = succeeded, failed = failed)
                }
            }
        }
        synchronized(lock) { if (!closed) activeJob = job else job.cancel() }
    }

    fun dismiss() = dismissMatching { true }

    /** Losing the source app must never discard a transfer that already has a sender. */
    fun dismissIfWaiting() = dismissMatching { it is LegacyMigrationState.Waiting }

    private fun dismissMatching(shouldDismiss: (LegacyMigrationState) -> Boolean) {
        val jobToCancel: Job?
        val dirToClean: File?
        synchronized(lock) {
            if (!shouldDismiss(mutableState.value)) return
            jobToCancel = activeJob
            activeJob = null
            dirToClean = currentWorkDir
            currentWorkDir = null
            if (!closed) mutableState.value = LegacyMigrationState.Idle
        }
        jobToCancel?.cancel()
        if (dirToClean != null) {
            scope.launch(ioDispatcher) {
                jobToCancel?.join()
                deleteTree(dirToClean.toPath())
            }
        }
    }

    fun close() {
        val jobToCancel: Job?
        val dirToClean: File?
        synchronized(lock) {
            if (closed) return
            closed = true
            jobToCancel = activeJob
            activeJob = null
            dirToClean = currentWorkDir
            currentWorkDir = null
        }
        jobToCancel?.cancel()
        dirToClean?.let { deleteTree(it.toPath()) }
    }

    private suspend fun importItem(
        item: ProbedBackup,
        pickedDir: File,
        takenNames: MutableSet<String>,
    ): Boolean {
        val inspection = item.inspection
        if (!isImportable(inspection) || !item.file.isFile) {
            item.file.delete()
            return false
        }
        val target = File(pickedDir, "legacy-${UUID.randomUUID()}.tar")
        var handedOff = false
        var claimedTermuxId: Long? = null
        var createdEnv = false
        try {
            PickedBackups.beginHandoff(target)
            handedOff = true
            Files.move(item.file.toPath(), target.toPath())
            val uniqueName = allocateUniqueName(baseNameFor(inspection), takenNames)
            val request = when (inspection) {
                is BackupInspection.Distro -> EnvironmentCreateRequest(
                    inspection.distribution, uniqueName, RuntimeKind.PRoot,
                    null, null, inspection.toSource(target), null,
                )
                is BackupInspection.TermuxEnv -> EnvironmentCreateRequest(
                    Distribution.Termux, uniqueName, RuntimeKind.Termux,
                    null, null, null, null,
                )
                else -> return false.also { target.delete() }
            }
            val res = backend.createEnvironment(RegionCallOrigin.Person, request)
            if (res !is EnvironmentCreation.Created) {
                target.delete()
                return false
            }
            createdEnv = true
            if (inspection is BackupInspection.TermuxEnv) {
                PickedBackups.claimTermux(res.id, target)
                claimedTermuxId = res.id
                termuxImporter(res.id, target, compressionDetector(target), inspection.entryPrefix)
            }
            return true
        } catch (e: CancellationException) {
            if (!createdEnv) target.delete()
            throw e
        } catch (e: IOException) {
            Log.w(TAG, "failed to stage legacy item", e)
            cleanupFailedHandoff(target, claimedTermuxId, createdEnv)
            return false
        } catch (e: IllegalStateException) {
            Log.w(TAG, "environment creation rejected", e)
            cleanupFailedHandoff(target, claimedTermuxId, createdEnv)
            return false
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "invalid legacy item", e)
            cleanupFailedHandoff(target, claimedTermuxId, createdEnv)
            return false
        } finally {
            if (handedOff) PickedBackups.endHandoff(target)
            if (item.file.exists()) item.file.delete()
        }
    }

    private fun cleanupFailedHandoff(target: File, claimedTermuxId: Long?, createdEnv: Boolean) {
        if (claimedTermuxId != null) PickedBackups.releaseTermux(filesDir, claimedTermuxId)
        else if (!createdEnv) target.delete()
    }

    private fun baseNameFor(inspection: BackupInspection): String = when (inspection) {
        is BackupInspection.Distro -> inspection.name?.takeIf { it.isNotBlank() } ?: distributionLabel(inspection.distribution)
        is BackupInspection.TermuxEnv -> inspection.name?.takeIf { it.isNotBlank() } ?: distributionLabel(Distribution.Termux)
        else -> distributionLabel(Distribution.Other)
    }

    private fun allocateUniqueName(base: String, takenNames: MutableSet<String>): String {
        val plain = base.plainText().ifBlank { distributionLabel(Distribution.Other).plainText() }
        val chosen = if (plain !in takenNames) plain else {
            generateSequence(2) { it + 1 }.map { "$plain ($it)" }.first { it !in takenNames }
        }
        takenNames += chosen
        return chosen
    }

    private fun isImportable(inspection: BackupInspection): Boolean =
        inspection is BackupInspection.Distro || inspection is BackupInspection.TermuxEnv

    private fun failureReason(items: List<ProbedBackup>): BackupInspection =
        items.map { it.inspection }.let { list ->
            list.filterIsInstance<BackupInspection.ArchMismatch>().firstOrNull()
                ?: list.firstOrNull { it is BackupInspection.NoSpace }
                ?: list.firstOrNull { it is BackupInspection.Unreadable }
                ?: list.firstOrNull { it is BackupInspection.BootstrapMismatch }
                ?: BackupInspection.Unsupported
        }

    private fun updateIfOwned(workDir: File, next: LegacyMigrationState): Boolean = synchronized(lock) {
        if (closed || currentWorkDir != workDir) return@synchronized false
        mutableState.value = next
        true
    }

    private fun finishReceiveFailure(workDir: File, failedState: LegacyMigrationState) {
        deleteTree(workDir.toPath())
        synchronized(lock) {
            if (!closed && currentWorkDir == workDir) {
                currentWorkDir = null
                mutableState.value = failedState
            }
        }
    }

    private fun releaseWorkDir(workDir: File) {
        synchronized(lock) { if (currentWorkDir == workDir) currentWorkDir = null }
        deleteTree(workDir.toPath())
    }

    internal companion object {
        private const val TAG = "LegacyMigrationCtrl"
        const val LEGACY_PACKAGE = "com.termux"
        fun stagingRoot(filesDir: File): File = File(filesDir, "legacy-migration")
    }
}

/** A suspended package keeps its launch intent but the system refuses to run it; a removed
 * package fails getApplicationInfo with NameNotFoundException. A force-stopped package can
 * still be opened by hand, so FLAG_STOPPED must not reject it. */
private fun legacySourceAvailable(pm: PackageManager): Boolean {
    if (pm.getLaunchIntentForPackage(LegacyMigrationController.LEGACY_PACKAGE) == null) return false
    val info = try {
        pm.getApplicationInfo(LegacyMigrationController.LEGACY_PACKAGE, 0)
    } catch (_: PackageManager.NameNotFoundException) {
        return false
    }
    return info.flags and ApplicationInfo.FLAG_SUSPENDED == 0
}
