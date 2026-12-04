package com.ethran.notable.db

import android.content.Context
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ethran.notable.data.db.AppDatabase
import com.ethran.notable.data.db.downgradeTo38
import com.ethran.notable.data.model.SheetLayout
import com.ethran.notable.data.model.SheetSize
import junit.framework.TestCase.assertEquals
import junit.framework.TestCase.assertFalse
import junit.framework.TestCase.assertNull
import junit.framework.TestCase.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException

@RunWith(AndroidJUnit4::class)
class MigrationTest {

    @Test(timeout = 10000)
    fun simpleTest() {
        assertTrue(true)
    }

    private val context: Context = ApplicationProvider.getApplicationContext()

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
        listOf(), // Add AutoMigrationSpecs here if any
        FrameworkSQLiteOpenHelperFactory()
    )

    @Test(timeout = 60000)
    @Throws(IOException::class)
    fun migrate30To31_autoMigration() {
        val dbName = "migration-test"

        // 1. Create DB with version 30 schema
        val db = helper.createDatabase(dbName, 30)

// Insert required parent data first
        db.execSQL(
            """
    INSERT INTO Notebook (
        id,
        title,
        openPageId,
        pageIds,
        parentFolderId,
        defaultNativeTemplate,
        createdAt,
        updatedAt
    ) VALUES (
        'notebook1',
        'Test Notebook',
        NULL,
        '[]',
        NULL,
        'blank',
        1620000000000,
        1620000000000
    )
    """.trimIndent()
        )


        db.execSQL(
            """
    INSERT INTO Folder (id, title, createdAt, updatedAt)
    VALUES ('TEST_FOLDER_ID', 'Test Folder', 1620000000, 1620000000)
    """.trimIndent()
        )

        // Insert with column name from version 30: 'nativeTemplate'
        db.execSQL(
            """
    INSERT INTO Page (
        id,
        notebookId,
        nativeTemplate,
        parentFolderId,
        scroll,
        createdAt,
        updatedAt
    ) VALUES (
        'page1',
        'notebook1',
        'grid',
        'TEST_FOLDER_ID',
        0.0,
        1620000000,
        1620000000
    )
    """.trimIndent()
        )


        db.close()

        // 2. Reopen DB with version 31 (latest AppDatabase version) to trigger migration
        val roomDb = Room.databaseBuilder(context, AppDatabase::class.java, dbName).build()
        val migratedDb = roomDb.openHelper.writableDatabase

        // 3. Verify renamed column exists with expected data
        val cursor = migratedDb.query("SELECT background FROM Page WHERE id = 'page1'")
        cursor.use {
            assertTrue(it.moveToFirst())
            val background = it.getString(it.getColumnIndexOrThrow("background"))
            assertEquals("grid", background)
        }

        roomDb.close()
    }

    /**
     * 35 -> 36 does two things: adds the `page_sync_state` table, and renames
     * `notebook_sync_state.localUpdatedAtAtSync` to `syncedLocalUpdatedAt`.
     *
     * The rename must **carry the value over** — Room recreates the table and copies rows, and a
     * silently dropped anchor would reset every notebook to "dirty" and re-upload the whole library
     * on the next sync. So this asserts the stored anchor, not just the column name.
     */
    @Test(timeout = 60000)
    @Throws(IOException::class)
    fun migrate35To36_addsPageSyncStateAndRenamesSyncAnchor() {
        val dbName = "migration-test-36"

        // 1. Create the v35 schema (page_sync_state does not exist yet) and seed a sync-state row
        //    using the pre-rename column name.
        val oldDb = helper.createDatabase(dbName, 35)
        oldDb.execSQL(
            """
            INSERT INTO notebook_sync_state
                (notebookId, state, lastSyncedAt, localUpdatedAtAtSync, remoteEtag, remoteUpdatedAt, lastError)
            VALUES ('notebook1', 'SYNCED', 1620000000001, 1620000000000, '"nb-etag"', 1620000000002, NULL)
            """.trimIndent()
        )
        oldDb.close()

        // 2. Reopen at the latest version to trigger the 35 -> 36 auto-migration.
        val roomDb = Room.databaseBuilder(context, AppDatabase::class.java, dbName).build()
        val migratedDb = roomDb.openHelper.writableDatabase

        // 3. The renamed anchor is readable under the new name, with its original value.
        migratedDb.query(
            "SELECT syncedLocalUpdatedAt, lastSyncedAt, remoteEtag FROM notebook_sync_state WHERE notebookId = 'notebook1'"
        ).use {
            assertTrue(it.moveToFirst())
            assertEquals(1620000000000L, it.getLong(it.getColumnIndexOrThrow("syncedLocalUpdatedAt")))
            // lastSyncedAt is a separate column and must not be confused with the anchor.
            assertEquals(1620000000001L, it.getLong(it.getColumnIndexOrThrow("lastSyncedAt")))
            assertEquals("\"nb-etag\"", it.getString(it.getColumnIndexOrThrow("remoteEtag")))
        }

        // 4. The new table exists and accepts a row with the expected columns.
        migratedDb.execSQL(
            """
            INSERT INTO page_sync_state (pageId, notebookId, remoteEtag, syncedLocalUpdatedAt, lastSyncedAt)
            VALUES ('page1', 'notebook1', '"etag-1"', 1620000000010, 1620000000011)
            """.trimIndent()
        )
        migratedDb.query(
            "SELECT remoteEtag, syncedLocalUpdatedAt FROM page_sync_state WHERE pageId = 'page1'"
        ).use {
            assertTrue(it.moveToFirst())
            assertEquals("\"etag-1\"", it.getString(it.getColumnIndexOrThrow("remoteEtag")))
            assertEquals(1620000000010L, it.getLong(it.getColumnIndexOrThrow("syncedLocalUpdatedAt")))
        }

        roomDb.close()
    }

    /**
     * 36 -> 37 adds the two nullable bulk-detection baseline columns
     * (`remoteDirEtag`, `remoteDirServerKey`) to `notebook_sync_state`. It is purely additive: existing
     * rows must be preserved untouched and the new columns must initialize to NULL, so a device that
     * upgrades mid-life keeps every notebook's sync anchor and simply has no directory baseline yet.
     */
    @Test(timeout = 60000)
    @Throws(IOException::class)
    fun migrate36To37_addsDirBaselineColumnsAsNull() {
        val dbName = "migration-test-37"

        // 1. Create the v36 schema and seed a synced row (no baseline columns exist yet).
        val oldDb = helper.createDatabase(dbName, 36)
        oldDb.execSQL(
            """
            INSERT INTO notebook_sync_state
                (notebookId, state, lastSyncedAt, syncedLocalUpdatedAt, remoteEtag, remoteUpdatedAt, lastError)
            VALUES ('notebook1', 'SYNCED', 1620000000001, 1620000000000, '"nb-etag"', 1620000000002, NULL)
            """.trimIndent()
        )
        oldDb.close()

        // 2. Reopen at the latest version to trigger the 36 -> 37 auto-migration.
        val roomDb = Room.databaseBuilder(context, AppDatabase::class.java, dbName).build()
        val migratedDb = roomDb.openHelper.writableDatabase

        // 3. The existing row survives and the two new columns are present and NULL.
        migratedDb.query(
            "SELECT remoteEtag, remoteDirEtag, remoteDirServerKey FROM notebook_sync_state WHERE notebookId = 'notebook1'"
        ).use {
            assertTrue(it.moveToFirst())
            assertEquals("\"nb-etag\"", it.getString(it.getColumnIndexOrThrow("remoteEtag")))
            assertTrue(it.isNull(it.getColumnIndexOrThrow("remoteDirEtag")))
            assertTrue(it.isNull(it.getColumnIndexOrThrow("remoteDirServerKey")))
        }

        // 4. The new columns are writable.
        migratedDb.execSQL(
            "UPDATE notebook_sync_state SET remoteDirEtag = '\"dir-etag\"', remoteDirServerKey = 'srv' WHERE notebookId = 'notebook1'"
        )
        migratedDb.query(
            "SELECT remoteDirEtag, remoteDirServerKey FROM notebook_sync_state WHERE notebookId = 'notebook1'"
        ).use {
            assertTrue(it.moveToFirst())
            assertEquals("\"dir-etag\"", it.getString(it.getColumnIndexOrThrow("remoteDirEtag")))
            assertEquals("srv", it.getString(it.getColumnIndexOrThrow("remoteDirServerKey")))
        }

        roomDb.close()
    }

    /**
     * 37 -> 38 renames `Page.scroll` to `positionY` and adds the horizontal position and the sheet
     * size. A page keeps how far down it was scrolled and its strokes and images, starts at x = 0,
     * and every existing page and notebook stays an infinite canvas: no sheet, so the app shows it
     * as before.
     */
    @Test(timeout = 60000)
    @Throws(IOException::class)
    fun migrate37To38_renamesScrollToPositionY_andAddsNoSheets() {
        val dbName = "migration-test-38"

        // 1. Create the v37 schema and seed a notebook and a page scrolled down it.
        val oldDb = helper.createDatabase(dbName, 37)
        oldDb.execSQL(
            """
            INSERT INTO Notebook (id, title, pageIds, defaultBackground, defaultBackgroundType,
                                  createdAt, updatedAt)
            VALUES ('nb1', 'nb', '["page1"]', 'blank', 'native', 1620000000000, 1620000000000)
            """.trimIndent()
        )
        oldDb.execSQL(
            """
            INSERT INTO Page (id, scroll, notebookId, background, backgroundType, createdAt, updatedAt)
            VALUES ('page1', 750, 'nb1', 'blank', 'native', 1620000000000, 1620000000000)
            """.trimIndent()
        )
        // The rename rebuilds the Page table, and strokes and images are deleted with their page
        // (ON DELETE CASCADE). Seed one of each so the test fails if the rebuild ever takes them.
        oldDb.execSQL(
            """
            INSERT INTO Stroke (id, size, pen, top, bottom, `left`, `right`, points, pageId,
                                createdAt, updatedAt)
            VALUES ('stroke1', 3.0, 'BALLPEN', 10.0, 20.0, 10.0, 20.0, x'00', 'page1',
                    1620000000000, 1620000000000)
            """.trimIndent()
        )
        oldDb.execSQL(
            """
            INSERT INTO Image (id, x, y, height, width, uri, pageId, createdAt, updatedAt)
            VALUES ('image1', 50, 60, 200, 300, 'images/a.jpg', 'page1', 1620000000000, 1620000000000)
            """.trimIndent()
        )
        oldDb.close()

        // 2. Reopen at the latest version to trigger the 37 -> 38 auto-migration.
        val roomDb = Room.databaseBuilder(context, AppDatabase::class.java, dbName).build()
        val migratedDb = roomDb.openHelper.writableDatabase

        // 3. The scroll survives under its new name, x is 0, and there is no sheet.
        migratedDb.query(
            "SELECT positionY, positionX, sheetWidth, sheetHeight FROM Page WHERE id = 'page1'"
        ).use {
            assertTrue(it.moveToFirst())
            assertEquals(750, it.getInt(it.getColumnIndexOrThrow("positionY")))
            assertEquals(0, it.getInt(it.getColumnIndexOrThrow("positionX")))
            assertTrue(it.isNull(it.getColumnIndexOrThrow("sheetWidth")))
            assertTrue(it.isNull(it.getColumnIndexOrThrow("sheetHeight")))
        }
        migratedDb.query(
            "SELECT defaultSheetWidth, defaultSheetHeight FROM Notebook WHERE id = 'nb1'"
        ).use {
            assertTrue(it.moveToFirst())
            assertTrue(it.isNull(it.getColumnIndexOrThrow("defaultSheetWidth")))
            assertTrue(it.isNull(it.getColumnIndexOrThrow("defaultSheetHeight")))
        }
        migratedDb.query("SELECT id FROM Stroke WHERE pageId = 'page1'").use {
            assertEquals("the page's stroke survives", 1, it.count)
        }
        migratedDb.query("SELECT id FROM Image WHERE pageId = 'page1'").use {
            assertEquals("the page's image survives", 1, it.count)
        }
        migratedDb.query("PRAGMA foreign_key_check").use {
            assertEquals("no dangling foreign keys", 0, it.count)
        }

        // 4. Room reads the migrated rows as infinite pages, and stores a sheet it is given.
        runBlocking {
            val page = roomDb.pageDao().getById("page1")!!
            assertNull(page.sheet)
            assertNull(roomDb.notebookDao().getById("nb1")!!.defaultSheet)

            roomDb.pageDao().update(page.copy(sheet = SheetSize(1860, 2632)))
            assertEquals(SheetSize(1860, 2632), roomDb.pageDao().getById("page1")!!.sheet)
        }

        roomDb.close()
    }

    /** 38 -> 39 adds the sheet layout: existing sheets are single pages, infinite pages stay so. */
    @Test(timeout = 60000)
    @Throws(IOException::class)
    fun migrate38To39_leavesEverySheetPaged() {
        val dbName = "migration-test-39"

        // 1. v38: a sheet page and an infinite one.
        val oldDb = helper.createDatabase(dbName, 38)
        oldDb.execSQL(
            """
            INSERT INTO Notebook (id, title, pageIds, defaultBackground, defaultBackgroundType,
                                  createdAt, updatedAt, defaultSheetWidth, defaultSheetHeight)
            VALUES ('nb1', 'nb', '["sheet","infinite"]', 'blank', 'native', 1620000000000,
                    1620000000000, 2519, 3564)
            """.trimIndent()
        )
        oldDb.execSQL(
            """
            INSERT INTO Page (id, positionX, positionY, notebookId, background, backgroundType,
                              createdAt, updatedAt, sheetWidth, sheetHeight)
            VALUES ('sheet', 0, 400, 'nb1', 'blank', 'native', 1620000000000, 1620000000000, 2519, 3564),
                   ('infinite', 0, 0, 'nb1', 'blank', 'native', 1620000000000, 1620000000000, NULL, NULL)
            """.trimIndent()
        )
        oldDb.execSQL(
            """
            INSERT INTO Stroke (id, size, pen, top, bottom, `left`, `right`, points, pageId,
                                createdAt, updatedAt)
            VALUES ('stroke1', 3.0, 'BALLPEN', 10.0, 20.0, 10.0, 20.0, x'00', 'sheet',
                    1620000000000, 1620000000000)
            """.trimIndent()
        )
        oldDb.close()

        // 2. Migrate and validate.
        helper.runMigrationsAndValidate(dbName, 39, true).close()

        // 3. Sheets read as single pages; an endless one is stored.
        val roomDb = Room.databaseBuilder(context, AppDatabase::class.java, dbName).build()
        runBlocking {
            val sheetPage = roomDb.pageDao().getById("sheet")!!
            assertEquals(SheetSize(2519, 3564), sheetPage.sheet)
            assertFalse(sheetPage.sheet!!.isEndless)
            assertNull(roomDb.pageDao().getById("infinite")!!.sheet)
            assertEquals(SheetSize(2519, 3564), roomDb.notebookDao().getById("nb1")!!.defaultSheet)

            val endless = SheetSize(2519, 3564, SheetLayout.ENDLESS)
            roomDb.pageDao().update(sheetPage.copy(sheet = endless))
            assertEquals(endless, roomDb.pageDao().getById("sheet")!!.sheet)
        }
        roomDb.openHelper.writableDatabase.query("SELECT id FROM Stroke WHERE pageId = 'sheet'").use {
            assertEquals("the page's stroke survives", 1, it.count)
        }
        roomDb.close()
    }

    /**
     * 39 -> 38, the downgrade: the database is again the version 38 one, as a build at 38 opens it,
     * with every page, notebook, stroke and foreign key kept; the layouts are gone.
     */
    @Test(timeout = 60000)
    @Throws(IOException::class)
    fun downgrade39To38_isTheVersion38Database_withEveryRowKept() {
        val dbName = "migration-test-39-38"

        // 1. A v39 database: an endless notebook with a sheet page and an infinite one, a stroke.
        val db = helper.createDatabase(dbName, 39)
        db.execSQL(
            """
            INSERT INTO Notebook (id, title, pageIds, defaultBackground, defaultBackgroundType,
                                  createdAt, updatedAt, defaultSheetWidth, defaultSheetHeight,
                                  defaultSheetLayout)
            VALUES ('nb1', 'nb', '["sheet","infinite"]', 'blank', 'native', 1620000000000,
                    1620000000000, 2519, 3564, 'ENDLESS')
            """.trimIndent()
        )
        db.execSQL(
            """
            INSERT INTO Page (id, positionX, positionY, notebookId, background, backgroundType,
                              createdAt, updatedAt, sheetWidth, sheetHeight, sheetLayout)
            VALUES ('sheet', 0, 7000, 'nb1', 'blank', 'native', 1620000000000, 1620000000000, 2519, 3564, 'ENDLESS'),
                   ('infinite', 0, 0, 'nb1', 'blank', 'native', 1620000000000, 1620000000000, NULL, NULL, NULL)
            """.trimIndent()
        )
        db.execSQL(
            """
            INSERT INTO Stroke (id, size, pen, top, bottom, `left`, `right`, points, pageId,
                                createdAt, updatedAt)
            VALUES ('stroke1', 3.0, 'BALLPEN', 9000.0, 9010.0, 10.0, 20.0, x'00', 'sheet',
                    1620000000000, 1620000000000)
            """.trimIndent()
        )

        // 2. Downgrade.
        downgradeTo38(db)

        // 3. Version 38, as a build at 38 checks it: version, identity hash, and the v38 columns.
        assertEquals(38, db.version)
        db.query("SELECT identity_hash FROM room_master_table WHERE id = 42").use {
            assertTrue(it.moveToFirst())
            assertEquals("8452b17bfcecc3be342894dc95067f69", it.getString(0))
        }
        for ((table, gone) in listOf("Page" to "sheetLayout", "Notebook" to "defaultSheetLayout")) {
            db.query("PRAGMA table_info(`$table`)").use {
                val columns = generateSequence { if (it.moveToNext()) it.getString(1) else null }.toList()
                assertFalse("$table has no $gone: $columns", gone in columns)
            }
        }
        db.query("SELECT positionY, sheetWidth, sheetHeight FROM Page WHERE id = 'sheet'").use {
            assertTrue(it.moveToFirst())
            assertEquals(7000, it.getInt(0))
            assertEquals(2519, it.getInt(1))
            assertEquals(3564, it.getInt(2))
        }
        db.query("SELECT id FROM Page").use { assertEquals("both pages kept", 2, it.count) }
        db.query("SELECT defaultSheetWidth FROM Notebook WHERE id = 'nb1'").use {
            assertTrue(it.moveToFirst())
            assertEquals(2519, it.getInt(0))
        }
        db.query("SELECT id FROM Stroke WHERE pageId = 'sheet'").use {
            assertEquals("the page's stroke survives", 1, it.count)
        }
        db.query("PRAGMA foreign_key_check").use {
            assertEquals("no dangling foreign keys", 0, it.count)
        }
        db.query("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name IN ('Page', 'Notebook')").use {
            val indexes = generateSequence { if (it.moveToNext()) it.getString(0) else null }.toSet()
            assertEquals(
                setOf("index_Page_notebookId", "index_Page_parentFolderId", "index_Notebook_parentFolderId"),
                indexes.filterNot { name -> name.startsWith("sqlite_autoindex") }.toSet(),
            )
        }
        db.close()

        // 4. And this version migrates it up again, every sheet paged.
        helper.runMigrationsAndValidate(dbName, 39, true).close()
    }
}
