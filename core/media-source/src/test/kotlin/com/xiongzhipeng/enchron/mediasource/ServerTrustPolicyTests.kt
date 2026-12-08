package com.xiongzhipeng.enchron.mediasource

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

class ServerTrustPolicyTests {
    @Test
    fun untrustedCertificateReportingAndApprovalScope() = runBlocking {
        var approvalRequests = 0
        val changes = mutableListOf<ServerCertificateChange>()
        val policy = ServerTrustPolicy(
            approvalHandler = {
                approvalRequests += 1
                true
            },
            certificateChangeHandler = { changes.add(it) }
        )

        assertFalse(
            policy.reportUntrustedCertificate(
                address = "media.example:443",
                currentFingerprint = "DD:EE:FF",
                previousFingerprint = "AA:BB:CC"
            )
        )
        assertEquals(0, approvalRequests)
        assertEquals(
            listOf(
                ServerCertificateChange(
                    address = "media.example:443",
                    previousFingerprint = "AA:BB:CC",
                    currentFingerprint = "DD:EE:FF"
                )
            ),
            changes
        )

        changes.clear()
        assertFalse(
            policy.reportUntrustedCertificate(
                address = "new.example:443",
                currentFingerprint = "11:22:33",
                previousFingerprint = null
            )
        )
        assertTrue(changes.isEmpty())

        val inside = policy.withConnectionApproval(URI("https://media.example")) {
            policy.reportUntrustedCertificate(
                address = "media.example:443",
                currentFingerprint = "DD:EE:FF",
                previousFingerprint = "AA:BB:CC"
            )
        }
        val outside = policy.reportUntrustedCertificate(
            address = "media.example:443",
            currentFingerprint = "DD:EE:FF",
            previousFingerprint = "AA:BB:CC"
        )
        assertTrue(inside)
        assertFalse(outside)
        assertEquals(2, changes.size)
    }
}
