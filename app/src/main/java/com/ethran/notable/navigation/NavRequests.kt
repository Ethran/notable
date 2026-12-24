package com.ethran.notable.navigation

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Where to go next: links from intents, the PDF receiver's pages, the page QuickNav was opened on,
 * the last page at launch.
 * Only the latest one waits for the UI.
 */
@Singleton
class NavRequests @Inject constructor() {
    sealed interface Request {
        /** A link to resolve, asking before a PDF is imported. */
        data class Open(val link: DeepLink) : Request

        /** A target already resolved, by the PDF receiver. */
        data class Show(val target: DeepLinkResolver.Target) : Request

        /** The page open when the app was last used, if reopening it is on. */
        data object ReopenLastPage : Request
    }

    private val channel = Channel<Request>(Channel.CONFLATED)

    val requests: Flow<Request> = channel.receiveAsFlow()

    fun open(link: DeepLink) {
        channel.trySend(Request.Open(link))
    }

    fun show(target: DeepLinkResolver.Target) {
        channel.trySend(Request.Show(target))
    }

    /**
     * A fresh start of the activity: the launching [link], or else the last page. It replaces what
     * waited for the activity the user left, and a link opened while starting replaces it.
     */
    fun startFresh(link: DeepLink?) {
        channel.trySend(if (link != null) Request.Open(link) else Request.ReopenLastPage)
    }
}
