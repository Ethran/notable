package com.ethran.notable.ui.viewmodels

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ethran.notable.data.db.Folder
import com.ethran.notable.data.db.FolderRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Makes the changes chosen in a folder's settings dialog, also once the dialog is closed. */
@HiltViewModel
class FolderConfigViewModel @Inject constructor(
    private val folderRepository: FolderRepository,
) : ViewModel() {

    fun setTitle(folder: Folder, title: String) {
        if (title == folder.title) return
        viewModelScope.launch { folderRepository.setTitle(folder.id, title) }
    }

    fun delete(folderId: String) {
        viewModelScope.launch { folderRepository.delete(folderId) }
    }
}
