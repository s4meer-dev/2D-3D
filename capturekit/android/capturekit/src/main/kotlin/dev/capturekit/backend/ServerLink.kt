package dev.capturekit.backend

import android.content.Context
import android.os.Build
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import org.json.JSONObject

/** The paired computer: its name, where it was last reached and the token it gave this phone. */
data class PairedServer(val id: String, val name: String, val url: String, val token: String)

/** A computer that answered on the network or over the cable. */
data class FoundServer(val name: String, val url: String, val usb: Boolean)

/**
 * The one paired computer (app-private preferences; the app has no backup). The phone reaches it over Wi-Fi or, with the
 * cable plugged in, through `adb reverse` at [USB_URL]; [route] picks whichever answers.
 */
object ServerLink {
    const val HTTP_PORT = 8787
    const val DISCOVERY_PORT = 8788
    const val USB_URL = "http://127.0.0.1:$HTTP_PORT"
    private const val PREFS = "ck_server"
    private val QUESTION = "ROOMSCAN?1".toByteArray()

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun paired(ctx: Context): PairedServer? {
        val p = prefs(ctx)
        val url = p.getString("url", null) ?: return null
        val token = p.getString("token", null) ?: return null
        return PairedServer(p.getString("id", null) ?: return null, p.getString("name", null) ?: "Computer", url, token)
    }

    fun save(ctx: Context, s: PairedServer) { prefs(ctx).edit().putString("id", s.id).putString("name", s.name).putString("url", s.url).putString("token", s.token).commit() }
    fun forget(ctx: Context) { prefs(ctx).edit().clear().commit() }

    @Volatile private var lastSearchMs = 0L
    private const val SEARCH_EVERY_MS = 15_000L

    /**
     * A client for the paired computer on whichever route answers now, or null (not paired / not reachable). Blocking.
     * Tries the last address and the USB cable; when neither answers, looks for the same computer (by its id) on the
     * network at most every [SEARCH_EVERY_MS] and remembers its new address (routers hand out new ones).
     */
    fun route(ctx: Context): BackendClient? {
        val s = paired(ctx) ?: return null
        for (url in listOf(s.url, USB_URL).distinct()) {
            val h = BackendClient(url).health() ?: continue
            if (h.id == s.id) return BackendClient(url, s.token)   // never send the token to another computer
        }
        val now = System.currentTimeMillis()
        if (now - lastSearchMs < SEARCH_EVERY_MS) return null
        lastSearchMs = now
        for (f in discover(1_200)) {
            if (f.usb || f.url == s.url) continue
            val h = BackendClient(f.url).health() ?: continue
            if (h.id == s.id) {
                save(ctx, s.copy(url = f.url))
                return BackendClient(f.url, s.token)
            }
        }
        return null
    }

    fun deviceName(): String {
        val m = Build.MANUFACTURER.replaceFirstChar { it.uppercase() }
        return if (Build.MODEL.startsWith(m, true)) Build.MODEL else "$m ${Build.MODEL}"
    }

    /** Pairs with [code] (Wi-Fi) and remembers the computer. Throws [BackendException] with a sentence for the user. */
    fun pair(ctx: Context, url: String, code: String): PairedServer {
        val c = BackendClient(url)
        val h = c.health() ?: throw BackendException(BackendException.Kind.OFFLINE, "No Room Scan server answers at that address.")
        return PairedServer(h.id, h.name, c.base, c.pair(code, deviceName())).also { save(ctx, it) }
    }

    /** Pairs over the USB cable: no code needed. */
    fun pairUsb(ctx: Context): PairedServer {
        val c = BackendClient(USB_URL)
        val h = c.health() ?: throw BackendException(BackendException.Kind.OFFLINE, "No computer answers over the cable.")
        return PairedServer(h.id, h.name, USB_URL, c.pairUsb(deviceName())).also { save(ctx, it) }
    }

    /** "192.168.0.5", "pc.local:9000" or a full http URL -> base URL; null when it is not an address. */
    fun normalizeUrl(typed: String): String? {
        val t = typed.trim().removePrefix("http://").trimEnd('/')
        if (t.isEmpty() || t.startsWith("https://")) return null
        val host = t.substringBefore(':')
        val port = t.substringAfter(':', "$HTTP_PORT").toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        if (!Regex("[A-Za-z0-9.-]{1,253}").matches(host) || host.startsWith(".") || host.endsWith("-")) return null
        return "http://$host:$port"
    }

    /** Computers on this network and on the cable. Blocking, about [waitMs]. */
    fun discover(waitMs: Int = 1_800): List<FoundServer> {
        val found = LinkedHashMap<String, FoundServer>()
        BackendClient(USB_URL).health(800)?.let { found["usb"] = FoundServer(it.name, USB_URL, true) }
        try {
            DatagramSocket().use { s ->
                s.broadcast = true
                for (a in broadcastAddresses()) try { s.send(DatagramPacket(QUESTION, QUESTION.size, a, DISCOVERY_PORT)) } catch (_: java.io.IOException) {}
                val end = System.nanoTime() + waitMs * 1_000_000L
                val buf = ByteArray(512)
                while (true) {
                    val left = (end - System.nanoTime()) / 1_000_000L
                    if (left <= 0) break
                    s.soTimeout = left.toInt().coerceAtLeast(1)
                    val p = DatagramPacket(buf, buf.size)
                    try { s.receive(p) } catch (_: SocketTimeoutException) { break }
                    val f = answer(String(p.data, 0, p.length), p.address.hostAddress ?: continue) ?: continue
                    found[f.url] = f
                }
            }
        } catch (_: java.io.IOException) { /* no network: the cable result still counts */ }
        return found.values.toList()
    }

    /** One discovery answer -> server; null for anything else on that port. */
    fun answer(text: String, host: String): FoundServer? = try {
        val o = JSONObject(text)
        val port = o.optInt("port")
        if (o.optString("service") != "roomscan" || port !in 1..65535) null else FoundServer(o.optString("name", "Computer"), "http://$host:$port", false)
    } catch (_: org.json.JSONException) { null }

    private fun broadcastAddresses(): List<InetAddress> {
        val out = LinkedHashSet<InetAddress>()
        try {
            for (n in NetworkInterface.getNetworkInterfaces()) if (n.isUp && !n.isLoopback)
                for (a in n.interfaceAddresses) if (a.address is Inet4Address) a.broadcast?.let { out.add(it) }
        } catch (_: java.net.SocketException) {}
        out.add(InetAddress.getByName("255.255.255.255"))
        return out.toList()
    }
}
