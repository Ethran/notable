package com.ethran.notable.ui.viewmodels

import android.app.Application
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.ethran.notable.data.PageDataManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

data class BugReportUiState(
    val description: TextFieldState = TextFieldState(),
    val includeLogs: Boolean = true,
    val includeLibrariesLogs: Boolean = false,
    val availableTags: List<String> = listOf("PageDataManager", "PageViewCache", "GestureReceiver"),
    val selectedTags: Map<String, Boolean> = emptyMap(),

    // Generated Data
    val isGenerating: Boolean = true,
    val deviceInfo: String = "Loading device info...",
    val formattedLogs: String = "Loading logs...",
    val finalMarkdown: String = "",
    val generatedDescription: String = ""
) {
    val reportReady: Boolean
        get() = !isGenerating && description.text.toString() == generatedDescription
}

// Using HiltViewModel to inject PageDataManager
@HiltViewModel
class BugReportViewModel @Inject constructor(
    application: Application,
    private val pageDataManager: PageDataManager
) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(
        BugReportUiState(
            selectedTags = listOf("PageDataManager", "PageViewCache", "GestureReceiver").associateWith { true }
        )
    )
    val uiState: StateFlow<BugReportUiState> = _uiState.asStateFlow()

    private var generationJob: Job? = null

    init {
        viewModelScope.launch {
            snapshotFlow { _uiState.value.description.text.toString() }.collect { regenerateReport() }
        }
    }

    fun onIncludeLogsToggle(include: Boolean) {
        _uiState.update { it.copy(includeLogs = include) }
        regenerateReport()
    }

    fun onIncludeLibrariesToggle(include: Boolean) {
        _uiState.update { it.copy(includeLibrariesLogs = include) }
        regenerateReport()
    }

    fun onTagToggle(tag: String, isChecked: Boolean) {
        _uiState.update { state ->
            val newTags = state.selectedTags.toMutableMap().apply { put(tag, isChecked) }
            state.copy(selectedTags = newTags)
        }
        regenerateReport()
    }

    private fun regenerateReport() {
        generationJob?.cancel() // Cancel previous job if user is toggling fast

        _uiState.update { it.copy(isGenerating = true) }

        val state = _uiState.value
        val description = state.description.text.toString()
        generationJob = viewModelScope.launch(Dispatchers.IO) {
            val context = getApplication<Application>()

            // Generate the raw data (Logs, Device Info)
            val generator = BugReportGenerator(context, state.selectedTags, state.includeLibrariesLogs, pageDataManager)

            // Format the final markdown string needed for Clipboard/GitHub
            val markdown = generator.rapportMarkdown(
                includeLogs = state.includeLogs,
                description = description.ifBlank { "_No description provided_" }
            )

            val formattedLogs = generator.formatLogsForDisplay()
            // A cancelled generation must never publish an older report over a newer one.
            withContext(Dispatchers.Main) {
                _uiState.update {
                    it.copy(
                        isGenerating = false,
                        deviceInfo = generator.deviceInfo,
                        formattedLogs = formattedLogs,
                        finalMarkdown = markdown,
                        generatedDescription = description
                    )
                }
            }
        }
    }

    // Helper for generating the GitHub issue title
    fun getIssueTitle(): String {
        val desc = _uiState.value.description.text.toString()
        return "Bug: " + (if (desc.length > 40) desc.take(40) + "..." else desc.ifBlank { "Unknown issue" })
    }
}