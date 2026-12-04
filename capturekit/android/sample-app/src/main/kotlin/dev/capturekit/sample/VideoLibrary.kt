package dev.capturekit.sample

import android.content.Context
import dev.capturekit.video.FrameSet
import java.io.File
import java.io.IOException
import org.json.JSONObject

/**
 * "Video to 3D" projects on this phone (ADR 0041): one folder per video under the app's external files, named by its
 * frame-set id. `project.json` holds what the user sees before the frames exist (name, where the video came from, and
 * why picking the frames failed); `source.mp4` is kept only for videos recorded in the app; the frame set itself is
 * `frames.json` + `frames/`. Blocking disk work: call off the main thread.
 */
object VideoLibrary {
    const val PROJECT = "project.json"
    const val SOURCE = "source.mp4"

    data class Project(val name: String, val kind: String, val createdMs: Long, val error: String?)

    fun root(ctx: Context): File? = ctx.getExternalFilesDir("videos")

    fun dirs(ctx: Context): List<File> = root(ctx)?.listFiles { f -> f.isDirectory && File(f, PROJECT).isFile }?.toList().orEmpty()

    /** A new, empty project folder. [kind] is "camera" or "gallery". */
    fun create(ctx: Context, kind: String, name: String): File {
        val root = root(ctx) ?: throw IOException("The phone's storage is not available.")
        val now = System.currentTimeMillis()
        val base = FrameSet.newId(now)
        var dir = File(root, base)
        var n = 2
        while (dir.exists()) dir = File(root, "${base}_${n++}")
        if (!dir.mkdirs()) throw IOException("A folder for the video could not be made.")
        write(dir, Project(name, kind, now, null))
        return dir
    }

    fun read(dir: File): Project? = try {
        val o = JSONObject(File(dir, PROJECT).readText())
        Project(o.optString("name", "Video"), o.optString("kind", "gallery"), o.optLong("created_ms", dir.lastModified()), o.optString("error").ifEmpty { null })
    } catch (_: IOException) { null } catch (_: org.json.JSONException) { null }

    fun write(dir: File, p: Project) {
        val o = JSONObject().put("name", p.name).put("kind", p.kind).put("created_ms", p.createdMs)
        if (p.error != null) o.put("error", p.error)
        val tmp = File(dir, "$PROJECT.tmp")
        tmp.writeText(o.toString())
        if (!tmp.renameTo(File(dir, PROJECT))) { File(dir, PROJECT).delete(); tmp.renameTo(File(dir, PROJECT)) }
    }
}
