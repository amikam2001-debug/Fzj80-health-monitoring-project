package com.example.obdmonitor

/**
 * Test: does the truck's computer share the transmission fluid temperature?
 * Toyota keeps extra readings under service 21 ("read data by local identifier"). This asks for each of the
 * 256 numbers and logs whatever answers. It only reads: nothing but 01 and 21 requests goes to the truck.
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

    /** Who to ask: the computer itself, then everyone, then a separate transmission computer. */
    fun headers(source: String?): List<String> = listOf("6C${source ?: "10"}F1", "686AF1", "6C18F1").distinct()

    /** What came back for request 21 [pid], with headers on (3 header bytes, then the data). */
    fun kind(reply: String?, pid: String): Kind {
        if (reply == null || reply.uppercase().replace(" ", "").contains("NODATA")) return Kind.NONE
        val data = lines(reply).filter { it.length >= 10 }.map { it.substring(6) }
        return when {
            data.any { it.startsWith("61$pid") } -> Kind.ANSWER
            data.any { it.startsWith("7F21") } -> Kind.REFUSED
            else -> Kind.OTHER
        }
    }
}
