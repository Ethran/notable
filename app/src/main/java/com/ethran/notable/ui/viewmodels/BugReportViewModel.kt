package com.ethran.notable.ui.viewmodels

import android.app.Application
import androidx.compose.foundation.text.input.TextFieldState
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
    val formattedLogs: String = "Loading logs..."
)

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

    private var generator: BugReportGenerator? = null
    private var generationJob: Job? = null

    init {
        collectLogs()
    }

    fun onIncludeLogsToggle(include: Boolean) {
        _uiState.update { it.copy(includeLogs = include) }
    }

    fun onIncludeLibrariesToggle(include: Boolean) {
        _uiState.update { it.copy(includeLibrariesLogs = include) }
        collectLogs()
    }

    fun onTagToggle(tag: String, isChecked: Boolean) {
        _uiState.update { state ->
            val newTags = state.selectedTags.toMutableMap().apply { put(tag, isChecked) }
            state.copy(selectedTags = newTags)
        }
        collectLogs()
    }

    /** Reads the device info and the logs of the chosen tags. */
    private fun collectLogs() {
        generationJob?.cancel() // Cancel previous job if user is toggling fast

        _uiState.update { it.copy(isGenerating = true) }

        val state = _uiState.value
        generationJob = viewModelScope.launch {
            val collected = withContext(Dispatchers.IO) {
                BugReportGenerator(
                    getApplication<Application>(), state.selectedTags, state.includeLibrariesLogs, pageDataManager
                )
            }
            // Not reached once cancelled, so older logs never replace newer ones.
            generator = collected
            _uiState.update {
                it.copy(
                    isGenerating = false,
                    deviceInfo = collected.deviceInfo,
                    formattedLogs = collected.formattedLogs
                )
            }
        }
    }

    /** The report to copy or submit, with the description as it is now. */
    fun reportMarkdown(): String {
        val state = _uiState.value
        val description = state.description.text.toString().ifBlank { "_No description provided_" }
        return generator?.rapportMarkdown(state.includeLogs, description).orEmpty()
    }

    // Helper for generating the GitHub issue title
    fun getIssueTitle(): String {
        val desc = _uiState.value.description.text.toString()
        return "Bug: " + (if (desc.length > 40) desc.take(40) + "..." else desc.ifBlank { "Unknown issue" })
    }
}