package dev.simbridge.link.calllog

import dev.simbridge.protocol.v1.CallLogEntry
import dev.simbridge.protocol.v1.CallLogEntry.Type
import org.junit.Assert.assertEquals
import org.junit.Test

class CallLogRowsTest {
    private fun entry(number: String? = "+15550100", presentation: Int = 1, date: Long = 5, duration: Long = 7, type: Int = 1, sub: Int = 2): CallLogEntry =
        CallLogRows.entry(9, number, presentation, date, duration, type, sub)

    @Test
    fun `a row is passed on`() {
        assertEquals(
            CallLogEntry.newBuilder().setId(9).setAddress("+15550100").setDateMs(5).setDurationS(7).setType(Type.INCOMING).setSubscriptionId(2).build(),
            entry(),
        )
    }

    @Test
    fun `types go by their meaning and not by their number`() {
        val expected = mapOf(
            1 to Type.INCOMING, 2 to Type.OUTGOING, 3 to Type.MISSED, 5 to Type.REJECTED, 6 to Type.BLOCKED,
            0 to Type.TYPE_UNSPECIFIED, 4 to Type.TYPE_UNSPECIFIED, 7 to Type.TYPE_UNSPECIFIED, 1000 to Type.TYPE_UNSPECIFIED, -1 to Type.TYPE_UNSPECIFIED,
        )
        for ((android, ours) in expected) assertEquals("$android", ours, entry(type = android).type)
    }

    @Test
    fun `a number that is missing or not to be shown is empty`() {
        for (n in listOf(null, "", " ", "-1", "-2", "-3")) assertEquals("", entry(number = n).address)
        for (p in listOf(0, 2, 3, 4)) assertEquals("", entry(presentation = p).address)
        assertEquals("12-34", entry(number = " 12-34 ").address)
        assertEquals("*140#", entry(number = "*140#").address)
        assertEquals(64, entry(number = "1".repeat(100)).address.length)
    }

    @Test
    fun `numbers that make no sense do no harm`() {
        assertEquals(0L, entry(date = -1).dateMs)
        assertEquals(0, entry(duration = -1).durationS)
        assertEquals(Int.MAX_VALUE, entry(duration = Long.MAX_VALUE).durationS)
        assertEquals(0, entry(sub = -1).subscriptionId)
    }

    @Test
    fun `the SIM is the one of Telecom's account`() {
        val sims = listOf(SimAccount("phone/Service", "3", 1), SimAccount("phone/Service", "8998", 2), SimAccount("voip/Service", "3", 9))
        fun sub(component: String?, id: String?) = CallLogRows.subscription(component, id, sims)
        assertEquals("the id is not the subscription", 1, sub("phone/Service", "3"))
        assertEquals(2, sub("phone/Service", "8998"))
        assertEquals(9, sub("voip/Service", "3"))
        assertEquals("without a component, only when it is clear", 2, sub(null, "8998"))
        assertEquals(0, sub("", "3"))
        assertEquals("a SIM that is gone", 0, sub("phone/Service", "7"))
        assertEquals("another app's account", 0, sub("other/Service", "8998"))
        assertEquals(0, sub("phone/Service", null))
        assertEquals(0, sub(null, ""))
        assertEquals(0, CallLogRows.subscription("phone/Service", "3", emptyList()))
    }
}
