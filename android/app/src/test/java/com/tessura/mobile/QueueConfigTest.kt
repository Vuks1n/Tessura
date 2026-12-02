package com.tessura.mobile

import com.tessura.mobile.core.isNewer
import com.tessura.mobile.engine.FileKind
import com.tessura.mobile.engine.LinkParser
import com.tessura.mobile.engine.QueueConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QueueConfigTest {
    private val weekdays = setOf(1, 2, 3, 4, 5)

    @Test
    fun aQueueWithoutAScheduleIsAlwaysOpen() {
        assertTrue(QueueConfig.Main.windowOpen(day = 7, minute = 3 * 60))
    }

    @Test
    fun aNightWindowIsOpenOnlyInsideItsHoursAndDays() {
        val night = QueueConfig(id = "n", name = "Night", scheduled = true, days = weekdays, startMin = 150, stopMin = 450)
        assertTrue(night.windowOpen(day = 1, minute = 150))
        assertTrue(night.windowOpen(day = 5, minute = 449))
        assertFalse(night.windowOpen(day = 1, minute = 450))
        assertFalse(night.windowOpen(day = 1, minute = 149))
        assertFalse(night.windowOpen(day = 6, minute = 200))
    }

    @Test
    fun aWindowThatCrossesMidnightBelongsToTheDayItStartedOn() {
        val late = QueueConfig(id = "l", name = "Late", scheduled = true, days = setOf(5), startMin = 22 * 60, stopMin = 6 * 60)
        assertTrue(late.windowOpen(day = 5, minute = 22 * 60))
        assertTrue(late.windowOpen(day = 5, minute = 23 * 60))
        assertTrue(late.windowOpen(day = 6, minute = 5 * 60))  // Saturday morning, started Friday night
        assertFalse(late.windowOpen(day = 5, minute = 5 * 60)) // Friday morning: Thursday is not a scheduled day
        assertFalse(late.windowOpen(day = 6, minute = 23 * 60))
    }

    @Test
    fun aWindowStartingOnSundayRunsIntoMonday() {
        val q = QueueConfig(id = "s", name = "Sun", scheduled = true, days = setOf(7), startMin = 23 * 60, stopMin = 60)
        assertTrue(q.windowOpen(day = 1, minute = 30))
    }

    @Test
    fun aNewerReleaseIsToldApartFromTheSameOrAnOlderOne() {
        assertTrue(isNewer("v2.1.0", "2.0.0"))
        assertTrue(isNewer("2.10", "2.9.4"))
        assertFalse(isNewer("v2.0.0", "2.0.0"))
        assertFalse(isNewer("1.9.9", "2.0.0"))
        assertFalse(isNewer("", "2.0.0"))
    }

    @Test
    fun plainFilesAreTheirOwnEntryAndArchivesShareOne() {
        assertEquals("trailer.mp4", LinkParser.groupNameOf("trailer.mp4"))
        assertEquals("trailer.srt", LinkParser.groupNameOf("trailer.srt"))
        assertEquals("sekiro", LinkParser.groupNameOf("sekiro.part2.rar"))
        assertEquals(FileKind.VIDEO, FileKind.of("trailer.mp4"))
        assertEquals(FileKind.APP, FileKind.of("launcher-setup.apk"))
        assertEquals(FileKind.ARCHIVE, FileKind.of("sekiro.part2.rar"))
        assertEquals(FileKind.OTHER, FileKind.of("fix-saves.bat"))
    }
}
