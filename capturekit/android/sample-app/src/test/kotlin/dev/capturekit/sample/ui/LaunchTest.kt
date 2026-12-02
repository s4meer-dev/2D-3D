package dev.capturekit.sample.ui

import android.Manifest
import android.os.Looper
import dev.capturekit.sample.CaptureActivity
import dev.capturekit.sample.MainActivity
import java.time.Duration
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The activities really start, pause, resume and close (AR, camera and the model are absent on the JVM: they must fail softly). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xxhdpi", application = android.app.Application::class)
class LaunchTest {
    @Before fun grant() { shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.CAMERA) }

    private fun pump() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(800))

    @Test fun captureScreenLivesThroughItsLifecycle() {
        val c = Robolectric.buildActivity(CaptureActivity::class.java).setup()
        pump()
        assertFalse(c.get().isFinishing)
        c.pause().stop().restart().start().resume()
        pump()
        c.pause().stop().destroy()
    }

    @Test fun mainScreenLivesThroughItsLifecycle() {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        pump()
        assertFalse(c.get().isFinishing)
        c.pause().stop().restart().start().resume()
        pump()
        c.pause().stop().destroy()
    }
}
