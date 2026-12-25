package com.eigenlux.roamer

import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.test.platform.app.InstrumentationRegistry
import com.eigenlux.roamer.core.CarrierConfigController
import com.eigenlux.roamer.core.InstrumentationOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class CarrierConfigReadbackTest {

    /** Exercise the real telephony getters and localized report without writing to the SIM. */
    @Test
    fun matchingCountryAloneDoesNotConfirmCarrierName() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val id = SubscriptionManager.getDefaultSubscriptionId()
        assumeTrue(SubscriptionManager.isValidSubscriptionId(id))
        val tm = ctx.getSystemService(TelephonyManager::class.java).createForSubscriptionId(id)
        val iso = tm.simCountryIso.orEmpty()
        val name = tm.simOperatorName.orEmpty()
        assumeTrue(iso.isNotBlank() && name.isNotBlank())

        val requested = if (name == "Vodafone") "Three" else "Vodafone"
        val result = CarrierConfigController.verifyOverride(
            ctx, listOf(id), iso, requested, InstrumentationOutcome(true, null, emptyMap()),
        )

        assertFalse(result.ok)
        assertTrue(result.partial)
        assertEquals(0, result.succeeded)
        assertEquals(ctx.getString(R.string.result_override_iso_only), result.output.lineSequence().first())
        assertTrue(result.output.contains(requested))
        assertTrue(result.output.contains(name))
    }
}
