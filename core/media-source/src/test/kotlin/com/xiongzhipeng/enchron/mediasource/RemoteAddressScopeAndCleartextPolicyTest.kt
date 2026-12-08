package com.xiongzhipeng.enchron.mediasource

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteAddressScopeAndCleartextPolicyTest {
    @Test
    fun classifiesLocalAndPublicHosts() {
        assertEquals(RemoteAddressScope.UNQUALIFIED_NAME, RemoteAddressScope.classify("localhost"))
        assertEquals(RemoteAddressScope.LOOPBACK, RemoteAddressScope.classify("127.0.0.1"))
        assertEquals(RemoteAddressScope.MULTICAST_DNS_NAME, RemoteAddressScope.classify("nas.local"))
        assertEquals(RemoteAddressScope.UNQUALIFIED_NAME, RemoteAddressScope.classify("mediaserver"))
        assertEquals(RemoteAddressScope.CARRIER_GRADE_NAT, RemoteAddressScope.classify("100.64.0.1"))
        assertEquals(RemoteAddressScope.LINK_LOCAL, RemoteAddressScope.classify("169.254.1.1"))
        assertEquals(RemoteAddressScope.QUALIFIED_NAME, RemoteAddressScope.classify("media.example.com"))
        assertEquals(RemoteAddressScope.PUBLIC_ADDRESS, RemoteAddressScope.classify("198.51.100.10"))
        assertTrue(RemoteAddressScope.CARRIER_GRADE_NAT.keepsCleartextOffThePublicInternet)
        assertFalse(RemoteAddressScope.PUBLIC_ADDRESS.keepsCleartextOffThePublicInternet)
        assertFalse(RemoteAddressScope.QUALIFIED_NAME.keepsCleartextOffThePublicInternet)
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
