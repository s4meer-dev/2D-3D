package dev.capturekit.video

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import org.json.JSONArray
import org.json.JSONObject

/**
 * A frame set (roomscan-recon docs/FRAMES.md, ADR 0041): the frames picked from one video, as a folder
 * `frames.json` + `frames/NNNNNN.jpg`. frames.json is written last, so its presence means the set is complete.
 */
object FrameSet {
    const val MANIFEST = "frames.json"
    const val FORMAT = "roomscan.frames"
    const val VERSION = 1
    const val DIR = "frames"
    /** The server refuses sets with fewer frames (frameset.MIN_FRAMES). */
    const val MIN_FRAMES_SERVER = 20
    private val ID = Regex("(?!\\.+$)[A-Za-z0-9_.-]{1,128}")

    data class Frame(val file: String, val tMs: Long, val sharpness: Double, val sha256: String)

    data class Source(val kind: String, val durationMs: Long, val width: Int, val height: Int, val rotationDeg: Int, val fps: Double?)

    data class Doc(
        val id: String, val name: String, val createdMs: Long,
        val deviceModel: String, val os: String, val appVersion: String,
        val source: Source, val candidates: Int, val blurry: Int, val overlap: Double, val extractMs: Long,
        val focalPx: Double?, val width: Int, val height: Int, val frames: List<Frame>,
    )

    fun isFrameSet(dir: File) = File(dir, MANIFEST).isFile

    /** "vid_20261203_101500" in UTC, so ids sort by time. */
    fun newId(nowMs: Long): String = "vid_" + utc("yyyyMMdd_HHmmss").format(Date(nowMs))

    fun validId(id: String) = ID.matches(id)

    fun toJson(d: Doc): String {
        require(validId(d.id)) { "bad id" }
        val frames = JSONArray()
        for (f in d.frames) frames.put(JSONObject().put("file", f.file).put("t_ms", f.tMs).put("sharpness", Math.round(f.sharpness * 100) / 100.0).put("sha256", f.sha256))
        val src = JSONObject().put("kind", d.source.kind).put("duration_ms", d.source.durationMs).put("width", d.source.width)
            .put("height", d.source.height).put("rotation_deg", d.source.rotationDeg)
        d.source.fps?.let { src.put("fps", Math.round(it * 1000) / 1000.0) }
        return JSONObject()
            .put("format", FORMAT).put("version", VERSION).put("id", d.id).put("name", d.name.take(120))
            .put("created", utc("yyyy-MM-dd'T'HH:mm:ss'Z'").format(Date(d.createdMs)))
            .put("device", JSONObject().put("model", d.deviceModel).put("os", d.os).put("app_version", d.appVersion))
            .put("source", src)
            .put("selection", JSONObject().put("method", "overlap-sharpness-1").put("candidates", d.candidates).put("picked", d.frames.size)
                .put("blurry", d.blurry).put("overlap_target", d.overlap).put("extract_ms", d.extractMs))
            .put("camera", JSONObject().put("focal_px", d.focalPx ?: JSONObject.NULL).put("source", if (d.focalPx != null) "camera2" else "none"))
            .put("width", d.width).put("height", d.height)
            .put("frames", frames)
            .toString(1)
    }

    /** What the app shows of a finished set; null when the text is not a frame set. */
    data class Info(val id: String, val name: String, val frames: Int, val durationMs: Long, val candidates: Int, val width: Int, val height: Int, val files: List<String>)

    fun read(text: String): Info? = try {
        val o = JSONObject(text)
        if (o.optString("format") != FORMAT || o.optInt("version") != VERSION) null else {
            val a = o.getJSONArray("frames")
            val files = (0 until a.length()).map { a.getJSONObject(it).getString("file") }
            val id = o.getString("id")
            if (!validId(id) || files.any { !it.startsWith("$DIR/") || it.contains("..") }) null
            else Info(id, o.optString("name"), files.size, o.optJSONObject("source")?.optLong("duration_ms") ?: 0,
                o.optJSONObject("selection")?.optInt("candidates") ?: 0, o.optInt("width"), o.optInt("height"), files)
        }
    } catch (_: org.json.JSONException) { null }

    private fun utc(p: String) = SimpleDateFormat(p, Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
}
