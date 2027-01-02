package com.ethran.notable.desktop

import android.content.ContentResolver
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Environment
import android.os.Looper
import androidx.arch.core.executor.ArchTaskExecutor
import androidx.arch.core.executor.TaskExecutor
import com.ethran.notable.data.datastore.AppSettings
import com.ethran.notable.data.datastore.GlobalAppSettings
import io.mockk.every
import io.mockk.mockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.test.setMain
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * What the Android tests need of Android to run on a computer, with the Gradle task `desktopTest`: the real
 * `android.graphics` ([Layoutlib]), a main thread, and the settings of a new install.
 */
internal object Desktop {
    val temp = File(System.getProperty("java.io.tmpdir"))
    private val crashes = ConcurrentLinkedQueue<Throwable>()
    // A failure is kept, as a second start would fail with another one.
    private val started by lazy {
        runCatching {
            Thread.setDefaultUncaughtExceptionHandler { _, crash -> crashes += crash }
            Layoutlib.start()
            val main = MainThread()
            Dispatchers.setMain(main)
            liveDataOn(main)
            readFiles()
            GlobalAppSettings.publishLoaded(AppSettings(version = 1))
        }
    }

    fun start() = started.getOrThrow()

    /** Fails if a thread crashed since the last call: on a tablet, the app would have. */
    fun failOnCrashes() {
        val crash = crashes.poll() ?: return
        crashes.clear()
        throw AssertionError("A thread crashed during the test", crash)
    }

    /** Room's LiveData go to Android's main looper, which nothing runs here. */
    private fun liveDataOn(main: MainCoroutineDispatcher) = ArchTaskExecutor.getInstance().setDelegate(object : TaskExecutor() {
        override fun executeOnDiskIO(runnable: Runnable) = Dispatchers.IO.dispatch(EmptyCoroutineContext, runnable)
        override fun postToMainThread(runnable: Runnable) = main.dispatch(EmptyCoroutineContext, runnable)
        override fun isMainThread() = !main.immediate.isDispatchNeeded(EmptyCoroutineContext)
    })

    /** Layoutlib reads pictures from streams only, and the permission to use files comes from a service of Android's. */
    private fun readFiles() {
        mockkStatic(BitmapFactory::class, ImageDecoder::class, Environment::class)
        every { BitmapFactory.decodeFile(any(), any()) } answers {
            File(firstArg<String>()).takeIf { it.exists() }?.inputStream()?.use { BitmapFactory.decodeStream(it, null, secondArg()) }
        }
        every { ImageDecoder.createSource(any<ContentResolver>(), any<Uri>()) } answers {
            ImageDecoder.createSource(File(secondArg<Uri>().path!!))
        }
        every { Environment.isExternalStorageManager() } returns true
        every { Environment.getExternalStoragePublicDirectory(any()) } returns File(temp, "documents").apply { mkdirs() }
    }
}

/** One thread that is Android's main thread, for `Dispatchers.Main` and its immediate form. */
private class MainThread : MainCoroutineDispatcher() {
    private lateinit var thread: Thread
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "main").apply { isDaemon = true } }

    init {
        executor.submit {
            thread = Thread.currentThread()
            Looper.prepareMainLooper()
        }.get()
    }

    override fun dispatch(context: CoroutineContext, block: Runnable) = executor.execute(block)

    override val immediate: MainCoroutineDispatcher = object : MainCoroutineDispatcher() {
        override fun isDispatchNeeded(context: CoroutineContext) = Thread.currentThread() !== thread
        override fun dispatch(context: CoroutineContext, block: Runnable) = executor.execute(block)
        override val immediate get() = this
    }
}
