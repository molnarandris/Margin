package io.github.molnarandris.margin.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.ui.geometry.Offset
import io.github.molnarandris.margin.ui.pdfviewer.InkStroke
import io.github.molnarandris.margin.ui.pdfviewer.ScribbleConfig
import io.github.molnarandris.margin.ui.pdfviewer.ScribbleDecision
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Everything needed to replay a scribble-to-erase decision offline. */
data class ScribbleReport(
    /** "false_positive" (erased but shouldn't have) or "false_negative" (missed scribble). */
    val verdict: String,
    val scribblePoints: List<Offset>,   // normalized
    val scribbleTimesMs: List<Float>,
    val pageStrokes: List<InkStroke>,   // strokes on the page when the scribble was drawn
    val decision: ScribbleDecision,
    val config: ScribbleConfig,
    val pageWidthPt: Float,
    val pageHeightPt: Float,
    /** Millimetres one page point spanned on screen (captures zoom and screen density). */
    val screenMmPerPt: Float,
    val erasedIds: List<Int>,
)

/**
 * Writes scribble reports as JSON to Documents/Margin/scribble-reports/ (via MediaStore, so
 * no storage permission is needed). Coordinates are stored in PDF points, y down.
 */
class ScribbleReportWriter(private val context: Context) {

    suspend fun write(report: ScribbleReport): Uri? = withContext(Dispatchers.IO) {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "scribble-${report.verdict}-$stamp.json")
            put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOCUMENTS}/Margin/scribble-reports")
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
            ?: return@withContext null
        try {
            resolver.openOutputStream(uri)?.use { it.write(toJson(report, stamp).toString(1).toByteArray()) }
            uri
        } catch (e: Exception) {
            android.util.Log.e("ScribbleReportWriter", "Failed to write report", e)
            resolver.delete(uri, null, null)
            null
        }
    }

    private fun toJson(r: ScribbleReport, stamp: String): JSONObject {
        val w = r.pageWidthPt; val h = r.pageHeightPt
        fun pts(points: List<Offset>, times: List<Float>? = null) = JSONArray().apply {
            points.forEachIndexed { i, p ->
                put(JSONArray().apply {
                    put(round2(p.x * w)); put(round2(p.y * h))
                    if (times != null) put(round2(times.getOrElse(i) { 0f }))
                })
            }
        }
        val f = r.decision.features
        return JSONObject().apply {
            put("format", "margin-scribble-report/1")
            put("createdAt", stamp)
            put("appVersion", appVersion())
            put("verdict", r.verdict)
            put("page", JSONObject().apply { put("widthPt", w); put("heightPt", h); put("screenMmPerPt", r.screenMmPerPt) })
            put("scribble", JSONObject().apply { put("points_xyt", pts(r.scribblePoints, r.scribbleTimesMs)) })
            put("decision", JSONObject().apply {
                put("isScribble", r.decision.isScribble)
                put("rejectedBy", r.decision.rejectedBy ?: JSONObject.NULL)
                put("targetIds", JSONArray(r.decision.targetIds))
                put("candidateCoverage", JSONObject().apply {
                    r.decision.candidateCoverage.forEach { (id, c) -> put(id.toString(), round2(c)) }
                })
                put("features", JSONObject().apply {
                    put("lengthPt", f.lengthPt); put("extentMajorPt", f.extentMajorPt)
                    put("extentMinorPt", f.extentMinorPt); put("reversals", f.reversals)
                    put("density", f.density); put("durationMs", f.durationMs)
                    put("speedMmPerSec", f.speedMmPerSec); put("onInkFraction", f.onInkFraction)
                })
            })
            put("erasedIds", JSONArray(r.erasedIds))
            put("config", JSONObject().apply {
                val c = r.config
                put("minReversals", c.minReversals); put("reversalHysteresis", c.reversalHysteresis)
                put("minDensity", c.minDensity); put("minSpeedMmPerSec", c.minSpeedMmPerSec)
                put("minOnInkFraction", c.minOnInkFraction); put("onInkDistancePt", c.onInkDistancePt)
                put("minTargetCoverage", c.minTargetCoverage); put("coverageMarginPt", c.coverageMarginPt)
                put("minLengthPt", c.minLengthPt)
            })
            put("strokes", JSONArray().apply {
                r.pageStrokes.forEach { s ->
                    put(JSONObject().apply {
                        put("id", s.id); put("widthPt", s.thickness.widthPt)
                        put("points_xy", pts(s.points))
                    })
                }
            })
        }
    }

    private fun appVersion(): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"
    } catch (e: Exception) { "?" }

    private fun round2(v: Float): Double = Math.round(v * 100.0) / 100.0
}
