package dev.capturekit.sample.ui

import dev.capturekit.capture.BoxMapping
import org.json.JSONObject

/** Which way to turn a scan's stored (sensor-native) keyframes so they show upright. */
object ScanOrientation {
    /** app_version the native core writes when the app passes none: every scan made before 1.0.0. */
    private const val LEGACY_APP_VERSION = "0.0.1"
    /** Before 1.0.0 the capture screen was locked to landscape and the rotation was never recorded. */
    private const val LEGACY_DISPLAY_DEG = 90

    /**
     * Clockwise degrees for a scan from its camera.json and manifest.json texts (null = file missing), given the back
     * camera's [sensorDeg]. Unreadable files fall back to a portrait phone.
     */
    fun uprightDeg(cameraJson: String?, manifestJson: String?, sensorDeg: Int): Int {
        val version = obj(manifestJson)?.optJSONObject("device")?.optString("app_version")
        val display = if (version == LEGACY_APP_VERSION) LEGACY_DISPLAY_DEG else recorded(cameraJson) ?: 0
        return BoxMapping.uprightRotation(sensorDeg, display)
    }

    private fun recorded(cameraJson: String?): Int? =
        obj(cameraJson)?.optJSONObject("orientation")?.takeIf { it.has("display_rotation_deg") }?.optInt("display_rotation_deg")

    private fun obj(text: String?): JSONObject? = text?.let { try { JSONObject(it) } catch (_: org.json.JSONException) { null } }
}
