package com.pocketalbums.backup

import org.junit.Assert.assertEquals
import org.junit.Test

class RecoveryRulesTest {
    @Test fun thumbnailCleanupRunsOnUpgradeThenWeekly() {
        val week = 7L * 86_400_000
        assertEquals(true, thumbnailSweepDue(0, week))
        assertEquals(false, thumbnailSweepDue(week, week + 1))
        assertEquals(false, thumbnailSweepDue(week, 2 * week - 1))
        assertEquals(true, thumbnailSweepDue(week, 2 * week))
        assertEquals(true, thumbnailSweepDue(week, week - 1))
    }

    @Test fun missingChatIsNotEvidenceThatAPhotoWasDeleted() {
        assertEquals(false, TelegramError(400, "Chat not found").isMessageMissing())
        assertEquals(false, TelegramError(404, "Not Found").isMessageMissing())
        assertEquals(false, TelegramError(429, "Too Many Requests").isMessageMissing())
        assertEquals(true, TelegramError(404, "Message not found").isMessageMissing())
        assertEquals(true, TelegramError(400, "MESSAGE_ID_INVALID").isMessageMissing())
    }

    @Test fun previewEstimateUsesThePhonesAverage() {
        val estimates = PreviewUsage(100_000_000L, 2000).estimates()
        assertEquals(listOf(10, 100, 500, 1000, 10000, 25000), estimates.map { it.first })
        assertEquals(listOf(500_000L, 5_000_000L, 25_000_000L, 50_000_000L, 500_000_000L, 1_250_000_000L),
            estimates.map { it.second })
        assertEquals(5_000_000L, PreviewUsage(100_000L, 10).estimates()[2].second)
        assertEquals(100_000L, PreviewUsage(0, 0).estimates().first().second)
    }
    @Test fun distinguishSameNamedFoldersWithoutChangingKeys() {
        val first = Album("external_primary:Blynk/examples/GettingStarted/BlynkBlink", "BlynkBlink")
        val second = Album("external_primary:Library/examples/GettingStarted/BlynkBlink", "BlynkBlink")
        assertEquals("BlynkBlink · Blynk", folderTitles(listOf(first, second))[first.key])
        val camera = Album("external_primary:DCIM/Camera", "Camera")
        val other = Album("external_primary:Pictures/Camera", "Camera")
        val titles = folderTitles(listOf(camera, other, Album("cloud:x", "Trip")))
        assertEquals("Camera · DCIM", titles[camera.key])
        assertEquals("Camera · Pictures", titles[other.key])
        assertEquals(2, titles.size)
    }
    @org.junit.Test fun channelTitlesPreserveCustomNames() {
        org.junit.Assert.assertEquals("StillRoom Backup", channelLabel("Pocket Albums Backup"))
        org.junit.Assert.assertEquals("StillRoom Second Copy", channelLabel("Pocket Albums Second Copy"))
        assertEquals("StillRoom Family", channelLabel("Pocket Albums Family"))
        assertEquals("StillRoom QA", storageGroupName("PocketAlbums QA"))
        assertEquals("Family", channelLabel("Family"))
    }

    @org.junit.Test fun backupCompatibility() {
        assertEquals("{}", backupPayload("PocketAlbums/1\n{}"))
        assertEquals("{}", backupPayload("StillRoom/1\n{}"))
        assertEquals(null, backupPayload("Other/1\n{}"))
        assertEquals(true, matchesDescription("Pocket Albums v1 backup archive. Keep this channel private.", CHANNEL_DESCRIPTION))
        assertEquals(false, matchesDescription("Family", CHANNEL_DESCRIPTION))
        assertEquals(true, isGeneratedFolder("Restored media 36854808"))
        assertEquals(false, isGeneratedFolder("Camera"))
    }
    @Test fun discoveryHandlesOldNewAndCustomTitles() {
        assertEquals("Goa", storageGroupName("Pocket Albums Trip: Goa"))
        assertEquals("Bills", storageGroupName("StillRoom Files: Bills"))
        assertEquals("My Documents", storageGroupName("My Documents"))
    }
    @Test fun sameAccountAndNewApiCanResume() {
        requireBackupOwner(123L, 123L)
        requireDifferentApi(ApiCredentials(1, "a".repeat(32)), ApiCredentials(2, "b".repeat(32)))
    }

    @Test(expected = ItemProblem::class)
    fun aDifferentTelegramAccountCannotResume() = requireBackupOwner(123L, 456L)

    @Test(expected = ItemProblem::class)
    fun missingDestinationCannotResume() = requireBackupOwner(null, 123L)

    @Test(expected = ItemProblem::class)
    fun doNotLogoutForIdenticalCredentials() =
        requireDifferentApi(ApiCredentials(1, "a".repeat(32)), ApiCredentials(1, "A".repeat(32)))

    @Test(expected = ItemProblem::class)
    fun doNotLogoutForInvalidHash() = requireDifferentApi(null, ApiCredentials(5, "bad"))

    @Test fun recoveryAdvancesAcrossOverlappingHistoryPages() {
        assertEquals(70L, recoveryCursor(0L, listOf(90L, 80L, 70L)))
        assertEquals(40L, recoveryCursor(70L, listOf(80L, 70L, 40L)))
        assertEquals(null, recoveryCursor(40L, listOf(40L)))
        assertEquals(null, recoveryCursor(40L, emptyList()))
    }

    @Test fun recoveryDoesNotMoveToNewerOrTemporaryMessages() {
        assertEquals(null, recoveryCursor(15L, listOf(22L, 15L, 0L, -20L)))
        assertEquals(5L, recoveryCursor(15L, listOf(0L, 5L, 10L)))
    }

    @Test fun onlyConfirmedMainCopiesAreGreen() {
        assertEquals("PRIMARY_MISSING", backupBadge("SYNCED", false))
        assertEquals("RECONCILING", backupBadge("SYNCED", null))
        assertEquals("SYNCED", backupBadge("SYNCED", true))
        listOf("FAILED", "PENDING", "UPLOADING", "RECONCILING").forEach {
            assertEquals(it, backupBadge(it, true))
        }
    }

    @Test fun zipSpaceIncludesStagingAndFinalArchive() {
        val reserve = 64L * 1024 * 1024
        assertEquals(2020 + reserve, exportBytes(1000, 1000, 400, true))
        assertEquals(1020 + reserve, exportBytes(1000, 0, 0, true))
    }

    @Test fun externalZipOnlyNeedsRemainingStagingAndScratch() {
        assertEquals(600 + 64L * 1024 * 1024, exportBytes(1000, 400, 200, false))
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidFileSizeIsRejected() {
        exportBytes(1, -1, 1, false)
    }
}
