package ir.hooshrang.paintscanner

import android.graphics.Rect
import android.os.SystemClock
import androidx.camera.core.ImageProxy
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

internal enum class ScanMode(val titleFa: String, val titleEn: String) {
    DETECT("تشخیص زنده", "Detect"),
    COLOR("اختلاف رنگ", "Color Difference"),
    SURFACE("بافت سطح", "Surface"),
    GLOSS("مسیر براقیت", "Gloss Trail"),
    INVERT("معکوس", "Invert")
}

internal enum class ScanType { FRAME, MULTI_ANGLE }

internal data class NormalizedBox(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
)

internal data class TileFeature(
    val row: Int,
    val column: Int,
    var box: NormalizedBox,
    val l: Double,
    val a: Double,
    val b: Double,
    val texture: Double,
    val gloss: Double,
    val luma: Double,
    var detectScore: Float = 0f,
    var colorScore: Float = 0f,
    var surfaceScore: Float = 0f,
    var glossScore: Float = 0f
) {
    fun score(mode: ScanMode): Float = when (mode) {
        ScanMode.DETECT -> detectScore
        ScanMode.COLOR -> colorScore
        ScanMode.SURFACE -> surfaceScore
        ScanMode.GLOSS -> glossScore
        ScanMode.INVERT -> 0f
    }
}

internal data class FrameResult(
    val displayWidth: Int,
    val displayHeight: Int,
    val columns: Int,
    val rows: Int,
    val tiles: List<TileFeature>,
    val timestampMs: Long,
    val multiAngleFrameCount: Int = 0,
    val trackedShift: Int = 0,
    val trackingQuality: Float = 0f
)

internal data class ReferenceProfile(
    val l: Double,
    val a: Double,
    val b: Double,
    val texture: Double,
    val gloss: Double
)

/**
 * On-device, non-ML optical screening pipeline.
 * It computes relative color, texture and highlight differences from CameraX YUV frames.
 * Multi-angle mode uses translation-only visual frame registration and a local highlight map.
 * It is NOT ARCore six-degree-of-freedom tracking and it is not a paint-thickness measurement.
 */
internal class PaintFrameProcessor {
    private val columns = 24
    private val rows = 18
    private val samplesPerAxis = 4
    private var lastFrameAt = 0L

    @Volatile private var reference: ReferenceProfile? = null
    @Volatile private var latestFrame: FrameResult? = null
    @Volatile private var sensitivity: Float = 1.0f
    @Volatile private var multiAngleEnabled = false
    private val glossTracker = GlossTrailTracker(columns, rows)

    fun hasReference(): Boolean = reference != null
    fun latest(): FrameResult? = latestFrame
    fun setSensitivity(value: Float) { sensitivity = value.coerceIn(0.5f, 2.0f) }

    @Synchronized
    fun lockReferenceFromLatestFrame(): Boolean {
        val frame = latestFrame ?: return false
        val centerTiles = frame.tiles.filter {
            it.box.left >= 0.36f && it.box.right <= 0.64f &&
                it.box.top >= 0.34f && it.box.bottom <= 0.66f
        }
        if (centerTiles.size < 4) return false
        reference = ReferenceProfile(
            l = median(centerTiles.map { it.l }),
            a = median(centerTiles.map { it.a }),
            b = median(centerTiles.map { it.b }),
            texture = median(centerTiles.map { it.texture }),
            gloss = median(centerTiles.map { it.gloss })
        )
        return true
    }

    @Synchronized fun clearReference() { reference = null }

    @Synchronized
    fun startMultiAngle() {
        glossTracker.reset()
        multiAngleEnabled = true
    }

    @Synchronized
    fun stopMultiAngle() { multiAngleEnabled = false }

    fun analyze(image: ImageProxy, onFrame: (FrameResult) -> Unit, onError: (String) -> Unit) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastFrameAt < 110L) {
            image.close()
            return
        }
        lastFrameAt = now
        try {
            val frame = extractFrame(image)
            applyReferenceScores(frame)
            val tracked = if (multiAngleEnabled) glossTracker.update(frame) else frame
            latestFrame = tracked
            onFrame(tracked)
        } catch (t: Throwable) {
            onError(t.message ?: "خطا در پردازش تصویر دوربین")
        } finally {
            image.close()
        }
    }

    private fun applyReferenceScores(frame: FrameResult) {
        val ref = reference
        val medianL = median(frame.tiles.map { it.l })
        val fallback = ReferenceProfile(
            medianL,
            median(frame.tiles.map { it.a }),
            median(frame.tiles.map { it.b }),
            median(frame.tiles.map { it.texture }),
            median(frame.tiles.map { it.gloss })
        )
        val baseline = ref ?: fallback
        val exposureOffset = medianL - baseline.l
        val factor = sensitivity
        for (tile in frame.tiles) {
            // Reference-based color comparison (Color Difference mode).
            val dl = (tile.l - exposureOffset) - baseline.l
            val da = tile.a - baseline.a
            val db = tile.b - baseline.b
            val deltaE76 = sqrt(dl * dl + da * da + db * db)
            tile.colorScore = unit((deltaE76 / 18.0 * factor).toFloat())

            val textureRatio = ln((tile.texture + 0.018) / (baseline.texture + 0.018))
            tile.surfaceScore = unit((abs(textureRatio) / 1.1 * factor).toFloat())
            tile.glossScore = unit((abs(tile.gloss - baseline.gloss) * 3.0 * factor).toFloat())
        }

        // Detect mode is intentionally different: compare each tile with its local
        // neighbourhood, so isolated tint changes can be framed without a locked reference.
        frame.tiles.forEach { tile ->
            val localLs = ArrayList<Double>(24)
            val localAs = ArrayList<Double>(24)
            val localBs = ArrayList<Double>(24)
            for (nr in max(0, tile.row - 2)..min(rows - 1, tile.row + 2)) {
                for (nc in max(0, tile.column - 2)..min(columns - 1, tile.column + 2)) {
                    if (nr == tile.row && nc == tile.column) continue
                    val neighbour = frame.tiles[nr * columns + nc]
                    localLs.add(neighbour.l); localAs.add(neighbour.a); localBs.add(neighbour.b)
                }
            }
            if (localLs.size >= 4) {
                val localL = median(localLs)
                val localA = median(localAs)
                val localB = median(localBs)
                val localDelta = sqrt(
                    ((tile.l - localL) * (tile.l - localL)) +
                        ((tile.a - localA) * (tile.a - localA)) +
                        ((tile.b - localB) * (tile.b - localB))
                )
                tile.detectScore = unit((localDelta / 14.0 * factor).toFloat())
            } else {
                tile.detectScore = 0f
            }
        }
    }

    private fun extractFrame(image: ImageProxy): FrameResult {
        require(image.planes.size >= 3) { "فرمت فریم دوربین پشتیبانی نمی‌شود" }
        val crop = Rect(image.cropRect)
        val cropWidth = crop.width().coerceAtLeast(1)
        val cropHeight = crop.height().coerceAtLeast(1)
        val rotation = image.imageInfo.rotationDegrees
        val displayWidth = if (rotation == 90 || rotation == 270) cropHeight else cropWidth
        val displayHeight = if (rotation == 90 || rotation == 270) cropWidth else cropHeight
        val yp = image.planes[0]
        val up = image.planes[1]
        val vp = image.planes[2]
        val yBuffer = yp.buffer.duplicate()
        val uBuffer = up.buffer.duplicate()
        val vBuffer = vp.buffer.duplicate()
        val yBase = yBuffer.position()
        val uBase = uBuffer.position()
        val vBase = vBuffer.position()

        val tiles = ArrayList<TileFeature>(columns * rows)
        for (row in 0 until rows) {
            for (column in 0 until columns) {
                val x0 = crop.left + column * cropWidth / columns
                val x1 = crop.left + (column + 1) * cropWidth / columns
                val y0 = crop.top + row * cropHeight / rows
                val y1 = crop.top + (row + 1) * cropHeight / rows
                val tile = sampleTile(
                    row, column, x0, y0, x1, y1,
                    yBuffer, uBuffer, vBuffer,
                    yBase, uBase, vBase,
                    yp.rowStride, yp.pixelStride,
                    up.rowStride, up.pixelStride,
                    vp.rowStride, vp.pixelStride
                )
                tile.box = transformBox(x0, y0, x1, y1, crop, rotation, displayWidth, displayHeight)
                tiles.add(tile)
            }
        }
        return FrameResult(displayWidth, displayHeight, columns, rows, tiles, SystemClock.elapsedRealtime())
    }

    private fun sampleTile(
        row: Int, column: Int, x0: Int, y0: Int, x1: Int, y1: Int,
        yBuffer: ByteBuffer, uBuffer: ByteBuffer, vBuffer: ByteBuffer,
        yBase: Int, uBase: Int, vBase: Int,
        yRowStride: Int, yPixelStride: Int,
        uRowStride: Int, uPixelStride: Int,
        vRowStride: Int, vPixelStride: Int
    ): TileFeature {
        var sumL = 0.0; var sumA = 0.0; var sumB = 0.0
        var sumY = 0.0; var highlightCount = 0; var count = 0
        val luma = Array(samplesPerAxis) { DoubleArray(samplesPerAxis) }
        for (sy in 0 until samplesPerAxis) for (sx in 0 until samplesPerAxis) {
            val x = (x0 + ((sx + 0.5) * (x1 - x0) / samplesPerAxis).toInt()).coerceIn(x0, (x1 - 1).coerceAtLeast(x0))
            val y = (y0 + ((sy + 0.5) * (y1 - y0) / samplesPerAxis).toInt()).coerceIn(y0, (y1 - 1).coerceAtLeast(y0))
            val yy = unsigned(yBuffer.get(yBase + y * yRowStride + x * yPixelStride))
            val uu = unsigned(uBuffer.get(uBase + (y / 2) * uRowStride + (x / 2) * uPixelStride))
            val vv = unsigned(vBuffer.get(vBase + (y / 2) * vRowStride + (x / 2) * vPixelStride))
            val rgb = yuvToRgb(yy, uu, vv)
            val lab = rgbToLab(rgb[0], rgb[1], rgb[2])
            sumL += lab[0]; sumA += lab[1]; sumB += lab[2]
            val lum = yy / 255.0
            luma[sy][sx] = lum
            sumY += lum
            if (yy > 222 && abs(uu - 128) + abs(vv - 128) < 58) highlightCount++
            count++
        }
        var gradient = 0.0; var gradientCount = 0
        for (sy in 0 until samplesPerAxis) for (sx in 0 until samplesPerAxis) {
            if (sx + 1 < samplesPerAxis) { gradient += abs(luma[sy][sx] - luma[sy][sx + 1]); gradientCount++ }
            if (sy + 1 < samplesPerAxis) { gradient += abs(luma[sy][sx] - luma[sy + 1][sx]); gradientCount++ }
        }
        val n = count.coerceAtLeast(1)
        return TileFeature(
            row, column, NormalizedBox(0f, 0f, 0f, 0f),
            sumL / n, sumA / n, sumB / n,
            if (gradientCount > 0) gradient / gradientCount else 0.0,
            highlightCount.toDouble() / n,
            sumY / n
        )
    }

    private fun transformBox(left: Int, top: Int, right: Int, bottom: Int, crop: Rect, rotation: Int, displayWidth: Int, displayHeight: Int): NormalizedBox {
        val points = listOf(
            transformPoint(left.toDouble(), top.toDouble(), crop, rotation),
            transformPoint(right.toDouble(), top.toDouble(), crop, rotation),
            transformPoint(left.toDouble(), bottom.toDouble(), crop, rotation),
            transformPoint(right.toDouble(), bottom.toDouble(), crop, rotation)
        )
        return NormalizedBox(
            (points.minOf { it.first } / displayWidth).toFloat().coerceIn(0f, 1f),
            (points.minOf { it.second } / displayHeight).toFloat().coerceIn(0f, 1f),
            (points.maxOf { it.first } / displayWidth).toFloat().coerceIn(0f, 1f),
            (points.maxOf { it.second } / displayHeight).toFloat().coerceIn(0f, 1f)
        )
    }

    private fun transformPoint(x: Double, y: Double, crop: Rect, rotation: Int): Pair<Double, Double> {
        val lx = x - crop.left; val ly = y - crop.top
        return when (rotation) {
            90 -> Pair(crop.height().toDouble() - ly, lx)
            180 -> Pair(crop.width().toDouble() - lx, crop.height().toDouble() - ly)
            270 -> Pair(ly, crop.width().toDouble() - lx)
            else -> Pair(lx, ly)
        }
    }

    private fun yuvToRgb(y: Int, u: Int, v: Int): IntArray {
        val c = (y - 16).coerceAtLeast(0); val d = u - 128; val e = v - 128
        return intArrayOf(
            ((298 * c + 409 * e + 128) shr 8).coerceIn(0, 255),
            ((298 * c - 100 * d - 208 * e + 128) shr 8).coerceIn(0, 255),
            ((298 * c + 516 * d + 128) shr 8).coerceIn(0, 255)
        )
    }

    private fun rgbToLab(red: Int, green: Int, blue: Int): DoubleArray {
        fun linear(value: Int): Double {
            val c = value / 255.0
            return if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        val r = linear(red); val g = linear(green); val b = linear(blue)
        val x = (r * 0.4124 + g * 0.3576 + b * 0.1805) / 0.95047
        val y = r * 0.2126 + g * 0.7152 + b * 0.0722
        val z = (r * 0.0193 + g * 0.1192 + b * 0.9505) / 1.08883
        fun f(t: Double) = if (t > 0.008856) t.pow(1.0 / 3.0) else 7.787 * t + 16.0 / 116.0
        val fx = f(x); val fy = f(y); val fz = f(z)
        return doubleArrayOf(116.0 * fy - 16.0, 500.0 * (fx - fy), 200.0 * (fy - fz))
    }

    private fun median(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted(); val mid = sorted.size / 2
        return if (sorted.size % 2 == 0) (sorted[mid - 1] + sorted[mid]) / 2.0 else sorted[mid]
    }
    private fun unsigned(value: Byte) = value.toInt() and 0xFF
    private fun unit(value: Float) = value.coerceIn(0f, 1f)
}

/**
 * Translation-only frame-to-frame visual alignment for a lightweight multi-frame trail.
 * It is deliberately labelled as visual alignment, not ARCore world-pose reconstruction.
 */
private class GlossTrailTracker(private val columns: Int, private val rows: Int) {
    private val mapColumns = columns * 3
    private val mapRows = rows * 3
    private val sum = DoubleArray(mapColumns * mapRows)
    private val count = IntArray(mapColumns * mapRows)
    private var previous: List<TileFeature>? = null
    private var offsetX = columns
    private var offsetY = rows
    private var frames = 0
    private var totalShift = 0
    private var lastQuality = 0f

    fun reset() {
        sum.fill(0.0); count.fill(0)
        previous = null; offsetX = columns; offsetY = rows
        frames = 0; totalShift = 0; lastQuality = 0f
    }

    fun update(frame: FrameResult): FrameResult {
        val prev = previous
        var bestDx = 0; var bestDy = 0; var bestCost = Double.POSITIVE_INFINITY
        if (prev != null) {
            for (dy in -2..2) for (dx in -3..3) {
                var cost = 0.0; var n = 0
                for (r in 3 until rows - 3 step 2) for (c in 3 until columns - 3 step 2) {
                    val oldR = r + dy; val oldC = c + dx
                    if (oldR !in 0 until rows || oldC !in 0 until columns) continue
                    val a = frame.tiles[r * columns + c]
                    val b = prev[oldR * columns + oldC]
                    cost += abs(a.luma - b.luma) * 0.7 + abs(a.texture - b.texture) * 0.3
                    n++
                }
                val normalized = if (n > 0) cost / n else Double.POSITIVE_INFINITY
                if (normalized < bestCost) { bestCost = normalized; bestDx = dx; bestDy = dy }
            }
            if (bestCost < 0.19) {
                offsetX = (offsetX + bestDx).coerceIn(2, mapColumns - columns - 2)
                offsetY = (offsetY + bestDy).coerceIn(2, mapRows - rows - 2)
                totalShift += abs(bestDx) + abs(bestDy)
                lastQuality = (1.0 - bestCost / 0.19).toFloat().coerceIn(0f, 1f)
            } else {
                lastQuality = 0f
            }
        } else {
            lastQuality = 1f
        }

        frame.tiles.forEach { tile ->
            val gx = tile.column + offsetX
            val gy = tile.row + offsetY
            val index = gy * mapColumns + gx
            if (index in sum.indices) {
                sum[index] += tile.gloss
                count[index] += 1
            }
        }

        frame.tiles.forEach { tile ->
            val gx = tile.column + offsetX; val gy = tile.row + offsetY
            val index = gy * mapColumns + gx
            val own = if (index in count.indices && count[index] > 0) sum[index] / count[index] else tile.gloss
            val neighbors = ArrayList<Double>(24)
            for (dy in -2..2) for (dx in -2..2) {
                if (dx == 0 && dy == 0) continue
                val nx = gx + dx; val ny = gy + dy
                if (nx !in 0 until mapColumns || ny !in 0 until mapRows) continue
                val ni = ny * mapColumns + nx
                if (count[ni] > 0) neighbors += sum[ni] / count[ni]
            }
            if (neighbors.size >= 4 && lastQuality >= 0.15f) {
                val base = neighbors.sorted()[neighbors.size / 2]
                tile.glossScore = ((abs(base - own) / 0.22) * lastQuality.toDouble()).toFloat().coerceIn(0f, 1f)
            } else {
                tile.glossScore = 0f
            }
        }

        previous = frame.tiles.map { it.copy() }
        frames++
        return frame.copy(multiAngleFrameCount = frames, trackedShift = totalShift, trackingQuality = lastQuality)
    }
}
