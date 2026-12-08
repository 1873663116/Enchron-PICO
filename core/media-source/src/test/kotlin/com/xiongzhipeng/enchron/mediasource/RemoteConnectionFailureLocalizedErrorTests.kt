package com.xiongzhipeng.enchron.mediasource

import org.junit.Assert.assertEquals
import org.junit.Test

class RemoteConnectionFailureLocalizedErrorTests {
    @Test
    fun localizedDescriptions() {
        val cases = listOf(
            RemoteConnectionFailure.CREDENTIALS_REJECTED to "Credentials rejected. Check your username and password.",
            RemoteConnectionFailure.SERVER_UNREACHABLE to "Server unreachable. Check the address and your network connection.",
            RemoteConnectionFailure.INVALID_ADDRESS to "Invalid address. Check the server address and try again.",
            RemoteConnectionFailure.REQUIRES_HTTPS to "This server requires HTTPS. Add https:// to the address and try again."
        )
        for ((failure, expected) in cases) {
            assertEquals(expected, failure.localizedDescription)
        }
    }
}
