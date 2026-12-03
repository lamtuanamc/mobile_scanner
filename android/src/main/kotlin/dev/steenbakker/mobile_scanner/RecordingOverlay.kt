package dev.steenbakker.mobile_scanner

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Typeface
import androidx.camera.effects.Frame
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.SimpleTimeZone
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToInt

/** Text burned into recorded frames: an optional title line and the frame's date and time. */
class RecordingOverlay(title: String?, utcOffsetSeconds: Int) {
    private val title = title?.trim()?.takeIf { it.isNotEmpty() }
    private val formatter = SimpleDateFormat("dd-MM-yyyy HH:mm:ss", Locale.US).apply {
        timeZone = SimpleTimeZone(utcOffsetSeconds * 1000, "overlay")
    }

    fun lines(timeMillis: Long): List<String> = listOfNotNull(title, formatter.format(Date(timeMillis)))

    companion object {
        /** Parses the `overlay` argument of `startRecording`, or null when absent. */
        fun fromArguments(arguments: Any?): RecordingOverlay? {
            val map = arguments as? Map<*, *> ?: return null
            return RecordingOverlay(map["title"] as? String, (map["utcOffsetSeconds"] as? Number)?.toInt() ?: 0)
        }
    }
}

/**
 * Maps upright display coordinates of a frame back to its buffer. CameraX shows a buffer
 * by cropping it, rotating it clockwise, then mirroring it.
 */
data class FrameGeometry(
    val cropLeft: Int,
    val cropTop: Int,
    val cropWidth: Int,
    val cropHeight: Int,
    val rotationDegrees: Int,
    val mirroring: Boolean,
) {
    private val quarterTurns = ((rotationDegrees % 360 + 360) % 360) / 90
    val displayWidth = if (quarterTurns % 2 == 0) cropWidth else cropHeight
    val displayHeight = if (quarterTurns % 2 == 0) cropHeight else cropWidth

    fun toBuffer(x: Float, y: Float): Pair<Float, Float> {
        val unmirroredX = if (mirroring) displayWidth - x else x
        val (croppedX, croppedY) = when (quarterTurns) {
            1 -> y to cropHeight - unmirroredX
            2 -> cropWidth - unmirroredX to cropHeight - y
            3 -> cropWidth - y to unmirroredX
            else -> unmirroredX to y
        }
        return croppedX + cropLeft to croppedY + cropTop
    }
}

/**
 * Draws the current [overlay] in the top-left corner of the recorded video through a CameraX
 * `OverlayEffect`. The effect keeps the last drawn overlay, so it is only redrawn when the text
 * (once a second) or the frame geometry changes. [draw] runs on the effect's handler thread.
 */
class RecordingOverlayDrawer {
    @Volatile
    var overlay: RecordingOverlay? = null
        private set

    @Volatile
    private var drawn = false

    @Volatile
    private var failed = false

    private var drawnKey: Any? = null
    private val textPaint by lazy {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = Typeface.DEFAULT_BOLD
        }
    }
    private val boxPaint by lazy { Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(115, 0, 0, 0) } }

    /** Draws [overlay] on the frames from now on. */
    fun start(overlay: RecordingOverlay?) {
        drawn = false
        failed = false
        this.overlay = overlay
    }

    /** Called when the effect fails, so the recording may miss the overlay. */
    fun fail() {
        failed = true
    }

    /**
     * Stops drawing and returns whether the overlay was drawn since [start] without the effect
     * failing. Once drawn, the effect keeps it on every following frame.
     */
    fun stop(): Boolean {
        val overlaid = overlay != null && drawn && !failed
        overlay = null
        return overlaid
    }

    fun draw(frame: Frame): Boolean {
        val crop = frame.cropRect
        val geometry = FrameGeometry(crop.left, crop.top, crop.width(), crop.height(), frame.rotationDegrees, frame.isMirroring)
        val lines = overlay?.lines(System.currentTimeMillis())
        // CameraX clears the overlay when the frame size changes.
        val key = lines?.let { Triple(it, geometry, frame.size) }
        if (key != drawnKey) {
            val canvas = frame.overlayCanvas
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            if (lines != null) drawLines(canvas, geometry, lines)
            drawnKey = key
        }
        if (lines != null) drawn = true
        return true
    }

    private fun drawLines(canvas: Canvas, geometry: FrameGeometry, lines: List<String>) {
        val width = geometry.displayWidth.toFloat()
        val height = geometry.displayHeight.toFloat()
        val display = floatArrayOf(0f, 0f, width, 0f, 0f, height)
        val buffer = FloatArray(display.size)
        for (index in display.indices step 2) {
            val (bufferX, bufferY) = geometry.toBuffer(display[index], display[index + 1])
            buffer[index] = bufferX
            buffer[index + 1] = bufferY
        }
        val displayToBuffer = Matrix().apply { setPolyToPoly(display, 0, buffer, 0, 3) }

        val fontSize = (min(width, height) * 0.037f).roundToInt().toFloat()
        textPaint.textSize = fontSize
        val metrics = textPaint.fontMetrics
        val lineHeight = ceil(metrics.descent - metrics.ascent)
        val lineSpacing = (fontSize * 0.2f).roundToInt()
        val padding = (fontSize * 0.35f).roundToInt()
        val margin = (fontSize * 0.6f).roundToInt()
        val textWidth = lines.maxOf { textPaint.measureText(it) }
        val box = RectF(
            margin.toFloat(),
            margin.toFloat(),
            margin + textWidth + padding * 2,
            margin + lineHeight * lines.size + lineSpacing * (lines.size - 1) + padding * 2,
        )
        val radius = (fontSize * 0.25f).roundToInt().toFloat()

        canvas.save()
        canvas.concat(displayToBuffer)
        canvas.drawRoundRect(box, radius, radius, boxPaint)
        lines.forEachIndexed { index, line ->
            val top = box.top + padding + index * (lineHeight + lineSpacing)
            canvas.drawText(line, box.left + padding, top - metrics.ascent, textPaint)
        }
        canvas.restore()
    }
}
