package com.ethran.notable.ui.views

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.ButtonDefaults
import androidx.compose.material.Checkbox
import androidx.compose.material.CheckboxDefaults
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Surface
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ethran.notable.R
import com.ethran.notable.editor.utils.autoEInkAnimationOnScroll
import com.ethran.notable.io.ExportFormat
import com.ethran.notable.ui.components.EInkButton
import com.ethran.notable.ui.components.PageThumbnail
import com.ethran.notable.ui.components.ScaledDialog
import com.ethran.notable.ui.components.ScreenHeader
import com.ethran.notable.ui.noRippleClickable
import com.ethran.notable.ui.theme.InkaTheme
import com.ethran.notable.ui.viewmodels.ExportKind
import com.ethran.notable.ui.viewmodels.ExportState
import com.ethran.notable.ui.viewmodels.ExportViewModel
import compose.icons.FeatherIcons
import compose.icons.feathericons.AlertTriangle

/**
 * The full-screen export of the notebook [bookId] or the page [pageId]. From the editor both are
 * given and the current page starts selected; from the notebook's details only [bookId], and all
 * pages start selected. [onExported] runs once the export has started, [onClose] when the user
 * goes back.
 */
@Composable
fun ExportView(
    bookId: String?,
    pageId: String?,
    onClose: () -> Unit,
    onExported: () -> Unit = onClose,
    viewModel: ExportViewModel = hiltViewModel(key = "Export"),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    DisposableEffect(viewModel, bookId, pageId) {
        viewModel.open(bookId, pageId)
        onDispose { viewModel.close() }
    }

    ScaledDialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        HideSystemBars()
        InkaTheme(darkTheme = false) {
            if (state.bookId != bookId || state.pageId != pageId) {
                Surface(modifier = Modifier.fillMaxSize(), color = Color.White) {}
                return@InkaTheme
            }
            ExportContent(
                state = state,
                onBack = onClose,
                onExport = {
                    viewModel.export()
                    onExported()
                },
                onKindChange = viewModel::setKind,
                onImageFormatChange = viewModel::setImageFormat,
                onIncludeBackgroundChange = viewModel::setIncludeBackground,
                onTogglePage = viewModel::togglePage,
                onSelectAll = viewModel::selectAll,
                onSelectNone = viewModel::selectNone,
                onRangeTextChange = viewModel::setRangeText,
                onFolderChosen = viewModel::setFolder,
                onDefaultFolder = viewModel::useDefaultFolder,
            )
        }
    }
}

/** Hides the system bars over this dialog's window, as the activity does over its own. */
@Composable
private fun HideSystemBars() {
    val view = LocalView.current
    LaunchedEffect(view) {
        val window = (view.parent as? DialogWindowProvider)?.window ?: return@LaunchedEffect
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }
}

@Composable
private fun ExportContent(
    state: ExportState,
    onBack: () -> Unit,
    onExport: () -> Unit,
    onKindChange: (ExportKind) -> Unit,
    onImageFormatChange: (ExportFormat) -> Unit,
    onIncludeBackgroundChange: (Boolean) -> Unit,
    onTogglePage: (Int) -> Unit,
    onSelectAll: () -> Unit,
    onSelectNone: () -> Unit,
    onRangeTextChange: (String) -> Unit,
    onFolderChosen: (Uri) -> Unit,
    onDefaultFolder: () -> Unit,
) {
    val inNotebook = state.bookId != null
    Surface(modifier = Modifier.fillMaxSize(), color = Color.White) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp)
        ) {
            ScreenHeader(
                title = stringResource(R.string.export_title),
                actionLabel = if (inNotebook && state.selected.isNotEmpty()) {
                    pluralStringResource(R.plurals.export_action_pages, state.selected.size, state.selected.size)
                } else stringResource(R.string.export_action),
                onBack = onBack,
                onAction = onExport,
                actionEnabled = state.target != null,
            )

            LazyVerticalGrid(
                columns = GridCells.Adaptive(120.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(bottom = 16.dp),
                modifier = Modifier
                    .weight(1f)
                    .autoEInkAnimationOnScroll(),
            ) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Column {
                        ChoiceRow(
                            label = stringResource(R.string.export_format),
                            options = ExportKind.entries.map { it to stringResource(it.labelId) },
                            value = state.kind,
                            onValueChange = onKindChange,
                        )
                        if (state.kind == ExportKind.IMAGES) {
                            ChoiceRow(
                                label = stringResource(R.string.export_image_type),
                                options = listOf(ExportFormat.PNG to "PNG", ExportFormat.JPEG to "JPEG"),
                                value = state.imageFormat,
                                onValueChange = onImageFormatChange,
                            )
                        }
                        Text(
                            text = stringResource(state.kind.hintId),
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                        BackgroundRow(state, onIncludeBackgroundChange)
                        if (state.kind == ExportKind.XOPP) XoppWarning()
                        SaveToRow(state, onFolderChosen, onDefaultFolder)
                        if (state.waitingForSync) {
                            Text(
                                text = stringResource(R.string.export_waiting_for_sync),
                                modifier = Modifier.padding(vertical = 8.dp),
                            )
                        }
                        if (inNotebook && state.pageIds.isNotEmpty()) {
                            PageSelectionRow(state, onSelectAll, onSelectNone, onRangeTextChange)
                        }
                    }
                }
                if (inNotebook) {
                    itemsIndexed(items = state.pageIds, key = { _, id -> id }) { index, pageId ->
                        val number = index + 1
                        SelectablePage(
                            pageId = pageId,
                            number = number,
                            isSelected = number in state.selected,
                            onClick = { onTogglePage(number) },
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BackgroundRow(state: ExportState, onIncludeBackgroundChange: (Boolean) -> Unit) {
    val enabled = state.canChooseBackground
    val textColor = if (enabled) Color.Black else Color.Gray
    FlowRow(
        modifier = Modifier.padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = stringResource(R.string.export_background),
            fontWeight = FontWeight.Bold,
            modifier = Modifier
                .width(110.dp)
                .align(Alignment.CenterVertically),
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.toggleable(
                value = state.exportsBackground,
                enabled = enabled,
                role = Role.Checkbox,
                onValueChange = onIncludeBackgroundChange,
            ),
        ) {
            Checkbox(
                checked = state.exportsBackground,
                onCheckedChange = null,
                enabled = enabled,
                colors = CheckboxDefaults.colors(checkedColor = Color.Black, uncheckedColor = Color.Black),
            )
            Text(
                text = stringResource(R.string.export_include_background),
                color = textColor,
                modifier = Modifier.padding(start = 8.dp, end = 8.dp),
            )
        }
        if (!enabled) {
            Text(
                text = stringResource(R.string.export_background_unavailable_xopp),
                color = textColor,
                modifier = Modifier.align(Alignment.CenterVertically),
            )
        }
    }
}

@Composable
private fun XoppWarning() {
    Row(
        verticalAlignment = Alignment.Top,
        modifier = Modifier
            .padding(bottom = 8.dp)
            .widthIn(max = 600.dp)
            .border(2.dp, Color.Black)
            .padding(12.dp),
    ) {
        Icon(
            imageVector = FeatherIcons.AlertTriangle,
            contentDescription = null,
            modifier = Modifier.size(24.dp),
        )
        Column(modifier = Modifier.padding(start = 12.dp)) {
            Text(stringResource(R.string.export_xopp_warning_title), fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.export_xopp_warning))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> ChoiceRow(
    label: String,
    options: List<Pair<T, String>>,
    value: T,
    onValueChange: (T) -> Unit,
) {
    FlowRow(
        modifier = Modifier.padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = label,
            fontWeight = FontWeight.Bold,
            modifier = Modifier
                .width(110.dp)
                .align(Alignment.CenterVertically),
        )
        options.forEach { (option, text) ->
            EInkButton(onClick = { onValueChange(option) }, inverted = option == value) {
                Text(text)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SaveToRow(state: ExportState, onFolderChosen: (Uri) -> Unit, onDefaultFolder: () -> Unit) {
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let(onFolderChosen)
    }
    FlowRow(
        modifier = Modifier.padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = stringResource(R.string.export_save_to),
            fontWeight = FontWeight.Bold,
            modifier = Modifier
                .width(110.dp)
                .align(Alignment.CenterVertically),
        )
        Text(
            text = state.folderName ?: stringResource(R.string.export_save_to_default),
            modifier = Modifier
                .padding(end = 8.dp)
                .align(Alignment.CenterVertically),
        )
        EInkButton(onClick = { pickFolder.launch(state.folderUri?.toUri()) }) {
            Text(stringResource(R.string.export_choose_folder))
        }
        if (state.folderUri != null) {
            EInkButton(onClick = onDefaultFolder) {
                Text(stringResource(R.string.export_default_folder))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PageSelectionRow(
    state: ExportState,
    onSelectAll: () -> Unit,
    onSelectNone: () -> Unit,
    onRangeTextChange: (String) -> Unit,
) {
    val focusManager = LocalFocusManager.current
    val rangeField = rememberTextFieldState(state.rangeText)
    LaunchedEffect(state.rangeText) {
        if (rangeField.text.toString() != state.rangeText) rangeField.setTextAndPlaceCursorAtEnd(state.rangeText)
    }
    LaunchedEffect(rangeField) {
        snapshotFlow { rangeField.text.toString() }.collect(onRangeTextChange)
    }
    FlowRow(
        modifier = Modifier.padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = stringResource(R.string.export_pages),
            fontWeight = FontWeight.Bold,
            modifier = Modifier
                .width(110.dp)
                .align(Alignment.CenterVertically),
        )
        EInkButton(onClick = onSelectAll, modifier = Modifier.align(Alignment.CenterVertically)) {
            Text(stringResource(R.string.export_select_all))
        }
        EInkButton(onClick = onSelectNone, modifier = Modifier.align(Alignment.CenterVertically)) {
            Text(stringResource(R.string.export_select_none))
        }
        Text(
            text = stringResource(R.string.export_range),
            modifier = Modifier
                .padding(start = 8.dp)
                .align(Alignment.CenterVertically),
        )
        Column(modifier = Modifier.align(Alignment.CenterVertically)) {
            BasicTextField(
                state = rangeField,
                lineLimits = TextFieldLineLimits.SingleLine,
                textStyle = MaterialTheme.typography.button.copy(color = Color.Black),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                onKeyboardAction = { focusManager.clearFocus() },
                modifier = Modifier
                    .width(200.dp)
                    .heightIn(min = ButtonDefaults.MinHeight)
                    .border(if (state.isRangeValid) 1.dp else 3.dp, Color.Black, RectangleShape),
                decorator = { field ->
                    Box(
                        modifier = Modifier.padding(ButtonDefaults.ContentPadding),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (rangeField.text.isEmpty()) {
                            Text("1-3, 10", style = MaterialTheme.typography.button, color = Color.Gray)
                        }
                        field()
                    }
                },
            )
            if (!state.isRangeValid) {
                Text(stringResource(R.string.export_range_error, state.pageIds.size))
            }
        }
    }
}

@Composable
private fun SelectablePage(pageId: String, number: Int, isSelected: Boolean, onClick: () -> Unit) {
    Box(modifier = Modifier.noRippleClickable(onClick = onClick)) {
        PageThumbnail(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(3f / 4f)
                .border(if (isSelected) 4.dp else 1.dp, Color.Black, RectangleShape),
            pageId = pageId,
        )
        Text(
            text = if (isSelected) "✓ $number" else "$number",
            color = if (isSelected) Color.White else Color.Black,
            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(6.dp)
                .background(if (isSelected) Color.Black else Color.White)
                .border(1.dp, Color.Black, RectangleShape)
                .padding(horizontal = 6.dp, vertical = 4.dp),
        )
    }
}

private val ExportKind.labelId: Int
    get() = when (this) {
        ExportKind.PDF -> R.string.export_format_pdf
        ExportKind.XOPP -> R.string.export_format_xopp
        ExportKind.IMAGES -> R.string.export_format_images
    }

private val ExportKind.hintId: Int
    get() = when (this) {
        ExportKind.PDF -> R.string.export_format_pdf_hint
        ExportKind.XOPP -> R.string.export_format_xopp_hint
        ExportKind.IMAGES -> R.string.export_format_images_hint
    }

@Preview(name = "Tablet", showBackground = true, widthDp = 800, heightDp = 1000)
@Preview(name = "Phone", showBackground = true, widthDp = 340, heightDp = 700)
@Composable
private fun ExportPreview() {
    ExportContent(
        state = ExportState(
            bookId = "b1",
            pageId = "p4",
            pageIds = List(12) { "p${it + 1}" },
            kind = ExportKind.IMAGES,
        ).withSelection(setOf(1, 2, 3, 10)),
        onBack = {},
        onExport = {},
        onKindChange = {},
        onImageFormatChange = {},
        onIncludeBackgroundChange = {},
        onTogglePage = {},
        onSelectAll = {},
        onSelectNone = {},
        onRangeTextChange = {},
        onFolderChosen = {},
        onDefaultFolder = {},
    )
}
