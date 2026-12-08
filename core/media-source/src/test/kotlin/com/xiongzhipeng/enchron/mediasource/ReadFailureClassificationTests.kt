package com.xiongzhipeng.enchron.mediasource

import org.junit.Assert.assertEquals
import org.junit.Test

class ReadFailureClassificationTests {
    @Test
    fun statusClassification() {
        val cases = listOf(
            408 to MediaSourceReadFailure.TRANSPORT_INTERRUPTED,
            429 to MediaSourceReadFailure.TRANSPORT_INTERRUPTED,
            500 to MediaSourceReadFailure.TRANSPORT_INTERRUPTED,
            502 to MediaSourceReadFailure.TRANSPORT_INTERRUPTED,
            503 to MediaSourceReadFailure.TRANSPORT_INTERRUPTED,
            504 to MediaSourceReadFailure.TRANSPORT_INTERRUPTED,
            403 to MediaSourceReadFailure.ACCESS_DENIED,
            404 to MediaSourceReadFailure.RESOURCE_MISSING,
            416 to MediaSourceReadFailure.INVALID_DATA,
            418 to null
        )
        for ((status, expected) in cases) {
            assertEquals("status=$status", expected, MediaSourceReadFailure.fromHttpStatusCode(status))
        }
    }
}
