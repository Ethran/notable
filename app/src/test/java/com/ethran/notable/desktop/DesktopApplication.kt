package com.ethran.notable.desktop

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.res.Resources
import android.util.DisplayMetrics
import com.android.layoutlib.bridge.android.BridgeContentResolver
import com.ethran.notable.io.ThumbnailQueue
import com.ethran.notable.io.ThumbnailQueueEntryPoint
import dagger.hilt.internal.GeneratedComponent
import io.mockk.every
import io.mockk.mockk
import java.io.File

/** The app's context without an app: a cache folder, files by their path, and text that only names its id. */
internal class DesktopApplication : Application(), GeneratedComponent, ThumbnailQueueEntryPoint {
    private val cache = File(Desktop.temp, "cache").apply { mkdirs() }
    private val resolver by lazy { BridgeContentResolver(this) }
    private val previews = mockk<ThumbnailQueue>(relaxed = true)
    private val texts = mockk<Resources> {
        every { getText(any()) } answers { "text ${firstArg<Int>()}" }
        every { getString(any()) } answers { "text ${firstArg<Int>()}" }
        every { getString(any(), *anyVararg()) } answers { "text ${firstArg<Int>()}" }
        every { displayMetrics } returns DisplayMetrics().apply { setToDefaults() }
    }

    override fun thumbnailQueue() = previews
    override fun getApplicationContext(): Context = this
    override fun getCacheDir() = cache
    override fun getPackageName() = "com.ethran.notable"
    override fun getOpPackageName() = packageName
    override fun getAttributionTag(): String? = null
    override fun getApplicationInfo() = ApplicationInfo().apply { targetSdkVersion = 36 }
    override fun getContentResolver() = resolver
    override fun getResources() = texts
}
