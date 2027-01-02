package com.ethran.notable.desktop

import android.database.Cursor
import android.database.MatrixCursor
import android.database.sqlite.SQLiteException
import android.os.CancellationSignal
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteQuery
import androidx.sqlite.db.SupportSQLiteStatement
import java.lang.reflect.Proxy
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** A new database in memory for Room, on the SQLite of sqlite-jdbc: as much of Android's side as Room uses. */
internal class Sqlite(private val configuration: SupportSQLiteOpenHelper.Configuration) : SupportSQLiteOpenHelper {
    private val opened = lazy { open() }
    override val databaseName: String? get() = configuration.name
    override val writableDatabase: SupportSQLiteDatabase get() = opened.value
    override val readableDatabase: SupportSQLiteDatabase get() = opened.value
    override fun setWriteAheadLoggingEnabled(enabled: Boolean) = Unit
    override fun close() { if (opened.isInitialized()) opened.value.close() }

    private fun open() = SqliteDatabase().also { db ->
        val callback = configuration.callback
        callback.onConfigure(db)
        db.beginTransaction()
        try {
            callback.onCreate(db)
            db.version = callback.version
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        callback.onOpen(db)
    }
}

private class SqliteDatabase : SupportSQLiteDatabase by missing() {
    private val connection = DriverManager.getConnection("jdbc:sqlite::memory:")
    /** There is one connection, and a transaction keeps other threads out of it, as Android's does. */
    private val lock = ReentrantLock()
    /** For each transaction begun, one in another, whether it was marked successful. */
    private val begun = ArrayDeque<Boolean>()
    private var rollBack = false
    @Volatile private var isClosing = false

    override val isOpen get() = !connection.isClosed
    override val isReadOnly get() = false
    override val isWriteAheadLoggingEnabled get() = false
    override val path: String? get() = null
    override var version: Int
        get() = query("PRAGMA user_version").use { it.moveToFirst(); it.getInt(0) }
        set(value) = execSQL("PRAGMA user_version = $value")
    /** As Android's, it doesn't wait for a transaction of another thread, which closes it at its end: that one may wait for this thread. */
    override fun close() {
        isClosing = true
        if (lock.tryLock()) try { if (begun.isEmpty()) connection.close() } finally { lock.unlock() }
    }

    override fun beginTransaction() {
        lock.lock()
        if (begun.isEmpty()) { rollBack = false; execSQL("BEGIN IMMEDIATE") }
        begun.addLast(false)
    }
    override fun beginTransactionNonExclusive() = beginTransaction()
    override fun beginTransactionReadOnly() = beginTransaction()
    override fun setTransactionSuccessful() { begun[begun.lastIndex] = true }
    override fun endTransaction() {
        // One inside that failed takes those around it along.
        if (!begun.removeLast()) rollBack = true
        try {
            if (begun.isEmpty()) execSQL(if (rollBack) "ROLLBACK" else "COMMIT")
        } finally {
            if (isClosing && begun.isEmpty()) connection.close()
            lock.unlock()
        }
    }
    override fun inTransaction() = lock.isHeldByCurrentThread && begun.isNotEmpty()

    override fun execSQL(sql: String) = compileStatement(sql).use { it.execute() }
    override fun execSQL(sql: String, bindArgs: Array<out Any?>) =
        compileStatement(sql).use { SimpleSQLiteQuery.bind(it, bindArgs); it.execute() }
    override fun query(query: String): Cursor = query(SimpleSQLiteQuery(query))
    override fun query(query: String, bindArgs: Array<out Any?>): Cursor = query(SimpleSQLiteQuery(query, bindArgs))
    override fun query(query: SupportSQLiteQuery, cancellationSignal: CancellationSignal?): Cursor = query(query)
    override fun query(query: SupportSQLiteQuery): Cursor = Statement(query.sql).use { query.bindTo(it); it.rows() }
    override fun compileStatement(sql: String): SupportSQLiteStatement = Statement(sql)

    private inner class Statement(sql: String) : SupportSQLiteStatement {
        private val statement: PreparedStatement = locked { connection.prepareStatement(sql) }

        override fun bindNull(index: Int) = statement.setObject(index, null)
        override fun bindLong(index: Int, value: Long) = statement.setLong(index, value)
        override fun bindDouble(index: Int, value: Double) = statement.setDouble(index, value)
        override fun bindString(index: Int, value: String) = statement.setString(index, value)
        override fun bindBlob(index: Int, value: ByteArray) = statement.setBytes(index, value)
        override fun clearBindings() = statement.clearParameters()
        override fun close() = locked { statement.close() }

        override fun execute() { locked { statement.execute() } }
        override fun executeUpdateDelete(): Int = locked { statement.executeUpdate() }
        override fun executeInsert(): Long = locked { statement.executeUpdate(); simpleLong("SELECT last_insert_rowid()") }
        override fun simpleQueryForLong(): Long = rows().use { it.moveToFirst(); it.getLong(0) }
        override fun simpleQueryForString(): String? = rows().use { it.moveToFirst(); it.getString(0) }

        /** Everything it selects, read at once. Some pragmas give nothing. */
        fun rows(): Cursor = locked {
            if (!statement.execute()) MatrixCursor(emptyArray())
            else statement.resultSet.use { read ->
                val columns = (1..read.metaData.columnCount).toList()
                MatrixCursor(columns.map { read.metaData.getColumnName(it) }.toTypedArray()).also { rows ->
                    while (read.next()) rows.addRow(columns.map { read.getObject(it) })
                }
            }
        }
    }

    private fun simpleLong(sql: String) = Statement(sql).use { it.simpleQueryForLong() }

    /** Room tells a row that is there already by the message of Android's exception. */
    private inline fun <T> locked(act: () -> T): T = lock.withLock {
        try { act() } catch (e: java.sql.SQLException) { throw SQLiteException(e.message, e) }
    }
}

/** A [T] without any function of it: each says which one was missed. */
private inline fun <reified T : Any> missing(): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { proxy, method, args ->
        when (method.name) {
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args!![0]
            "toString" -> "missing ${T::class.simpleName}"
            else -> throw NotImplementedError("${T::class.simpleName}.${method.name}")
        }
    } as T
