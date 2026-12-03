package com.hello.kitty.root

/** The circle can be tapped only after this round's entry tap has settled. Times are monotonic. */
internal object CircleTapGate {
    private const val ENTRY_SETTLE_MS = 5_000L

    fun ready(entryClicks: Int, lastEntryAtMs: Long, nowMs: Long): Boolean =
        entryClicks > 0 && nowMs >= lastEntryAtMs && nowMs - lastEntryAtMs >= ENTRY_SETTLE_MS
}
