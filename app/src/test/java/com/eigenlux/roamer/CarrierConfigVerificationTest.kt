package com.eigenlux.roamer

import com.eigenlux.roamer.core.CarrierConfigController.Readback
import com.eigenlux.roamer.core.CarrierConfigController.awaitSettled
import com.eigenlux.roamer.core.InstrumentationOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarrierConfigVerificationTest {

    @Test
    fun `matching country with the original carrier is partial even on a single SIM`() {
        val check = awaitSettled(listOf(7), outcome = null, timeoutMs = 0) {
            Readback("gb", "Vodafone", "GB", "Airtel NG")
        }.getValue(7)
        assertFalse(check.complete)
        assertTrue(check.partial)
        assertFalse(check.isoMismatch)
        assertTrue(check.nameMismatch)
        assertEquals("Airtel NG", check.name)
    }

    @Test
    fun `changing carriers within the same country waits for the requested name`() {
        val names = listOf("Three", "Vodafone").iterator()
        val check = awaitSettled(listOf(7), outcome = null) {
            Readback("gb", "Vodafone", "gb", names.next())
        }.getValue(7)
        assertTrue(check.complete)
        assertFalse(check.partial)
        assertEquals("Vodafone", check.name)
    }

    @Test
    fun `each SIM is checked independently and rejected SIMs are never polled`() {
        val outcome = InstrumentationOutcome(true, null, mapOf(11 to "rejected"))
        val checks = awaitSettled(listOf(7, 9, 11), outcome, timeoutMs = 0) { id ->
            when (id) {
                7 -> Readback("gb", "Vodafone", "gb", "Airtel NG")
                9 -> Readback("gb", "Vodafone", "gb", "Vodafone")
                else -> error("unexpected read of subId=$id")
            }
        }
        assertEquals(setOf(7, 9), checks.keys)
        assertTrue(checks.getValue(7).partial)
        assertTrue(checks.getValue(9).complete)
    }

    @Test
    fun `only nonblank requested fields matter and carrier spelling is exact`() {
        assertTrue(Readback("gb", " ", "GB", null).complete)
        assertTrue(Readback(null, "Vodafone", null, "Vodafone").complete)
        val wrongCase = Readback(null, "Vodafone", null, "vodafone")
        assertFalse(wrongCase.complete)
        assertFalse(wrongCase.partial)
        assertTrue(Readback("gb", "Vodafone", "ng", "Vodafone").partial)
    }

    @Test
    fun `missing values cannot confirm an override`() {
        val noMatch = Readback("gb", "Vodafone", "ng", null)
        assertFalse(noMatch.complete)
        assertFalse(noMatch.partial)
        assertTrue(Readback("gb", "Vodafone", "gb", "").partial)
        assertFalse(Readback("gb", null, null, null).complete)
    }
}
