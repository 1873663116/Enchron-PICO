package com.xiongzhipeng.enchron.mediasource

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

class RemoteAddressScopeTests {
    @Test
    fun scopeOfHost() {
        val cases = listOf(
            "127.0.0.1" to RemoteAddressScope.LOOPBACK,
            "127.255.255.254" to RemoteAddressScope.LOOPBACK,
            "::1" to RemoteAddressScope.LOOPBACK,
            "128.0.0.0" to RemoteAddressScope.PUBLIC_ADDRESS,
            "126.255.255.255" to RemoteAddressScope.PUBLIC_ADDRESS,
            "fec0::1" to RemoteAddressScope.PUBLIC_ADDRESS,
            "fe80::1%en0" to RemoteAddressScope.LINK_LOCAL,
            "febf::1" to RemoteAddressScope.LINK_LOCAL,
            "169.254.0.1" to RemoteAddressScope.LINK_LOCAL,
            "fe80::1" to RemoteAddressScope.LINK_LOCAL,
            "10.0.0.0" to RemoteAddressScope.PRIVATE_NETWORK,
            "10.255.255.255" to RemoteAddressScope.PRIVATE_NETWORK,
            "172.16.0.0" to RemoteAddressScope.PRIVATE_NETWORK,
            "172.31.255.255" to RemoteAddressScope.PRIVATE_NETWORK,
            "192.168.0.0" to RemoteAddressScope.PRIVATE_NETWORK,
            "192.168.5.28" to RemoteAddressScope.PRIVATE_NETWORK,
            "fd7a:115c:a1e0::7301:67a9" to RemoteAddressScope.PRIVATE_NETWORK,
            "fc00::1" to RemoteAddressScope.PRIVATE_NETWORK,
            "fdff::1" to RemoteAddressScope.PRIVATE_NETWORK,
            "[fd7a:115c:a1e0::7301:67a9]" to RemoteAddressScope.PRIVATE_NETWORK,
            "::ffff:192.168.5.28" to RemoteAddressScope.PRIVATE_NETWORK,
            "172.15.255.255" to RemoteAddressScope.PUBLIC_ADDRESS,
            "172.32.0.0" to RemoteAddressScope.PUBLIC_ADDRESS,
            "192.167.255.255" to RemoteAddressScope.PUBLIC_ADDRESS,
            "192.169.0.0" to RemoteAddressScope.PUBLIC_ADDRESS,
            "100.63.255.255" to RemoteAddressScope.PUBLIC_ADDRESS,
            "100.128.0.0" to RemoteAddressScope.PUBLIC_ADDRESS,
            "fe00::1" to RemoteAddressScope.PUBLIC_ADDRESS,
            "2001:db8::1" to RemoteAddressScope.PUBLIC_ADDRESS,
            "::ffff:203.0.113.92" to RemoteAddressScope.PUBLIC_ADDRESS,
            "203.0.113.92" to RemoteAddressScope.PUBLIC_ADDRESS,
            "203.0.113.8" to RemoteAddressScope.PUBLIC_ADDRESS,
            "100.64.0.0" to RemoteAddressScope.CARRIER_GRADE_NAT,
            "100.100.100.100" to RemoteAddressScope.CARRIER_GRADE_NAT,
            "100.127.255.255" to RemoteAddressScope.CARRIER_GRADE_NAT,
            "mac-mini.local" to RemoteAddressScope.MULTICAST_DNS_NAME,
            "Mac-mini.LOCAL" to RemoteAddressScope.MULTICAST_DNS_NAME,
            "mac-mini" to RemoteAddressScope.UNQUALIFIED_NAME,
            "mac-mini.tailnet.example" to RemoteAddressScope.QUALIFIED_NAME,
            "myserver.duckdns.org" to RemoteAddressScope.QUALIFIED_NAME
        )
        for ((host, expected) in cases) {
            assertEquals("host=$host", expected, RemoteAddressScope.classify(host))
        }
    }

    @Test
    fun containment() {
        val cases = listOf(
            RemoteAddressScope.LOOPBACK to true,
            RemoteAddressScope.PRIVATE_NETWORK to true,
            RemoteAddressScope.LINK_LOCAL to true,
            RemoteAddressScope.CARRIER_GRADE_NAT to true,
            RemoteAddressScope.MULTICAST_DNS_NAME to true,
            RemoteAddressScope.UNQUALIFIED_NAME to true,
            RemoteAddressScope.PUBLIC_ADDRESS to false,
            RemoteAddressScope.QUALIFIED_NAME to false
        )
        for ((scope, keepsCleartextOff) in cases) {
            assertEquals("scope=$scope", keepsCleartextOff, scope.keepsCleartextOffThePublicInternet)
        }
    }

    @Test
    fun decision() {
        val cases = listOf(
            "http://192.168.5.28:8096" to CleartextDecision.Proceed,
            "http://100.100.100.100:8096" to CleartextDecision.Proceed,
            "http://mac-mini.local:8096" to CleartextDecision.Proceed,
            "https://203.0.113.92:8096" to CleartextDecision.Proceed,
            "HTTPS://203.0.113.92:8096" to CleartextDecision.Proceed,
            "http://203.0.113.92:8096" to CleartextDecision.AskBeforeSending("203.0.113.92"),
            "HTTP://203.0.113.92:8096" to CleartextDecision.AskBeforeSending("203.0.113.92"),
            "http://myserver.duckdns.org" to CleartextDecision.AskBeforeSending("myserver.duckdns.org")
        )
        for ((address, expected) in cases) {
            val policy = CleartextExposurePolicy()
            assertEquals("address=$address", expected, policy.decision(URI(address)))
        }
    }

    @Test
    fun authorizationLifecycle() = runBlocking {
        val exposed = URI("http://203.0.113.92:8096")
        val otherPort = URI("http://203.0.113.92:8920")
        val contained = URI("http://192.168.5.28:8096")

        val ack = CleartextExposurePolicy()
        assertEquals(CleartextDecision.AskBeforeSending("203.0.113.92"), ack.decision(exposed))
        ack.acknowledge("203.0.113.92")
        assertEquals(CleartextDecision.Proceed, ack.decision(exposed))
        assertEquals(CleartextDecision.Proceed, ack.decision(otherPort))

        val approvedHosts = mutableListOf<String>()
        val approvePolicy = CleartextExposurePolicy(approvalHandler = { host ->
            approvedHosts.add(host)
            true
        })
        assertTrue(approvePolicy.authorize(exposed))
        assertTrue(approvePolicy.authorize(exposed))
        assertEquals(listOf("203.0.113.92"), approvedHosts)

        val declinedHosts = mutableListOf<String>()
        val declinePolicy = CleartextExposurePolicy(approvalHandler = { host ->
            declinedHosts.add(host)
            false
        })
        assertFalse(declinePolicy.authorize(exposed))
        assertFalse(declinePolicy.authorize(exposed))
        assertEquals(listOf("203.0.113.92", "203.0.113.92"), declinedHosts)

        val unwired = CleartextExposurePolicy()
        assertTrue(unwired.authorize(exposed))
        assertTrue(unwired.authorize(contained))
        assertEquals(CleartextDecision.AskBeforeSending("203.0.113.92"), unwired.decision(exposed))
    }
}
