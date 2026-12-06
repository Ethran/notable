package com.ethran.notable.ui.dialogs

import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ethran.notable.R
import io.shipbook.shipbooksdk.Log

@Composable
fun PdfImportChoiceDialog(
    uri: Uri,
    onCopy: (Uri) -> Unit,
    onObserve: (Uri) -> Unit,
    onDismiss: () -> Unit
) {
    val pathLength = remember(uri) { uri.path?.length ?: 0 }
    Log.d("PdfImportChoiceDialog", "Path Length: $pathLength")
    val pathTooLong = pathLength > 100

    ShowConfirmationDialog(
        title = stringResource(R.string.pdf_import_title),
        content = {
            Column {
                Text(
                    text = stringResource(R.string.pdf_import_question),
                    fontWeight = FontWeight.Bold,
                    fontSize = 18.sp
                )
                Spacer(modifier = Modifier.height(12.dp))

                // --- Observe Option ---
                Text(
                    text = stringResource(R.string.pdf_import_observe),
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = stringResource(R.string.pdf_import_observe_how),
                    fontSize = 14.sp
                )
                ObservingDeprecatedNotice()
                // Add a warning if the file path is too long
                if (pathTooLong) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.pdf_import_path_too_long, pathLength),
                        color = MaterialTheme.colors.error, // Use theme's error color for emphasis
                        fontWeight = FontWeight.Bold,
                        fontSize = 24.sp
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                // --- Copy Option ---
                Text(
                    text = stringResource(R.string.pdf_import_copy),
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = stringResource(R.string.pdf_import_copy_how),
                    fontSize = 14.sp
                )
            }
        },
        onConfirm = { onCopy(uri) },
        onCancel = { onObserve(uri) },
        onDismiss = { onDismiss() },
        confirmButtonText = stringResource(R.string.pdf_import_copy_button),
        cancelButtonText = stringResource(R.string.pdf_import_observe_button)
    )
}

@Composable
internal fun ObservingDeprecatedNotice() {
    val message = stringResource(
        R.string.observing_deprecated,
        stringResource(R.string.settings_title),
        stringResource(R.string.settings_tab_general_name),
        stringResource(R.string.receive_pdfs),
    )
    val feedback = stringResource(R.string.observing_deprecated_feedback)
    Text(
        text = buildAnnotatedString {
            appendLine(message)
            withLink(
                LinkAnnotation.Url(
                    url = "https://github.com/Ethran/notable/issues/new/choose",
                    styles = TextLinkStyles(style = SpanStyle(textDecoration = TextDecoration.Underline)),
                )
            ) {
                append(feedback)
            }
        },
        fontSize = 14.sp,
    )
}
