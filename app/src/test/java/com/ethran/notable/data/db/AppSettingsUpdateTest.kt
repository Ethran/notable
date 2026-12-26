package com.ethran.notable.data.db

import com.ethran.notable.data.datastore.AppSettings
import com.ethran.notable.data.datastore.GlobalAppSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CyclicBarrier
import kotlin.concurrent.thread

class AppSettingsUpdateTest {

    private val stored = mutableListOf<AppSettings>()
    private val writer = LatestValueWriter({ GlobalAppSettings.current }) { stored += it }

    @Before
    fun reset() {
        GlobalAppSettings.resetForTest()
    }

    private suspend fun loadDefaults() =
        writer.load(
            load = { AppSettings(version = 1) },
            publish = { GlobalAppSettings.updateInMemory { _ -> it } },
        )

    @Test
    fun concurrentFieldUpdates_noneIsLost() {
        val threads = 8
        val perThread = 100
        val start = CyclicBarrier(threads)
        List(threads) { t ->
            thread {
                start.await()
                repeat(perThread) { i ->
                    GlobalAppSettings.updateInMemory {
                        it.copy(quickNavPages = it.quickNavPages + "$t-$i")
                    }
                }
            }
        }.forEach { it.join() }

        assertEquals(threads * perThread, GlobalAppSettings.current.quickNavPages.toSet().size)
    }

    @Test
    fun persist_alwaysEndsWithTheLatestValue() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val written = mutableListOf<AppSettings>()
        var calls = 0
        // Recorded when a write finishes, so an older write finishing last would show up last.
        val gated = LatestValueWriter({ GlobalAppSettings.current }) { value ->
            if (++calls == 1) {
                entered.complete(Unit)
                release.await()
            }
            written += value
        }
        gated.load(load = { AppSettings(version = 1) }, publish = {})
        GlobalAppSettings.updateInMemory { it.copy(debugMode = true) }
        val first = async { gated.persist() }
        entered.await()
        GlobalAppSettings.updateInMemory { it.copy(scribbleToEraseEnabled = true) }
        val second = async { gated.persist() }
        release.complete(Unit)
        first.await()
        second.await()

        assertEquals(GlobalAppSettings.current, written.last())
        assertTrue(written.last().debugMode && written.last().scribbleToEraseEnabled)
    }

    @Test
    fun load_publishesAndMarksSavedTogether_soUnchangedValueIsNotRewritten() = runBlocking {
        val loaded = AppSettings(version = 1, debugMode = true)
        writer.load(load = { loaded }, publish = { GlobalAppSettings.updateInMemory { _ -> it } })

        assertEquals(loaded, GlobalAppSettings.current)
        writer.persist()
        assertTrue(stored.isEmpty())

        GlobalAppSettings.updateInMemory { it.copy(scribbleToEraseEnabled = true) }
        writer.persist()
        assertEquals(1, stored.size)
    }

    @Test
    fun persist_completesWhenTheCallerIsCancelled() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val written = mutableListOf<AppSettings>()
        val gated = LatestValueWriter({ GlobalAppSettings.current }) { value ->
            entered.complete(Unit)
            release.await()
            written += value
        }
        gated.load(load = { AppSettings(version = 1) }, publish = {})
        GlobalAppSettings.updateInMemory { it.copy(debugMode = true) }
        val job = launch { gated.persist() }
        entered.await()

        release.complete(Unit)
        job.cancelAndJoin()

        assertEquals(listOf(GlobalAppSettings.current), written)
    }

    @Test
    fun persist_retriesAfterAWriteFails() = runBlocking {
        var failNext = true
        val errors = mutableListOf<Exception>()
        val flaky = LatestValueWriter({ GlobalAppSettings.current }, errors::add) { value ->
            if (failNext) {
                failNext = false
                throw IllegalStateException("disk")
            }
            stored += value
        }
        flaky.load(load = { AppSettings(version = 1) }, publish = {})
        GlobalAppSettings.updateInMemory { it.copy(debugMode = true) }

        flaky.persist()
        assertEquals(1, errors.size)
        assertTrue(stored.isEmpty())

        flaky.persist()
        assertEquals(listOf(GlobalAppSettings.current), stored)
    }

    @Test
    fun failedLoad_leavesSavingDisabledUntilALoadSucceeds() = runBlocking {
        val _ = runCatching { writer.load(load = { error("no storage") }, publish = {}) }
        GlobalAppSettings.updateInMemory { it.copy(debugMode = true) }
        writer.persist()
        assertTrue(stored.isEmpty())

        loadDefaults()
        GlobalAppSettings.updateInMemory { it.copy(scribbleToEraseEnabled = true) }
        writer.persist()
        assertEquals(1, stored.size)
    }

    @Test
    fun updatesBeforeLoadAreReplayedOnTheStoredValueAndPersisted() = runBlocking {
        GlobalAppSettings.resetForTest(loaded = false)
        GlobalAppSettings.updateInMemory { it.copy(showWelcome = false) }
        writer.persist()
        assertTrue(stored.isEmpty())

        val onDisk = AppSettings(version = 1, debugMode = true)
        writer.load(load = { onDisk }, publish = { GlobalAppSettings.publishLoaded(it) })
        writer.persist()

        assertTrue(GlobalAppSettings.current.debugMode)
        assertEquals(false, GlobalAppSettings.current.showWelcome)
        assertEquals(GlobalAppSettings.current, stored.single())
    }

    @Test
    fun updateThenAnotherLoad_isNotLost() = runBlocking {
        loadDefaults()
        GlobalAppSettings.updateInMemory { it.copy(debugMode = true) }

        // A second load (e.g. from the welcome flow) must not publish the stored value over memory.
        writer.load(load = { AppSettings(version = 1) }, publish = GlobalAppSettings::publishLoaded)
        writer.persist()

        assertTrue(GlobalAppSettings.current.debugMode)
        assertTrue(stored.single().debugMode)
    }
}
