package androidx.test.core.app

import android.content.Context
import com.ethran.notable.desktop.DesktopApplication

/** In place of Android's own in `desktopTest`. */
object ApplicationProvider {
    private val app by lazy { DesktopApplication() }

    @JvmStatic
    @Suppress("UNCHECKED_CAST")
    fun <T : Context> getApplicationContext(): T = app as T
}
