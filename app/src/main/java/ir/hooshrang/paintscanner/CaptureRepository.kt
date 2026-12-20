package ir.hooshrang.paintscanner

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

internal data class CaptureRecord(
    val id: String,
    val createdAt: Long,
    val mode: String,
    val label: String,
    val imagePath: String,
    val summary: String,
    val suspiciousTiles: Int,
    val frameCount: Int,
    val trackedShift: Int
)

internal class CaptureRepository(private val context: Context) {
    private val prefs = context.getSharedPreferences("paint_scan_captures", Context.MODE_PRIVATE)
    private val key = "records"

    fun all(): List<CaptureRecord> {
        val array = try { JSONArray(prefs.getString(key, "[]") ?: "[]") } catch (_: Throwable) { JSONArray() }
        val result = ArrayList<CaptureRecord>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val path = item.optString("imagePath")
            if (path.isBlank() || !File(path).exists()) continue
            result += CaptureRecord(
                id = item.optString("id"),
                createdAt = item.optLong("createdAt"),
                mode = item.optString("mode"),
                label = item.optString("label"),
                imagePath = path,
                summary = item.optString("summary"),
                suspiciousTiles = item.optInt("suspiciousTiles"),
                frameCount = item.optInt("frameCount"),
                trackedShift = item.optInt("trackedShift")
            )
        }
        return result.sortedByDescending { it.createdAt }
    }

    fun save(
        bitmap: Bitmap,
        mode: String,
        label: String,
        summary: String,
        suspiciousTiles: Int,
        frameCount: Int,
        trackedShift: Int
    ): CaptureRecord {
        val id = UUID.randomUUID().toString()
        val directory = File(context.filesDir, "captures").apply { mkdirs() }
        val file = File(directory, "capture_$id.jpg")
        FileOutputStream(file).use { output ->
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 92, output)) { "فشرده‌سازی تصویر ناموفق بود" }
        }
        val record = CaptureRecord(
            id = id,
            createdAt = System.currentTimeMillis(),
            mode = mode,
            label = label,
            imagePath = file.absolutePath,
            summary = summary,
            suspiciousTiles = suspiciousTiles,
            frameCount = frameCount,
            trackedShift = trackedShift
        )
        val records = all().toMutableList()
        records.add(0, record)
        persist(records.take(100))
        return record
    }

    fun updateLabel(id: String, label: String) {
        persist(all().map { if (it.id == id) it.copy(label = label) else it })
    }

    fun delete(id: String) {
        val remaining = all().filterNot { record ->
            if (record.id == id) File(record.imagePath).delete()
            record.id == id
        }
        persist(remaining)
    }

    fun imageUri(record: CaptureRecord): Uri {
        return FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            File(record.imagePath)
        )
    }

    fun dateText(timestamp: Long): String =
        SimpleDateFormat("yyyy/MM/dd  HH:mm", Locale.getDefault()).format(Date(timestamp))

    private fun persist(records: List<CaptureRecord>) {
        val array = JSONArray()
        records.forEach { record ->
            array.put(JSONObject().apply {
                put("id", record.id)
                put("createdAt", record.createdAt)
                put("mode", record.mode)
                put("label", record.label)
                put("imagePath", record.imagePath)
                put("summary", record.summary)
                put("suspiciousTiles", record.suspiciousTiles)
                put("frameCount", record.frameCount)
                put("trackedShift", record.trackedShift)
            })
        }
        prefs.edit().putString(key, array.toString()).apply()
    }
}
