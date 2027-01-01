package com.ethran.notable.data

import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.Stroke

/** The strokes and images of a page, or some of them, in the page's coordinates. */
data class PageContent(val strokes: List<Stroke> = emptyList(), val images: List<Image> = emptyList())
