package ir.hooshrang.paintscanner

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.max

internal class ScanOverlay @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(1.4f) }
    private val target = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Color.WHITE; strokeWidth = dp(1.8f) }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = dp(11f); setShadowLayer(dp(3f), 0f, dp(1f), Color.BLACK) }
    private val badge = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xD9101820.toInt(); style = Paint.Style.FILL }
    private var frame: FrameResult? = null
    private var mode: ScanMode = ScanMode.DETECT
    private var scanType: ScanType = ScanType.FRAME
    private var scanning = false
    private var referenceLocked = false
    private var sensitivity = 1f

    fun update(frameResult: FrameResult?, selectedMode: ScanMode, type: ScanType, scanActive: Boolean, hasReference: Boolean, sensitivityValue: Float) {
        frame = frameResult; mode = selectedMode; scanType = type
        scanning = scanActive; referenceLocked = hasReference; sensitivity = sensitivityValue
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val current = frame
        if (scanning && current != null && mode != ScanMode.INVERT) {
            val scale = max(width.toFloat() / current.displayWidth.coerceAtLeast(1), height.toFloat() / current.displayHeight.coerceAtLeast(1))
            val renderW = current.displayWidth * scale
            val renderH = current.displayHeight * scale
            val offsetX = (width - renderW) / 2f
            val offsetY = (height - renderH) / 2f
            val threshold = (0.56f / sensitivity).coerceIn(0.25f, 0.85f)
            current.tiles.forEach { tile ->
                val score = tile.score(mode)
                if (score >= threshold) {
                    val rect = RectF(
                        offsetX + tile.box.left * renderW,
                        offsetY + tile.box.top * renderH,
                        offsetX + tile.box.right * renderW,
                        offsetY + tile.box.bottom * renderH
                    )
                    val color = when {
                        score >= 0.78f -> Color.rgb(250, 67, 62)
                        score >= 0.62f -> Color.rgb(255, 145, 45)
                        else -> Color.rgb(255, 208, 70)
                    }
                    fill.color = color; fill.alpha = 52 + (score * 85).toInt().coerceIn(0, 85)
                    stroke.color = color; stroke.alpha = 230
                    canvas.drawRoundRect(rect, dp(2f), dp(2f), fill)
                    canvas.drawRoundRect(rect, dp(2f), dp(2f), stroke)
                    val scoreLabel = String.format(java.util.Locale.US, "%.1f", score * 10f)
                    val labelY = (rect.top - dp(4f)).coerceAtLeast(dp(18f))
                    canvas.drawText(scoreLabel, rect.left + dp(3f), labelY, text)
                }
            }
        }

        val targetRect = RectF(width * 0.39f, height * 0.39f, width * 0.61f, height * 0.61f)
        target.color = if (referenceLocked) Color.rgb(48, 221, 148) else Color.WHITE
        canvas.drawRoundRect(targetRect, dp(8f), dp(8f), target)
        canvas.drawLine(targetRect.centerX() - dp(12f), targetRect.centerY(), targetRect.centerX() + dp(12f), targetRect.centerY(), target)
        canvas.drawLine(targetRect.centerX(), targetRect.centerY() - dp(12f), targetRect.centerX(), targetRect.centerY() + dp(12f), target)

        if (!referenceLocked) {
            canvas.drawText("ناحیه سالم را در کادر قرار دهید و مرجع را قفل کنید", dp(14f), height * 0.365f, text)
        }
        if (scanType == ScanType.MULTI_ANGLE && scanning && current != null) {
            val label = "MULTI-ANGLE  •  ${current.multiAngleFrameCount} frames  •  Track ${(current.trackingQuality * 100).toInt()}%"
            val widthText = text.measureText(label)
            val r = RectF(width - widthText - dp(26f), height * 0.17f, width - dp(10f), height * 0.17f + dp(26f))
            canvas.drawRoundRect(r, dp(8f), dp(8f), badge)
            canvas.drawText(label, r.left + dp(8f), r.centerY() + dp(4f), text)
        }
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density
}
