package com.ethran.notable.testing

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import com.ethran.notable.data.db.AppDatabase
import com.ethran.notable.desktop.Sqlite

/** In place of the one in `androidTest` in `desktopTest`, as that opens Android's SQLite. */
object TestDatabaseFactory {
    fun createInMemory(context: Context): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .openHelperFactory { Sqlite(it) }
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .allowMainThreadQueries()
            .build()
}
