package com.ethran.notable.editor.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ethran.notable.R
import com.ethran.notable.editor.PageView

private val WIDTH = 160.dp
private val HEIGHT = 48.dp
private val GAP = 24.dp
private val SHAPE = RoundedCornerShape(50)

/** Adds a page to a notebook shown as one strip. It is under the last page, and moves with it. */
@Composable
fun AddPageButton(page: PageView, onClick: () -> Unit) {
    val at by page.stripEnd.collectAsStateWithLifecycle(initialValue = null)
    val end = at ?: return
    if (end.y > page.viewHeight) return
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .offset { IntOffset(end.x - WIDTH.roundToPx() / 2, end.y + GAP.roundToPx()) }
            .size(WIDTH, HEIGHT)
            .background(Color.White, SHAPE)
            .border(1.dp, Color.Black, SHAPE)
            .clickable(onClick = onClick),
    ) {
        Text(stringResource(R.string.add_page), color = Color.Black)
    }
}
