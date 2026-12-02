package dev.capturekit.sample.ui

import org.json.JSONObject
import java.io.File

/** Whether a scan has enough for a 3D model: [AppModel.MIN_PHOTOS] photos, or a walk-around video of [MIN_VIDEO_S]. */
object ScanReadiness {
    /** The backend picks frames from the video by motion; 20 s of slow walking gives well over its minimum. */
    const val MIN_VIDEO_S = 20

    fun enough(photos: Int, videoSeconds: Double): Boolean = photos >= AppModel.MIN_PHOTOS || videoSeconds >= MIN_VIDEO_S

    /** Length of the scan video from video/frames.json (first to last frame), 0 when there is none or it is unreadable. */
    fun videoSeconds(framesJson: String?): Double = try {
        val t = JSONObject(framesJson ?: return 0.0).optJSONArray("t_ns") ?: return 0.0
        if (t.length() < 2) 0.0 else (t.getLong(t.length() - 1) - t.getLong(0)) / 1e9
    } catch (_: org.json.JSONException) { 0.0 }

    fun videoSeconds(dir: File): Double =
        videoSeconds(File(dir, "video/frames.json").takeIf { it.isFile }?.let { f -> try { f.readText() } catch (_: java.io.IOException) { null } })
}
