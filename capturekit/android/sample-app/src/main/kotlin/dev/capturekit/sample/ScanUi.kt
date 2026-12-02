package dev.capturekit.sample

import android.content.Context
import dev.capturekit.verdict.VerdictText

/** The scan check wording (assets/verdict_messages.json), read once. */
object ScanUi {
    @Volatile private var cached: VerdictText? = null

    /** Blocking disk read the first time: call off the main thread. Never throws. */
    fun verdictText(ctx: Context): VerdictText = cached ?: synchronized(this) {
        cached ?: (try { ctx.applicationContext.assets.open("verdict_messages.json").use { VerdictText.parse(it.readBytes().decodeToString()) } }
        catch (t: Throwable) { VerdictText.FALLBACK }).also { cached = it }
    }
}
