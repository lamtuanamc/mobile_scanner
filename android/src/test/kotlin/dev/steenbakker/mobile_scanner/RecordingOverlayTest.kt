package dev.steenbakker.mobile_scanner

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

internal class RecordingOverlayTest {
    @Test
    fun lines_printTrimmedTitleAndTimeInOffset() {
        val overlay = RecordingOverlay("  17606.260517.HV.VN ", 7 * 3600)
        assertEquals(listOf("17606.260517.HV.VN", "01-01-1970 07:00:00"), overlay.lines(0))
        assertEquals(listOf("01-01-1970 00:00:59"), RecordingOverlay(" ", 0).lines(59_000))
    }

    @Test
    fun fromArguments_readsMethodChannelMap() {
        assertNull(RecordingOverlay.fromArguments(null))
        val overlay = RecordingOverlay.fromArguments(mapOf("title" to "A", "utcOffsetSeconds" to -3600))
        assertEquals(listOf("A", "01-01-1970 00:00:00"), overlay?.lines(3_600_000))
    }

    @Test
    fun drawer_doesNotReportAnOverlayThatWasNeverDrawn() {
        val drawer = RecordingOverlayDrawer()
        drawer.start(RecordingOverlay("A", 0))
        assertFalse(drawer.stop())
        assertNull(drawer.overlay)
        assertFalse(drawer.stop())
    }

    @Test
    fun geometry_withoutRotationOffsetsByCrop() {
        val geometry = FrameGeometry(10, 20, 1280, 720, 0, false)
        assertEquals(1280, geometry.displayWidth)
        assertEquals(720, geometry.displayHeight)
        assertEquals(10f to 20f, geometry.toBuffer(0f, 0f))
    }

    @Test
    fun geometry_quarterTurnPutsDisplayTopLeftAtBufferBottomLeft() {
        // A landscape buffer shown in portrait: rotating clockwise moves the buffer's
        // bottom-left corner to the display's top-left corner.
        val geometry = FrameGeometry(0, 0, 1280, 720, 90, false)
        assertEquals(720, geometry.displayWidth)
        assertEquals(1280, geometry.displayHeight)
        assertEquals(0f to 720f, geometry.toBuffer(0f, 0f))
        assertEquals(0f to 0f, geometry.toBuffer(720f, 0f))
        assertEquals(1280f to 720f, geometry.toBuffer(0f, 1280f))
    }

    @Test
    fun geometry_halfAndThreeQuarterTurns() {
        assertEquals(1280f to 720f, FrameGeometry(0, 0, 1280, 720, 180, false).toBuffer(0f, 0f))
        assertEquals(1280f to 0f, FrameGeometry(0, 0, 1280, 720, 270, false).toBuffer(0f, 0f))
    }

    @Test
    fun geometry_mirroringFlipsDisplayX() {
        val geometry = FrameGeometry(0, 0, 1280, 720, 270, true)
        // Mirrored after rotation: the display's top-left is the unmirrored top-right.
        assertEquals(1280f to 720f, geometry.toBuffer(0f, 0f))
    }
}
