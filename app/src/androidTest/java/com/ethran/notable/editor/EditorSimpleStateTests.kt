package com.ethran.notable.editor

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.db.AppDatabase
import com.ethran.notable.editor.state.Mode
import com.ethran.notable.testing.TestDatabaseFactory
import com.ethran.notable.testing.createEditorViewModelForTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EditorSimpleStateTests {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = TestDatabaseFactory.createInMemory(ApplicationProvider.getApplicationContext())
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun modeChange_updatesToolbarState() {
        val viewModel = createEditorViewModelForTest(ApplicationProvider.getApplicationContext(), db)

        viewModel.onToolbarAction(ToolbarAction.ChangeMode(Mode.Erase))
        assertEquals(Mode.Erase, viewModel.toolbarState.value.mode)
    }
}
