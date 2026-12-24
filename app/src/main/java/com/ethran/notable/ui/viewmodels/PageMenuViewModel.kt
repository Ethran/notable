package com.ethran.notable.ui.viewmodels

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ethran.notable.data.AppRepository
import com.ethran.notable.data.PageSaver
import com.ethran.notable.io.copyLink
import com.ethran.notable.io.deleteThumbnails
import com.ethran.notable.io.pageLinkTitle
import com.ethran.notable.navigation.DeepLink
import com.ethran.notable.ui.SnackDispatcher
import com.ethran.notable.utils.onSuccess
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Does what was chosen in a page's menu, also once the menu is closed. */
@HiltViewModel
class PageMenuViewModel @Inject constructor(
    private val appRepository: AppRepository,
    private val pageSaver: PageSaver,
    private val snackDispatcher: SnackDispatcher,
    @param:ApplicationContext private val context: Context,
) : ViewModel() {

    fun duplicate(pageId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            // saveAll reports its own failure; the page is not copied without its edits.
            val _ = pageSaver.saveAll().onSuccess { appRepository.duplicatePage(pageId) }
        }
    }

    fun copyLink(pageId: String) {
        viewModelScope.launch {
            val title = pageLinkTitle(appRepository, pageId)
            copyLink(context, DeepLink.Page(pageId), title, snackDispatcher::showOrUpdateSnack)
        }
    }

    fun delete(pageId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            appRepository.deletePage(pageId)
            deleteThumbnails(context.cacheDir, pageId)
        }
    }
}
