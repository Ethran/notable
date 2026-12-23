package com.ethran.notable.ui.viewmodels

import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TextFieldDraftTest {
    @Test
    fun passwordEditsAndDeletionAreVisibleBeforeRecomposition() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val state = SyncSettingsUiState(isPasswordSaved = true)
            state.passwordDraft.setTextAndPlaceCursorAtEnd("draft")
            val visible = state.copy(passwordVisible = true)
            assertEquals("draft", visible.newPassword)
            assertTrue(visible.credentialsDirty)

            visible.passwordDraft.clearText()
            assertNull(visible.newPassword)
            assertFalse(visible.credentialsDirty)
        }
    }
}
