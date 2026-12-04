package com.mdmesh.policy.wifi

import com.mdmesh.policy.PolicyOutcome
import com.mdmesh.policy.UserRestrictions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** `wifiShare`: protects only the admin's own networks; what Android 11/12 and 13+ get; never on Android 10. */
class WifiSharePolicyTest {

    private class Fake {
        var lockdown: Boolean? = null
        val active = mutableSetOf<String>()
        fun policy(sdk: Int, owner: Boolean = true) = WifiSharePolicy(
            lockdown = { lockdown = it },
            restriction = { k, add -> if (add) active += k else active -= k },
            sdk = sdk,
            isDeviceOwner = { owner },
        )
    }

    @Test fun `protected on Android 13+ locks the networks and hides Share`() {
        val f = Fake()
        assertEquals(PolicyOutcome.Applied, f.policy(33).setEnabled(false))
        assertEquals(true, f.lockdown)
        assertEquals(setOf(UserRestrictions.DISALLOW_SHARING_ADMIN_CONFIGURED_WIFI), f.active)
    }

    @Test fun `protected on Android 11 and 12 is the lockdown only`() {
        val f = Fake()
        assertEquals(PolicyOutcome.Applied, f.policy(31).setEnabled(false))
        assertEquals(true, f.lockdown)
        assertTrue(f.active.isEmpty())
    }

    @Test fun `not protected lifts both`() {
        val f = Fake().apply { lockdown = true; active += UserRestrictions.DISALLOW_SHARING_ADMIN_CONFIGURED_WIFI }
        assertEquals(PolicyOutcome.Applied, f.policy(34).setEnabled(true))
        assertEquals(false, f.lockdown)
        assertTrue(f.active.isEmpty())
    }

    @Test fun `never advertised on Android 10 or without Device Owner`() {
        assertFalse(Fake().policy(29).isSupported())
        assertFalse(Fake().policy(34, owner = false).isSupported())
        assertTrue(Fake().policy(30).isSupported())
    }

    @Test fun `a platform refusal is reported, not swallowed`() {
        val p = WifiSharePolicy({ throw SecurityException("no") }, { _, _ -> }, 33) { true }
        assertTrue(p.setEnabled(false) is PolicyOutcome.Failed)
    }

    @Test fun `the restriction string matches Android`() {
        assertEquals("no_sharing_admin_configured_wifi", UserRestrictions.DISALLOW_SHARING_ADMIN_CONFIGURED_WIFI)
    }
}
