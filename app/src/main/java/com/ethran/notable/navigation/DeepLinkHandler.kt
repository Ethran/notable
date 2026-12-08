package com.ethran.notable.navigation

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ethran.notable.R
import com.ethran.notable.navigation.DeepLinkResolver.PdfPreview
import com.ethran.notable.navigation.DeepLinkResolver.Target
import com.ethran.notable.ui.SnackConf
import com.ethran.notable.ui.SnackDispatcher
import com.ethran.notable.ui.dialogs.ObservingDeprecatedNotice
import com.ethran.notable.ui.dialogs.ShowConfirmationDialog
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import java.io.File

private val log = ShipBook.getLogger("DeepLinkHandler")

/** Opens each of [requests], asking before a linked PDF is imported. */
@Composable
fun DeepLinkHandler(
    requests: Flow<NavRequests.Request>,
    resolver: DeepLinkResolver,
    navigator: NotableNavigator,
    snackDispatcher: SnackDispatcher,
) {
    val scope = rememberCoroutineScope()
    var askToImport by remember { mutableStateOf<Target.AskToImport?>(null) }

    fun snack(text: String) = snackDispatcher.showOrUpdateSnack(SnackConf(text = text, duration = 3000))

    fun go(target: Target) {
        log.d("Opening $target")
        when (target) {
            is Target.Editor -> {
                navigator.showPage(target.pageId, target.bookId)
                target.note?.let(::snack)
            }

            is Target.Pages -> navigator.goToPages(target.bookId)
            is Target.AskToImport -> askToImport = target
            is Target.Failed -> snack(target.message)
        }
    }

    LaunchedEffect(requests) {
        requests.collect { request ->
            // A new link replaces a question about an earlier one.
            askToImport = null
            if (navigator.isOnWelcome) {
                log.i("Ignoring $request until setup is finished")
                // Reopening the last page wasn't asked for now: no reason to tell.
                if (request != NavRequests.Request.ReopenLastPage) snack("Finish setting up Notable first")
            } else when (request) {
                is NavRequests.Request.Open -> go(resolver.resolve(request.link))
                is NavRequests.Request.Show -> go(request.target)
                NavRequests.Request.ReopenLastPage -> resolver.lastOpenedPage()?.let(::go)
            }
        }
    }

    askToImport?.let { (link, isReceived) ->
        val preview by produceState<PdfPreview?>(null, link) { value = resolver.preview(link) }
        ShowConfirmationDialog(
            title = stringResource(R.string.pdf_link_import_title),
            content = {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        modifier = Modifier.size(200.dp, 250.dp).background(Color.Gray),
                        contentAlignment = Alignment.Center,
                    ) {
                        preview?.firstPage?.let {
                            Image(
                                bitmap = it.asImageBitmap(),
                                contentDescription = stringResource(R.string.pdf_link_first_page),
                                // The page's own proportions, as large as the box allows. The
                                // rendered page is transparent where nothing is drawn.
                                modifier = Modifier
                                    .aspectRatio(it.width.toFloat() / it.height)
                                    .background(Color.White)
                                    .border(1.dp, Color.Black),
                            )
                        }
                    }
                    Column(
                        modifier = Modifier.width(320.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(File(link.path).name, fontWeight = FontWeight.Bold, fontSize = 20.sp)
                        Text(link.path, fontSize = 14.sp)
                        preview?.let {
                            Text(pluralStringResource(R.plurals.pdf_has_pages, it.pageCount, it.pageCount), fontSize = 16.sp)
                        }
                        Text(
                            stringResource(
                                if (isReceived) R.string.pdf_link_received_how else R.string.pdf_import_observe_how
                            ),
                            fontSize = 16.sp,
                        )
                        if (!isReceived) ObservingDeprecatedNotice()
                    }
                }
            },
            onConfirm = {
                askToImport = null
                scope.launch {
                    snack("Importing ${File(link.path).name}…")
                    go(resolver.import(link))
                }
            },
            onCancel = { askToImport = null },
            confirmButtonText = stringResource(R.string.pdf_link_import_button),
            cancelButtonText = stringResource(android.R.string.cancel),
        )
    }
}
