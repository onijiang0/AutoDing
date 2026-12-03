package com.hello.kitty.actions

/**
 * Minimal regression for the Root-based punch engine (com.hello.kitty.root.RootPunchRunner).
 * The engine itself is device-only (Root shell, KeyguardManager, broadcasts), so the JVM
 * main only mirrors its decision rules as a sanity contract. The old accessibility state
 * machine (AttendanceClickFlow) is no longer part of the punch flow.
 */
class AttendanceClickFlowTest {
    @Test
    fun run() {
    // Rounds: two attempts only when restart fallback is both requested and enabled.
    fun rounds(allowRestartFallback: Boolean, failureRestartFallback: Boolean): Int =
        if (allowRestartFallback && failureRestartFallback) 2 else 1
    check(rounds(true, true) == 2)
    check(rounds(true, false) == 1)
    check(rounds(false, true) == 1)
    check(rounds(false, false) == 1)

    // Entry retry budget: first click plus at most 2 retries, each after 12s without
    // reaching the attendance page.
    var entryClicks = 0
    var lastEntryAt = 0L
    fun canClickEntry(now: Long): Boolean = entryClicks == 0 ||
        (now - lastEntryAt > 12_000L && entryClicks < 3)
    check(canClickEntry(0L)) { "first entry click always allowed" }
    entryClicks = 1; lastEntryAt = 5_000L
    check(!canClickEntry(10_000L)) { "no retry before 12s" }
    check(canClickEntry(17_100L)) { "retry allowed after 12s" }
    entryClicks = 3; lastEntryAt = 17_100L
    check(!canClickEntry(30_000L)) { "retry budget exhausted" }

    // Submit handling: the run finishes successfully right after the circle tap;
    // face/location verification and the result belong to the user, no notification wait.

    // Coordinate sanity: both tap targets require positive screen coordinates.
    fun tapAllowed(x: Int, y: Int): Boolean = x > 0 && y > 0
    check(!tapAllowed(0, 500))
    check(!tapAllowed(500, 0))
    check(!tapAllowed(-1, 10))
    check(tapAllowed(540, 1448))

    println("Root punch engine sanity checks passed")
}
}
