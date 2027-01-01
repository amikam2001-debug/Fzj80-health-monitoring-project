package com.example.obdmonitor

/**
 * Test: does the truck's computer share the transmission fluid temperature?
 * 1. Control: ask for something it surely answers (coolant, 01 05), the normal way and addressed to it directly.
 * 2. Ask for every number of service 01, including B4, which owners of newer Toyotas use for this temperature.
 * 3. Only if direct questions turn out to work a different way than before: ask service 21 again that way.
 * It only reads: nothing but 01 and 21 requests goes to the truck.
 */
object TransProbe {
    @Volatile var wanted = false
    @Volatile var running = false
    @Volatile var stop = false
    @Volatile var status = "Not run yet"

    enum class Kind { ANSWER, REFUSED, NONE, OTHER }

    private fun lines(reply: String) = reply.split('\r', '\n').map { l -> l.uppercase().filter { it in '0'..'9' || it in 'A'..'F' } }.filter { it.isNotEmpty() }

    /** Address of the computer that answers, taken from a 0100 reply with headers on (48 6B <address> 41 00 ...). */
    fun sourceOf(reply: String?): String? =
        reply?.let { r -> lines(r).firstOrNull { it.length >= 10 && it.startsWith("486B") && it.substring(6).startsWith("4100") }?.substring(4, 6) }

    /** What came back for request [service] [pid], with headers on (3 header bytes, then the data). */
    fun kind(reply: String?, service: String, pid: String): Kind {
        if (reply == null || reply.uppercase().replace(" ", "").contains("NODATA")) return Kind.NONE
        val data = lines(reply).filter { it.length >= 10 }.map { it.substring(6) }
        val positive = "%02X".format(service.toInt(16) + 0x40) + pid
        return when {
            data.any { it.startsWith(positive) } -> Kind.ANSWER
            data.any { it.startsWith("7F$service") } -> Kind.REFUSED
            else -> Kind.OTHER
        }
    }

    /** First data byte of a service 01 answer (headers on, checksum last). */
    fun firstByte(reply: String?, pid: String): Int? =
        reply?.let { r -> lines(r).firstOrNull { it.length >= 14 && it.substring(6).startsWith("41$pid") }?.substring(10, 12)?.toInt(16) }

    /** The owners' formula for 01 B4: degrees C = byte - 40. */
    fun fahrenheit(byte: Int) = Math.round((byte - 40) * 9 / 5.0 + 32).toInt()
}
