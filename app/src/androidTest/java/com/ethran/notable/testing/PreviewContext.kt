package com.ethran.notable.testing

import android.content.Context
import android.content.ContextWrapper
import com.ethran.notable.io.PageContentRenderer
import com.ethran.notable.io.ThumbnailGenerator
import com.ethran.notable.io.ThumbnailQueue
import com.ethran.notable.io.ThumbnailQueueEntryPoint
import dagger.hilt.internal.GeneratedComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.io.File

/**
 * The app's context, but page previews (thumbnails) come from the database of [data] and are kept in a folder of their
 * own, which [close] deletes. Views get the previews by their context, from Hilt.
 */
internal class PreviewContext(app: Context) : ContextWrapper(app), GeneratedComponent, ThumbnailQueueEntryPoint, AutoCloseable {
    private val cache = File.createTempFile("previews", "", app.cacheDir).apply {
        delete()
        mkdirs()
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** To be set before the first preview is asked for. */
    lateinit var data: PageDataTestHarness

    val generator by lazy {
        val repository = data.appRepository
        ThumbnailGenerator(
            this, PageContentRenderer(this, repository.pageRepository, repository), repository.pageRepository,
            repository.bookRepository, data.pageDataManager, Dispatchers.IO,
        )
    }
    private val queue by lazy {
        ThumbnailQueue(this, scope, Dispatchers.IO, generator, data.appEventBus, data.appRepository, data.pageSaver)
    }

    override fun thumbnailQueue(): ThumbnailQueue = queue
    override fun getApplicationContext(): Context = this
    override fun getCacheDir(): File = cache

    override fun close() {
        scope.cancel()
        cache.deleteRecursively()
    }
}
