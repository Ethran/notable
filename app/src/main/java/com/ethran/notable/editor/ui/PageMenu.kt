package com.ethran.notable.editor.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupProperties
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.ethran.notable.R
import com.ethran.notable.ui.components.ScaledPopup
import com.ethran.notable.ui.noRippleClickable
import com.ethran.notable.ui.viewmodels.PageMenuViewModel

/** The menu of the page [pageId] in a row of pages. It closes once something is chosen. */
@Composable
fun PageMenu(
    pageId: String,
    onClose: () -> Unit,
    viewModel: PageMenuViewModel = hiltViewModel(),
) {
    ScaledPopup(
        alignment = Alignment.TopStart,
        onDismissRequest = onClose,
        properties = PopupProperties(focusable = true)
    ) {
        Column(
            Modifier
                .border(1.dp, Color.Black, RectangleShape)
                .background(Color.White)
                .width(IntrinsicSize.Max)
        ) {
            PageMenuItem("Duplicate") {
                viewModel.duplicate(pageId)
                onClose()
            }
            PageMenuItem(stringResource(R.string.copy_link)) {
                viewModel.copyLink(pageId)
                onClose()
            }
            PageMenuItem("Delete") {
                viewModel.delete(pageId)
                onClose()
            }
        }
    }
}

@Composable
private fun PageMenuItem(text: String, onClick: () -> Unit) {
    Box(
        Modifier
            .padding(10.dp)
            .noRippleClickable(onClick = onClick)
    ) {
        Text(text)
    }
}
