package com.ethran.notable.io

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.core.graphics.createBitmap
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.testing.ScreenSizeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SaveImageTest {
    @get:Rule
    val screen = ScreenSizeRule(1200, 1600)

    @get:Rule
    val folder = TemporaryFolder()

    /** A large image is scaled down to twice the screen. What can't be decoded is copied as it is. */
    @Test
    fun aLargeImage_isScaledDown_andAnUnreadableOneCopied() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val images = folder.newFolder("images")
        val large = folder.newFile("large.png")
        large.outputStream().use { createBitmap(4800, 100).compress(Bitmap.CompressFormat.PNG, 100, it) }
        val unreadable = folder.newFile("unreadable.png").apply { writeText("not an image") }

        val copy = BitmapFactory.decodeFile(saveImageFromContentUri(context, large.toUri(), images).path)

        assertEquals(2400 to 50, copy.width to copy.height)
        assertEquals("A PNG stays one, so it can be transparent", Color.TRANSPARENT, copy.getPixel(0, 0))
        assertEquals("not an image", saveImageFromContentUri(context, unreadable.toUri(), images).readText())
    }
}
