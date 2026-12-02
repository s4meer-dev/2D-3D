package dev.capturekit.backend

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** A call failed. [message] is fit to show the user. */
class BackendException(val kind: Kind, message: String, cause: Throwable? = null) : IOException(message, cause) {
    enum class Kind { OFFLINE, UNAUTHORIZED, REJECTED, NOT_FOUND, SERVER }
}

/** Blocking HTTP client of the Room Scan server (contract: roomscan-recon docs/SERVER.md). Call off the main thread. */
class BackendClient(baseUrl: String, private val token: String? = null) {
    val base = baseUrl.trimEnd('/')

    /** Null when nothing (or something else) answers at [base]. */
    fun health(timeoutMs: Int = 2_500): Health? = try { BackendJson.health(call("GET", "/api/v1/health", timeoutMs = timeoutMs)) } catch (_: IOException) { null }

    /** Returns the token. */
    fun pair(code: String, device: String): String = token(call("POST", "/api/v1/pair", JSONObject().put("code", code).put("device", device.take(80))))
    fun pairUsb(device: String): String = token(call("POST", "/api/v1/pair/usb", JSONObject().put("device", device.take(80))))
    fun checkToken() { call("GET", "/api/v1/me") }

    fun scans(): List<RemoteScan> = BackendJson.scans(call("GET", "/api/v1/scans"))
    fun scan(id: String): RemoteScan? = try { BackendJson.scan(call("GET", "/api/v1/scans/$id")) } catch (e: BackendException) { if (e.kind == BackendException.Kind.NOT_FOUND) null else throw e }
    fun retry(id: String): RemoteScan? = BackendJson.scan(call("POST", "/api/v1/scans/$id/retry", JSONObject()))
    fun delete(id: String) { try { call("DELETE", "/api/v1/scans/$id") } catch (e: BackendException) { if (e.kind != BackendException.Kind.NOT_FOUND) throw e } }

    /** Downloads one result file to [dest] (written via a temporary file). [onProgress] gets 0..1 when the size is known. */
    fun download(id: String, name: String, dest: File, onProgress: (Float) -> Unit = {}) {
        val c = open("GET", "/api/v1/scans/$id/files/$name", 8_000)
        dest.parentFile?.mkdirs()
        val tmp = File(dest.parentFile, dest.name + ".part")
        try {
            check(c)
            val total = c.contentLengthLong
            var done = 0L
            c.inputStream.use { s ->
                tmp.outputStream().use { o ->
                    val b = ByteArray(1 shl 16)
                    while (true) {
                        val n = s.read(b)
                        if (n < 0) break
                        o.write(b, 0, n); done += n
                        if (total > 0) onProgress((done.toFloat() / total).coerceIn(0f, 1f))
                    }
                }
            }
            if (total > 0 && done != total) throw IOException("incomplete download")
            dest.delete()
            if (!tmp.renameTo(dest)) throw IOException("cannot save $name")
        } catch (e: BackendException) { throw e } catch (e: IOException) { throw offline(e) } finally { tmp.delete(); c.disconnect() }
    }

    private fun token(json: String): String = try { JSONObject(json).getString("token") } catch (e: org.json.JSONException) { throw BackendException(BackendException.Kind.SERVER, "The computer sent an unexpected answer.", e) }

    private fun call(method: String, path: String, body: JSONObject? = null, timeoutMs: Int = 8_000): String {
        val c = open(method, path, timeoutMs)
        try {
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                val bytes = body.toString().toByteArray()
                c.setFixedLengthStreamingMode(bytes.size)
                c.outputStream.use { it.write(bytes) }
            }
            check(c)
            return c.inputStream.use { it.readBytes().decodeToString() }
        } catch (e: BackendException) { throw e } catch (e: IOException) { throw offline(e) } finally { c.disconnect() }
    }

    private fun open(method: String, path: String, timeoutMs: Int): HttpURLConnection = (URL(base + path).openConnection() as HttpURLConnection).apply {
        requestMethod = method
        connectTimeout = minOf(timeoutMs, 4_000)
        readTimeout = timeoutMs
        useCaches = false
        instanceFollowRedirects = false
        if (token != null) setRequestProperty("Authorization", "Bearer $token")
    }

    /** Throws for any status other than 2xx, with the server's own sentence when it sent one. */
    private fun check(c: HttpURLConnection) {
        val code = c.responseCode
        if (code in 200..299) return
        val text = try { c.errorStream?.use { it.readBytes().decodeToString() } } catch (_: IOException) { null }
        val said = text?.let(BackendJson::error)
        throw when (code) {
            401 -> BackendException(BackendException.Kind.UNAUTHORIZED, said ?: "Pair this phone with the computer again.")
            404 -> BackendException(BackendException.Kind.NOT_FOUND, said ?: "Not found on the computer.")
            in 400..499 -> BackendException(BackendException.Kind.REJECTED, said ?: "The computer refused the request ($code).")
            else -> BackendException(BackendException.Kind.SERVER, said ?: "The computer had a problem ($code). Try again.")
        }
    }

    private fun offline(e: IOException) = BackendException(BackendException.Kind.OFFLINE, "The computer cannot be reached. Check that the Room Scan server is running and on the same Wi-Fi.", e)
}
