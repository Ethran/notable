package com.ethran.notable.testing

/** For tests that use [what] of Android that `desktopTest` has nothing for: they run on a tablet or an emulator only. */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
internal annotation class NeedsAndroid(val what: String)
