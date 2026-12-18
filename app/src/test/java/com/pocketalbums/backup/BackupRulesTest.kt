package com.pocketalbums.backup

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupRulesTest {
    @Test
    fun successfulMirrorBatchesContinueWithoutGrowingDelay() {
        assertEquals(0L, replicaContinuationDelay(hasBacklog = true, hasUnconfirmed = true, confirmationRound = 99))
        assertEquals(5_000L, replicaContinuationDelay(hasBacklog = false, hasUnconfirmed = true, confirmationRound = 0))
        assertNull(replicaContinuationDelay(hasBacklog = false, hasUnconfirmed = true, confirmationRound = 3))
        assertNull(replicaContinuationDelay(hasBacklog = false, hasUnconfirmed = false, confirmationRound = 0))
    }

    @Test
    fun mirrorScheduleYieldsToMainBacklogAndRespectsPacing() {
        assertEquals(0L, replicaScheduleDelay(hasBacklog = true, hasUnconfirmed = false, confirmationRound = 0,
            mainHasPendingWork = false, pacingWaitMs = 0L))
        assertEquals(MIRROR_YIELD_MS, replicaScheduleDelay(hasBacklog = true, hasUnconfirmed = false, confirmationRound = 0,
            mainHasPendingWork = true, pacingWaitMs = 0L))
        assertEquals(20_000L, replicaScheduleDelay(hasBacklog = true, hasUnconfirmed = false, confirmationRound = 0,
            mainHasPendingWork = true, pacingWaitMs = 20_000L))
        assertEquals(15_000L, replicaScheduleDelay(hasBacklog = false, hasUnconfirmed = true, confirmationRound = 1,
            mainHasPendingWork = true, pacingWaitMs = 0L))
        assertNull(replicaScheduleDelay(hasBacklog = false, hasUnconfirmed = false, confirmationRound = 0,
            mainHasPendingWork = true, pacingWaitMs = 15_000L))
    }

    @Test
    fun mirrorCursorRecoveryTriggersOnlyOnceForStuckCheckingQueue() {
        assertTrue(shouldResetMirrorCursorForRecovery(mirrorId = -100L, mirrorCursor = null,
            checkingCount = 25, alreadyRecovered = false))
        assertFalse(shouldResetMirrorCursorForRecovery(mirrorId = -100L, mirrorCursor = null,
            checkingCount = 24, alreadyRecovered = false))
        assertFalse(shouldResetMirrorCursorForRecovery(mirrorId = -100L, mirrorCursor = 123L,
            checkingCount = 3000, alreadyRecovered = false))
        assertFalse(shouldResetMirrorCursorForRecovery(mirrorId = -100L, mirrorCursor = null,
            checkingCount = 3000, alreadyRecovered = true))
        assertFalse(shouldResetMirrorCursorForRecovery(mirrorId = null, mirrorCursor = null,
            checkingCount = 3000, alreadyRecovered = false))
    }

    @Test
    fun exifOriginalPreservesRecordedOffset() {
        val captured = capturePhoto("2020:02:29 20:10:09", "+05:30")
        assertEquals(Instant.parse("2020-02-29T14:40:09Z").toEpochMilli(), captured?.first)
        assertEquals("EXIF", captured?.second)
        val burst = capturePhoto("2020:02:29 20:10:09", "+05:30", "134")
        assertEquals(Instant.parse("2020-02-29T14:40:09.134Z").toEpochMilli(), burst?.first)
        assertNull(capturePhoto("2021:02:29 20:10:09", "+05:30"))
    }

    @Test
    fun videoDatesHandleAndroidRetrieverAndUtcFormats() {
        val expected = Instant.parse("2024-08-11T09:42:23Z").toEpochMilli()
        assertEquals(expected, captureVideo("20240811T094223.000Z"))
        assertEquals(expected, captureVideo("2024-08-11T09:42:23Z"))
        assertNull(captureVideo("unknown"))
    }

    @Test
    fun rateLimitUsesTheLongerTelegramWait() {
        val tdlib = TelegramError(429, "Too Many Requests: retry after 20", 50.2)
        assertTrue(tdlib.rateLimited)
        assertEquals(52_000L, tdlib.waitMillis)
        assertEquals(91_000L, TelegramError(420, "FLOOD_WAIT_90").waitMillis)
        val slowMode = TelegramError(420, "SLOWMODE_WAIT_120")
        assertTrue(slowMode.rateLimited)
        assertEquals(121_000L, slowMode.waitMillis)
    }
}
