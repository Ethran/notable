package com.ethran.notable.editor.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.Icon
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ethran.notable.ui.components.ScaledPopup
import com.ethran.notable.ui.noRippleClickable

/**
 * A composable function that creates a dropdown-style select menu.
 *
 * It displays the currently selected value and, when clicked, opens a popup
 * with a list of all available options. Selecting an option from the list
 * updates the state and closes the popup.
 *
 * @param T The type of the value for each option.
 * @param options A list of pairs, where each pair contains a value of type [T] and its corresponding display string.
 * @param value The currently selected value of type [T].
 * @param onChange A callback function that is invoked with the new value of type [T] when an option is selected.
 */
@Composable
fun <T> SelectMenu(
    options: List<Pair<T, String>>,
    value: T,
    onChange: (T) -> Unit,
    enabled: Boolean = true,
) {
    var isExpanded by remember { mutableStateOf(false) }

    Box {
        Row(
            modifier = Modifier
                .then(
                    if (enabled) {
                        Modifier.noRippleClickable { isExpanded = true }
                    } else {
                        Modifier
                    }
                )
        ) {
            Text(
                text = options.find { it.first == value }?.second ?: "Undefined",
                fontWeight = FontWeight.Light,
                color = if (enabled) {
                    Color.Black
                } else {
                    Color.Gray
                },
            )

            Icon(
                Icons.Rounded.ArrowDropDown,
                contentDescription = "open select",
                tint = if (enabled) Color.Black else Color.Gray,
                modifier = Modifier.height(20.dp)
            )
        }
        if (isExpanded && enabled) ScaledPopup(onDismissRequest = { isExpanded = false }) {
            Column(
                modifier = Modifier
                    .width(IntrinsicSize.Max)
                    .border(0.5.dp, Color.Black, RectangleShape)
                    .background(Color.White)
            ) {
                options.forEach {
                    Text(
                        text = it.second,
                        fontWeight = FontWeight.Light,
                        color = if (it.first == value) Color.White else Color.Black,
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(if (it.first == value) Color.Black else Color.White)
                            .padding(20.dp, 10.dp)
                            .noRippleClickable {
                                onChange(it.first)
                                isExpanded = false
                            }
                    )
                }
            }
        }
    }
}