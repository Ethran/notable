package androidx.test.platform.app

import android.app.Instrumentation
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/** In place of Android's own in `desktopTest`: as much of it as the tests use. */
object InstrumentationRegistry {
    @JvmStatic
    fun getInstrumentation(): Instrumentation = DesktopInstrumentation
}

private object DesktopInstrumentation : Instrumentation() {
    override fun getTargetContext(): Context = ApplicationProvider.getApplicationContext()

    override fun runOnMainSync(runner: Runnable) {
        check(Looper.myLooper() != Looper.getMainLooper()) { "called on the main thread" } // as Android's does
        runBlocking(Dispatchers.Main) { runner.run() }
    }
}
