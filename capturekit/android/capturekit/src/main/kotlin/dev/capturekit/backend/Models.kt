package dev.capturekit.backend

import org.json.JSONArray
import org.json.JSONObject

/** What the server says about itself (GET /api/v1/health). */
data class Health(val id: String, val name: String, val version: String, val gpu: String?, val usb: Boolean)

/** Floor plan of a finished scan: outline corners in metres (first corner repeated nowhere) and one length per edge. */
data class FloorPlan(val outline: List<Pair<Float, Float>>, val edgesM: List<Float>)

/** Measurements of a finished scan; null = the pipeline could not determine it. */
data class ScanSummary(
    val floorAreaM2: Double?, val ceilingHeightM: Double?, val wallCount: Int, val perimeterM: Double?, val volumeM3: Double?,
    val photosUsed: Int, val photosTotal: Int, val points: Int, val triangles: Int,
    val scaleConfidence: Double?, val warnings: List<String>, val plan: FloorPlan,
)

enum class RemoteState { QUEUED, PROCESSING, DONE, FAILED, UNKNOWN }

/** One scan on the server. */
data class RemoteScan(
    val id: String, val state: RemoteState, val label: String, val progress: Float, val error: String?,
    val summary: ScanSummary?, val files: Map<String, Long>,
)

/** Server JSON -> models. Missing or odd fields become null / defaults, never an exception for a well-formed document. */
object BackendJson {
    /** Null when the answer is not from a Room Scan server. */
    fun health(text: String): Health? {
        val o = obj(text) ?: return null
        if (o.optString("service") != "roomscan") return null
        return Health(o.optString("id"), o.optString("name", "Computer"), o.optString("version"), str(o, "gpu"), o.optBoolean("usb"))
    }

    fun scans(text: String): List<RemoteScan> {
        val a = obj(text)?.optJSONArray("scans") ?: return emptyList()
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.mapNotNull(::scan)
    }

    fun scan(text: String): RemoteScan? = obj(text)?.let(::scan)

    fun summary(text: String): ScanSummary? = obj(text)?.let(::summary)

    /** The human-readable reason of an error answer, or null. FastAPI validation errors carry no usable sentence. */
    fun error(text: String): String? = obj(text)?.let { str(it, "error") }

    private fun scan(o: JSONObject): RemoteScan? {
        val id = str(o, "id") ?: return null
        val state = when (o.optString("state")) {
            "queued" -> RemoteState.QUEUED
            "processing" -> RemoteState.PROCESSING
            "done" -> RemoteState.DONE
            "failed" -> RemoteState.FAILED
            else -> RemoteState.UNKNOWN
        }
        val files = HashMap<String, Long>()
        o.optJSONObject("files")?.let { f -> for (k in f.keys()) files[k] = f.optLong(k) }
        val p = o.optDouble("progress", 0.0).takeIf { it.isFinite() } ?: 0.0
        return RemoteScan(id, state, o.optString("label"), p.coerceIn(0.0, 1.0).toFloat(), str(o, "error"), o.optJSONObject("summary")?.let(::summary), files)
    }

    private fun summary(o: JSONObject): ScanSummary {
        val plan = o.optJSONObject("plan")
        val outline = plan?.optJSONArray("outline").orEmpty().mapNotNull { (it as? JSONArray)?.let { p -> p.optDouble(0).toFloat() to p.optDouble(1).toFloat() } }
        val edges = plan?.optJSONArray("edges_m").orEmpty().mapNotNull { (it as? Number)?.toFloat() }
        val valid = outline.size >= 3 && outline.size == edges.size && outline.all { it.first.isFinite() && it.second.isFinite() }
        return ScanSummary(
            num(o, "floor_area_m2"), num(o, "ceiling_height_m"), o.optInt("wall_count"), num(o, "perimeter_m"), num(o, "volume_m3"),
            o.optInt("photos_used"), o.optInt("photos_total"), o.optInt("points"), o.optInt("triangles"), num(o, "scale_confidence"),
            o.optJSONArray("warnings").orEmpty().mapNotNull { it as? String },
            if (valid) FloorPlan(outline, edges) else FloorPlan(emptyList(), emptyList()),
        )
    }

    private fun obj(text: String): JSONObject? = try { JSONObject(text) } catch (_: org.json.JSONException) { null }
    private fun str(o: JSONObject, k: String): String? = if (o.isNull(k)) null else o.optString(k).ifEmpty { null }
    private fun num(o: JSONObject, k: String): Double? = if (o.isNull(k)) null else o.optDouble(k).takeIf { it.isFinite() }
    private fun JSONArray?.orEmpty(): List<Any?> = if (this == null) emptyList() else (0 until length()).map { opt(it) }
}
