package com.xiongzhipeng.enchron.mediasource

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteAddressScopeAndCleartextPolicyTest {
    @Test
    fun classifiesLocalAndPublicHosts() {
        assertEquals(RemoteAddressScope.LOOPBACK, RemoteAddressScope.classify("localhost"))
        assertEquals(RemoteAddressScope.LOOPBACK, RemoteAddressScope.classify("127.0.0.1"))
        assertEquals(RemoteAddressScope.LOCAL_MDNS, RemoteAddressScope.classify("nas.local"))
        assertEquals(RemoteAddressScope.BARE_HOSTNAME, RemoteAddressScope.classify("mediaserver"))
        assertEquals(RemoteAddressScope.CARRIER_GRADE_NAT, RemoteAddressScope.classify("100.64.0.1"))
        assertEquals(RemoteAddressScope.LINK_LOCAL, RemoteAddressScope.classify("169.254.1.1"))
        assertEquals(RemoteAddressScope.PUBLIC_INTERNET, RemoteAddressScope.classify("media.example.com"))
        assertEquals(RemoteAddressScope.PUBLIC_INTERNET, RemoteAddressScope.classify("198.51.100.10"))
        assertTrue(RemoteAddressScope.CARRIER_GRADE_NAT.keepsCleartextOffThePublicInternet)
        assertFalse(RemoteAddressScope.PUBLIC_INTERNET.keepsCleartextOffThePublicInternet)
    }

    @Test
    fun promptsOnceBeforeSendingPublicCleartextCredentials() {
        val policy = CleartextExposurePolicy()
        assertEquals(CleartextDecision.Proceed, policy.decision("https", "media.example.com"))
        assertEquals(CleartextDecision.Proceed, policy.decision("http", "nas.local"))
        assertEquals(
            CleartextDecision.AskBeforeSending("media.example.com"),
            policy.decision("http", "media.example.com")
        )
        policy.acknowledge("media.example.com")
        assertEquals(CleartextDecision.Proceed, policy.decision("http", "media.example.com"))
    }
}
