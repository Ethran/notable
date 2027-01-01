package com.ethran.notable.data

import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.Stroke

/** Strokes and images, in the coordinates of their page. */
data class Ink(val strokes: List<Stroke> = emptyList(), val images: List<Image> = emptyList())
