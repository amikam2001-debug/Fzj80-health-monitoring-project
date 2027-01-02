package com.example.obdmonitor

/**
 * Extra service 01 readings of this truck, worked out from the recording of January 1, 2027. No Android code here.
 * F8: gear in the low bits, bit 08 set while the torque converter is locked up (matched RPM against speed).
 * ED: EGR gas temperature, 0.625 C per step (3.1 C is the open circuit value and 157.5 C the short circuit value in the repair manual).
 * E4, E5, E8 and F9 are only logged: what they are is not confirmed.
 */
object Drivetrain {
    val LOG_ONLY = listOf("E4", "E5", "E8", "F9")
    val EXTRA = listOf("F8", "ED") + LOG_ONLY

    /** 1 to 4, or 0 when the byte is not a gear. */
    fun gear(raw: Int) = (raw and 0xF7).let { if (it in 1..4) it else 0 }
    fun locked(raw: Int) = gear(raw) > 0 && raw and 0x08 != 0
    fun egrF(raw: Int) = raw * 0.625 * 9 / 5 + 32
    fun gearName(g: Int) = when (g) { 1 -> "1st"; 2 -> "2nd"; 3 -> "3rd"; 4 -> "4th"; else -> "--" }
}
