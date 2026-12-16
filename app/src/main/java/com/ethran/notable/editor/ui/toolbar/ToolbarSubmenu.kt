package com.ethran.notable.editor.ui.toolbar

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupProperties
import com.ethran.notable.data.datastore.BUTTON_SIZE
import com.ethran.notable.ui.components.ScaledPopup

/**
 * A toolbar submenu's row of icon buttons, one per option, with [selected] highlighted.
 *
 * @param selected the option to highlight, or null to highlight none.
 * @param icon drawable resource for each option.
 * @param label string resource naming each option, read out by accessibility services.
 */
@Composable
internal fun <T : Any> SubmenuIconRow(
    options: List<T>,
    selected: T?,
    icon: (T) -> Int,
    label: (T) -> Int,
    onSelect: (T) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Max)
            .border(1.dp, Color.Black),
        horizontalArrangement = Arrangement.SpaceEvenly
    ) {
        options.forEach { option ->
            ToolbarButton(
                iconId = icon(option),
                isSelected = option == selected,
                onSelect = { onSelect(option) },
                contentDescription = stringResource(label(option)),
                modifier = Modifier.height(BUTTON_SIZE.dp)
            )
        }
    }
}

/** A toolbar button's popup: below the button, boxed, with [title] above its [content]. */
@Composable
internal fun ToolbarSubmenuPopup(
    title: String,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val density = LocalDensity.current
    ScaledPopup(
        offset = with(density) { IntOffset(0, 43.dp.roundToPx()) },
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true),
        alignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .width(IntrinsicSize.Max)
                .padding(bottom = (BUTTON_SIZE + 5).dp)
                .background(Color.White)
                .border(1.dp, Color.Black)
                .height(IntrinsicSize.Max)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                Text(text = title, color = Color.Black, fontWeight = FontWeight.Bold)
            }
            content()
        }
    }
}
