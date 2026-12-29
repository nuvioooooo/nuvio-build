package com.nuvio.tv.core.dub

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * How far the running sync measurement is, in percent; null when nothing is being measured. A run
 * takes a token with [start]: only the newest run may change or hide the value, and it never goes
 * back (a window that has to be read again makes the list longer).
 *
 * Shares: 0-30 looking for the dense places of the dub, 30-95 reading the windows, then 100.
 */
internal object DubSyncProgress {
    private const val SCAN_END = 30
    private const val WINDOWS_END = 95

    private val state = MutableStateFlow<Int?>(null)
    val percent: StateFlow<Int?> = state

    private var current = 0

    @Synchronized
    fun start(): Int {
        state.value = 0
        return ++current
    }

    fun scanned(token: Int, done: Int, total: Int) = set(token, SCAN_END * done / total.coerceAtLeast(1))

    /** [steps] counts two per window: the original has been read, then the window is complete. */
    fun windows(token: Int, steps: Int, windows: Int) =
        set(token, SCAN_END + (WINDOWS_END - SCAN_END) * steps / (2 * windows.coerceAtLeast(1)))

    fun finished(token: Int) = set(token, 100)

    @Synchronized
    fun end(token: Int) {
        if (token == current) state.value = null
    }

    @Synchronized
    private fun set(token: Int, value: Int) {
        if (token != current) return
        state.value = maxOf(state.value ?: 0, value.coerceIn(0, 100))
    }
}
