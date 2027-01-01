package com.ethran.notable.editor.state

import com.ethran.notable.data.PageContent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * What was copied last, or null if nothing has been copied since the app started. Its place is counted from the
 * corner of the view it was copied in, so that a paste lands at the same place on the screen.
 */
object ClipboardStore {
    private val _content = MutableStateFlow<PageContent?>(null)
    val content: StateFlow<PageContent?> = _content.asStateFlow()

    fun set(content: PageContent) {
        _content.value = content
    }

    fun get(): PageContent? = _content.value
}
