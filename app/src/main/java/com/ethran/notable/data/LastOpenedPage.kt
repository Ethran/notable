package com.ethran.notable.data

import com.ethran.notable.data.datastore.AppSettings

/** Records [pageId] only while reopening is on. */
fun AppSettings.withLastOpenedPage(pageId: String) =
    if (reopenLastNoteOnLaunch) copy(lastOpenedPageId = pageId) else this

/** Turning the option off also forgets the saved page. */
fun AppSettings.withReopenLastNote(enabled: Boolean) =
    copy(reopenLastNoteOnLaunch = enabled, lastOpenedPageId = lastOpenedPageId.takeIf { enabled })
