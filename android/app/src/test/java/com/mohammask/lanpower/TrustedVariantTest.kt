package com.mohammask.lanpower

import org.junit.Assert.assertEquals
import org.junit.Test

class TrustedVariantTest {
    @Test
    fun usesIsolatedApplicationDataAndVersion() {
        // Legacy LanPower may have persisted plaintext PINs. Never reuse its app sandbox.
        assertEquals("com.mohammask.lanpower.trusted", BuildConfig.APPLICATION_ID)
        assertEquals(2, BuildConfig.VERSION_CODE)
        assertEquals("2.0.0", BuildConfig.VERSION_NAME)
    }

    @Test
    fun onlyDebugBuildsAreDebuggable() {
        assertEquals(BuildConfig.BUILD_TYPE == "debug", BuildConfig.DEBUG)
    }
}
