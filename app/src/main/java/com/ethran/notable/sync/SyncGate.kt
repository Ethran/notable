package com.ethran.notable.sync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keeps sync from changing notebooks while an export reads them. An export [hold]s sync once no
 * sync is running; a sync [enter]s once no export holds it, so it waits its turn instead of being
 * dropped. Syncs don't wait for each other here: the sync mutex decides between them.
 */
@Singleton
class SyncGate @Inject constructor() {
    private data class Counts(val holds: Int = 0, val syncs: Int = 0)

    private val counts = MutableStateFlow(Counts())

    /** Waits until no export holds sync, then counts a running sync until [leave]. */
    suspend fun enter() {
        while (true) {
            val now = counts.first { it.holds == 0 }
            if (counts.compareAndSet(now, now.copy(syncs = now.syncs + 1))) return
        }
    }

    fun leave() = counts.update { it.copy(syncs = it.syncs - 1) }

    /** Holds sync back if no sync is running; returns whether it did. */
    fun tryHold(): Boolean {
        val now = counts.value
        return now.syncs == 0 && counts.compareAndSet(now, now.copy(holds = now.holds + 1))
    }

    /** Waits until no sync is running, then holds sync back until [release]. */
    suspend fun hold() {
        while (true) {
            val now = counts.first { it.syncs == 0 }
            if (counts.compareAndSet(now, now.copy(holds = now.holds + 1))) return
        }
    }

    fun release() = counts.update { it.copy(holds = it.holds - 1) }
}
