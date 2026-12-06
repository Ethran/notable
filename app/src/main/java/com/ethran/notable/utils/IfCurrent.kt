package com.ethran.notable.utils

/**
 * Runs the block it is given only if what the block publishes is still current, under its owner's
 * lock, so that nothing can make it stale meanwhile; says whether it ran. The PDF receiver gives
 * one that holds off a later push's rename of the file.
 */
typealias IfCurrent = (block: () -> Unit) -> Boolean
