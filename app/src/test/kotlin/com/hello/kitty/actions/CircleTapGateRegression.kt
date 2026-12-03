package com.hello.kitty.root

import org.junit.Test

/** Runs the same gate used by RootPunchRunner; no Android runtime or tap is needed. */
class CircleTapGateTest {
    @Test
    fun run() {
    check(!CircleTapGate.ready(0, 0L, 99_000L)) { "no circle tap without an entry tap" }
    check(!CircleTapGate.ready(1, 10_000L, 14_999L)) { "wait the full five seconds" }
    check(CircleTapGate.ready(1, 10_000L, 15_000L)) { "allow at the boundary" }
    check(!CircleTapGate.ready(2, 16_000L, 20_999L)) { "entry retry resets the wait" }
    check(CircleTapGate.ready(2, 16_000L, 21_000L))
    check(!CircleTapGate.ready(1, 16_000L, 15_999L)) { "clock cannot run backwards" }
    println("Circle tap timing checks passed")
}
}
