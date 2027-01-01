package com.example.obdmonitor

/**
 * Records the 23 extra service 01 readings this truck answers (found by the test of January 1), to work out
 * what they are. Normal monitoring goes on; one extra reading is asked for whenever the link is idle.
 * The guided test names what to do every few seconds, so a change in a number can be matched with it.
 */
object Recorder {
    val PIDS = "C3 C4 C6 CB D1 E1 E2 E4 E5 E8 E9 EA EB EC ED EF F0 F1 F2 F3 F8 F9 FA".split(" ")
    val STEPS = listOf(
        "Sit still. Shifter in P, feet off the pedals.",
        "Press and HOLD the brake.",
        "Release the brake.",
        "Press the accelerator halfway and hold it.",
        "Release the accelerator.",
        "Hold the brake. Shift to R.",
        "Keep holding the brake. Shift to N.",
        "Keep holding the brake. Shift to D.",
        "Keep holding the brake. Shift to 2.",
        "Keep holding the brake. Shift to L.",
        "Shift back to P, then release the brake.",
        "Start the engine. Leave it in P.",
        "Let it idle. Do nothing.",
        "Turn the A/C on.",
        "Turn the A/C off.")
    const val STEP_MS = 12000L
    const val MAX_MS = 60 * 60000L      // a forgotten recording stops by itself

    @Volatile var on = false; @Volatile var guided = false; @Volatile var startedAt = 0L
    @Volatile var rounds = 0; @Volatile var status = "Not recording"

    fun start(withSteps: Boolean, now: Long) { guided = withSteps; startedAt = now; rounds = 0; status = "Recording"; on = true }

    /** Step of the guided test after [elapsed] ms, or -1 when it is over. The engine start gets double time. */
    fun stepAt(elapsed: Long): Int {
        var end = 0L
        for (i in STEPS.indices) { end += length(i); if (elapsed < end) return i }
        return -1
    }
    fun length(step: Int) = if (step == 11) 2 * STEP_MS else STEP_MS
    fun secondsLeft(elapsed: Long): Int {
        var end = 0L
        for (i in STEPS.indices) { end += length(i); if (elapsed < end) return ((end - elapsed + 999) / 1000).toInt() }
        return 0
    }
}
