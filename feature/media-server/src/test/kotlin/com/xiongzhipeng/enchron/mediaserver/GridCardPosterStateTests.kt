package com.xiongzhipeng.enchron.mediaserver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GridCardPosterStateTests {
    @Test
    fun progressNormalization() {
        assertEquals(0.0, GridCardPosterState.create(null, -0.25, null).watchedProgress!!, 0.0001)
        assertEquals(0.4, GridCardPosterState.create(null, 0.4, null).watchedProgress!!, 0.0001)
        assertEquals(1.0, GridCardPosterState.create(null, 1.25, null).watchedProgress!!, 0.0001)
        assertNull(GridCardPosterState.create(null, Double.NaN, null).watchedProgress)
        assertNull(GridCardPosterState.create(null, Double.POSITIVE_INFINITY, null).watchedProgress)
    }

    @Test
    fun unplayedCountNormalization() {
        assertNull(GridCardPosterState.create(null, null, -1).unplayedCount)
        assertNull(GridCardPosterState.create(null, null, 0).unplayedCount)
        assertEquals(3, GridCardPosterState.create(null, null, 3).unplayedCount)
    }
}
