package com.ethran.notable.data.db

import androidx.room.RenameColumn
import androidx.room.migration.AutoMigrationSpec
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

val MIGRATION_16_17 = object : Migration(16, 17) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE Page ADD COLUMN createdAt INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE Page ADD COLUMN updatedAt INTEGER NOT NULL DEFAULT 0")

        db.execSQL("ALTER TABLE Stroke ADD COLUMN createdAt INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE Stroke ADD COLUMN updatedAt INTEGER NOT NULL DEFAULT 0")

        db.execSQL("ALTER TABLE Notebook ADD COLUMN createdAt INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE Notebook ADD COLUMN updatedAt INTEGER NOT NULL DEFAULT 0")
    }
}

val MIGRATION_17_18 = object : Migration(17, 18) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE Page ADD COLUMN nativeTemplate TEXT NOT NULL DEFAULT 'blank'")
    }
}

val MIGRATION_22_23 = object : Migration(22, 23) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "DELETE FROM Page " +
                    "WHERE notebookId IS NOT NULL " +
                    "AND notebookId NOT IN (SELECT id FROM Notebook);"
        )
    }
}

@RenameColumn.Entries(
    RenameColumn(
        tableName = "Page",
        fromColumnName = "nativeTemplate",
        toColumnName = "background"
    )
)
class AutoMigration30to31 : AutoMigrationSpec

@RenameColumn.Entries(
    RenameColumn(
        tableName = "Notebook",
        fromColumnName = "defaultNativeTemplate",
        toColumnName = "defaultBackground"
    )
)
class AutoMigration31to32 : AutoMigrationSpec

// `localUpdatedAtAtSync` read as a typo. Only `notebook_sync_state` is renamed: `page_sync_state` is
// created by this same migration, so it is simply created with the right name. Room recreates the
// table and copies the rows, so the stored anchors survive and no notebook is re-uploaded because
// its anchor went missing.
@RenameColumn.Entries(
    RenameColumn(
        tableName = "notebook_sync_state",
        fromColumnName = "localUpdatedAtAtSync",
        toColumnName = "syncedLocalUpdatedAt"
    )
)
class AutoMigration35to36 : AutoMigrationSpec

// Migration 37 -> 38: `Page.scroll` becomes `positionY`, keeping its value. Room adds the
// `positionX`, sheet and notebook default-sheet columns.
@RenameColumn.Entries(
    RenameColumn(
        tableName = "Page",
        fromColumnName = "scroll",
        toColumnName = "positionY"
    )
)
class AutoMigration37to38 : AutoMigrationSpec

/**
 * Migration 39 -> 38, a downgrade: drops the sheet layout columns, so a build at version 38 opens the
 * database again. Every sheet becomes what version 38 knows, one page per sheet. The Page and
 * Notebook tables are rebuilt as version 38 creates them (SQLite before 3.35 has no DROP COLUMN);
 * strokes and images keep their pages, since the rows keep their ids.
 *
 * A build at version 38 runs it only if it registers it; one that doesn't, refuses a version 39
 * database. [downgradeTo38] runs it from this build, before an older one is installed.
 */
val MIGRATION_39_38 = object : Migration(39, 38) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `Notebook_38` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `openPageId` TEXT, " +
                "`pageIds` TEXT NOT NULL, `parentFolderId` TEXT, `defaultBackground` TEXT NOT NULL DEFAULT 'blank', " +
                "`defaultBackgroundType` TEXT NOT NULL DEFAULT 'native', `linkedExternalUri` TEXT, " +
                "`createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `defaultSheetWidth` INTEGER, " +
                "`defaultSheetHeight` INTEGER, PRIMARY KEY(`id`), FOREIGN KEY(`parentFolderId`) " +
                "REFERENCES `Folder`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )"
        )
        db.execSQL(
            "INSERT INTO `Notebook_38` (id, title, openPageId, pageIds, parentFolderId, defaultBackground, " +
                "defaultBackgroundType, linkedExternalUri, createdAt, updatedAt, defaultSheetWidth, defaultSheetHeight) " +
                "SELECT id, title, openPageId, pageIds, parentFolderId, defaultBackground, defaultBackgroundType, " +
                "linkedExternalUri, createdAt, updatedAt, defaultSheetWidth, defaultSheetHeight FROM `Notebook`"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `Page_38` (`id` TEXT NOT NULL, `positionX` INTEGER NOT NULL DEFAULT 0, " +
                "`positionY` INTEGER NOT NULL DEFAULT 0, `notebookId` TEXT, `background` TEXT NOT NULL DEFAULT 'blank', " +
                "`backgroundType` TEXT NOT NULL DEFAULT 'native', `parentFolderId` TEXT, `createdAt` INTEGER NOT NULL, " +
                "`updatedAt` INTEGER NOT NULL, `sheetWidth` INTEGER, `sheetHeight` INTEGER, PRIMARY KEY(`id`), " +
                "FOREIGN KEY(`parentFolderId`) REFERENCES `Folder`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE , " +
                "FOREIGN KEY(`notebookId`) REFERENCES `Notebook`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )"
        )
        db.execSQL(
            "INSERT INTO `Page_38` (id, positionX, positionY, notebookId, background, backgroundType, " +
                "parentFolderId, createdAt, updatedAt, sheetWidth, sheetHeight) " +
                "SELECT id, positionX, positionY, notebookId, background, backgroundType, parentFolderId, " +
                "createdAt, updatedAt, sheetWidth, sheetHeight FROM `Page`"
        )
        // Page first: it refers to Notebook. Their indexes go with them and are made again.
        db.execSQL("DROP TABLE `Page`")
        db.execSQL("DROP TABLE `Notebook`")
        db.execSQL("ALTER TABLE `Notebook_38` RENAME TO `Notebook`")
        db.execSQL("ALTER TABLE `Page_38` RENAME TO `Page`")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_Notebook_parentFolderId` ON `Notebook` (`parentFolderId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_Page_notebookId` ON `Page` (`notebookId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_Page_parentFolderId` ON `Page` (`parentFolderId`)")
    }
}

/** The identity hash of the version 38 schema: what a build at version 38 checks on opening. */
private const val VERSION_38_IDENTITY_HASH = "8452b17bfcecc3be342894dc95067f69"

/**
 * Turns the version 39 database [db] into a version 38 one, as a build at version 38 expects to find
 * it: [MIGRATION_39_38], then the version and the identity hash Room checks. All or nothing. The
 * process must end right after: the open Room database still holds the version 39 schema.
 */
fun downgradeTo38(db: SupportSQLiteDatabase) {
    // Off outside the transaction (inside, the pragma does nothing): dropping Page must not take
    // the strokes and images that refer to it.
    db.execSQL("PRAGMA foreign_keys=OFF")
    db.beginTransaction()
    try {
        MIGRATION_39_38.migrate(db)
        db.execSQL(
            "INSERT OR REPLACE INTO room_master_table (id, identity_hash) VALUES(42, '$VERSION_38_IDENTITY_HASH')"
        )
        db.version = 38
        db.setTransactionSuccessful()
    } finally {
        db.endTransaction()
    }
    db.execSQL("PRAGMA foreign_keys=ON")
}

// Migration 32 -> 33:
// 1. Rename original Stroke table to stroke_old
// 2. Drop any carried indexes from old table (index_Stroke_pageId)
// 3. Create new Stroke table (with points as BLOB and color default)
// 4. Recreate required index on the NEW table
val MIGRATION_32_33 = object : Migration(32, 33) {
    override fun migrate(db: SupportSQLiteDatabase) {

        db.execSQL("ALTER TABLE stroke RENAME TO stroke_old")

        // IMPORTANT: drop the old index that now belongs to stroke_old
        // (otherwise we can't recreate it for the new table)
        db.execSQL("DROP INDEX IF EXISTS `index_Stroke_pageId`")

        // Create new table with correct name/case matching the entity @Entity(tableName = "Stroke") (default)
        db.execSQL(
            """
            CREATE TABLE `Stroke` (
                `id` TEXT NOT NULL,
                `size` REAL NOT NULL,
                `pen` TEXT NOT NULL,
                `color` INTEGER NOT NULL DEFAULT 0xFF000000,
                `maxPressure` INTEGER NOT NULL DEFAULT 4096,
                `top` REAL NOT NULL,
                `bottom` REAL NOT NULL,
                `left` REAL NOT NULL,
                `right` REAL NOT NULL,
                `points` BLOB NOT NULL,
                `pageId` TEXT NOT NULL,
                `createdAt` INTEGER NOT NULL,
                `updatedAt` INTEGER NOT NULL,
                PRIMARY KEY(`id`),
                FOREIGN KEY(`pageId`) REFERENCES `Page`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent()
        )

        // Recreate the expected index for the NEW table
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_Stroke_pageId` ON `Stroke` (`pageId`)")
    }
}