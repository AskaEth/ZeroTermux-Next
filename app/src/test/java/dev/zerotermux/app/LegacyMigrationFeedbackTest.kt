package dev.zerotermux.app

import dev.zerotermux.environment.BackupInspection
import dev.zerotermux.runtime.ElfArchitecture
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LegacyMigrationFeedbackTest {
    @Test
    fun retryAppliesToTheTransferAndNotToAnUnusablePackageOrRejectedCreation() {
        fun failed(stage: LegacyFailureStage, reason: BackupInspection = BackupInspection.Unreadable) =
            LegacyMigrationState.Failed(reason, stage).canRetryTransfer()

        assertTrue(LegacyMigrationState.Expired.canRetryTransfer())
        assertTrue(failed(LegacyFailureStage.Preparation))
        assertTrue(failed(LegacyFailureStage.Transfer))
        assertTrue(failed(LegacyFailureStage.Inspection, BackupInspection.NoSpace))
        assertFalse(failed(LegacyFailureStage.Inspection, BackupInspection.Unsupported))
        assertFalse(failed(
            LegacyFailureStage.Inspection,
            BackupInspection.ArchMismatch(ElfArchitecture.X86_64, ElfArchitecture.Arm64),
        ))
        assertFalse(failed(LegacyFailureStage.Submission))
        assertFalse(failed(LegacyFailureStage.Records))
        assertFalse(LegacyMigrationState.Submitted(1, 1).canRetryTransfer())
    }
}
