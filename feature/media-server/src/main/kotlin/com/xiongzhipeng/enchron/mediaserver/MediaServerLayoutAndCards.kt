package com.xiongzhipeng.enchron.mediaserver

import kotlin.math.floor
import kotlin.math.max

data class FlowGridSize(val width: Double, val height: Double)

data class FlowGridPoint(val x: Double, val y: Double)

data class FlowGridArrangement(
    val origins: List<FlowGridPoint>,
    val totalHeight: Double
)

object FlowGridLayoutEngine {
    fun arrange(sizes: List<FlowGridSize>, width: Double, spacing: Double): FlowGridArrangement {
        var maxCardWidth = 0.0
        for (size in sizes) {
            if (size.width > maxCardWidth) maxCardWidth = size.width
        }
        return arrange(sizes = sizes, width = width, spacing = spacing, maxCardWidth = maxCardWidth)
    }

    fun arrange(
        sizes: List<FlowGridSize>,
        width: Double,
        spacing: Double,
        maxCardWidth: Double
    ): FlowGridArrangement {
        val origins = ArrayList<FlowGridPoint>(sizes.size)
        val cols = columns(fitting = width, cardWidth = maxCardWidth, spacing = spacing)
        val pitch = maxCardWidth + justifiedSpacing(width = width, cardWidth = maxCardWidth, columns = cols, spacing = spacing)
        var column = 0
        var y = 0.0
        var rowHeight = 0.0
        for (size in sizes) {
            if (column == cols) {
                column = 0
                y += rowHeight + spacing
                rowHeight = 0.0
            }
            origins.add(FlowGridPoint(x = column * pitch, y = y))
            column += 1
            if (size.height > rowHeight) rowHeight = size.height
        }
        val total = if (sizes.isEmpty()) 0.0 else y + rowHeight
        return FlowGridArrangement(origins = origins, totalHeight = total)
    }

    fun columns(fitting: Double, cardWidth: Double, spacing: Double): Int {
        return if (cardWidth > 0.0) {
            max(floor((fitting + spacing) / (cardWidth + spacing)).toInt(), 1)
        } else {
            1
        }
    }

    fun justifiedSpacing(width: Double, cardWidth: Double, columns: Int, spacing: Double): Double {
        return if (columns > 1) {
            max((width - columns * cardWidth) / (columns - 1).toDouble(), spacing)
        } else {
            spacing
        }
    }
}

class FlowGridLayoutCache(initialSizes: List<FlowGridSize> = emptyList()) {
    var sizes: List<FlowGridSize> = emptyList()
        private set
    var maxCardWidth: Double = 0.0
        private set
    var uniformHeight: Double? = null
        private set

    private var cachedWidth: Double? = null
    private var cachedSpacing: Double? = null
    private var cachedTotalHeight: Double = 0.0
    private var cachedArrangement: FlowGridArrangement? = null

    init {
        update(initialSizes)
    }

    fun update(newSizes: List<FlowGridSize>) {
        val changed = sizes != newSizes
        sizes = newSizes
        var maxW = 0.0
        var firstH: Double? = null
        var uniform = true
        for (s in newSizes) {
            if (s.width > maxW) maxW = s.width
            val expected = firstH
            if (expected != null) {
                if (s.height != expected) uniform = false
            } else {
                firstH = s.height
            }
        }
        maxCardWidth = maxW
        uniformHeight = if (uniform) firstH else null
        if (changed) {
            cachedWidth = null
            cachedSpacing = null
            cachedTotalHeight = 0.0
            cachedArrangement = null
        }
    }

    fun totalHeight(width: Double, spacing: Double): Double {
        if (cachedWidth == width && cachedSpacing == spacing) {
            return cachedTotalHeight
        }
        if (sizes.isEmpty()) {
            cachedWidth = width
            cachedSpacing = spacing
            cachedTotalHeight = 0.0
            cachedArrangement = null
            return 0.0
        }
        val uHeight = uniformHeight
        if (uHeight != null) {
            val cols = FlowGridLayoutEngine.columns(fitting = width, cardWidth = maxCardWidth, spacing = spacing)
            val rows = (sizes.size + cols - 1) / cols
            val total = rows * uHeight + (rows - 1) * spacing
            cachedWidth = width
            cachedSpacing = spacing
            cachedTotalHeight = total
            cachedArrangement = null
            return total
        }
        val arranged = FlowGridLayoutEngine.arrange(
            sizes = sizes,
            width = width,
            spacing = spacing,
            maxCardWidth = maxCardWidth
        )
        cachedWidth = width
        cachedSpacing = spacing
        cachedTotalHeight = arranged.totalHeight
        cachedArrangement = arranged
        return arranged.totalHeight
    }

    fun arrangement(width: Double, spacing: Double): FlowGridArrangement {
        if (cachedWidth == width && cachedSpacing == spacing) {
            cachedArrangement?.let { return it }
        }
        val arranged = FlowGridLayoutEngine.arrange(
            sizes = sizes,
            width = width,
            spacing = spacing,
            maxCardWidth = maxCardWidth
        )
        cachedWidth = width
        cachedSpacing = spacing
        cachedTotalHeight = arranged.totalHeight
        cachedArrangement = arranged
        return arranged
    }
}

@ConsistentCopyVisibility
data class GridCardPosterState private constructor(
    val artworkUrl: String?,
    val watchedProgress: Double?,
    val unplayedCount: Int?
) {
    companion object {
        fun create(
            artworkUrl: String?,
            watchedProgress: Double?,
            unplayedCount: Int?
        ): GridCardPosterState {
            val normalizedProgress = watchedProgress?.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0)
            val normalizedUnplayed = unplayedCount?.takeIf { it > 0 }
            return GridCardPosterState(
                artworkUrl = artworkUrl,
                watchedProgress = normalizedProgress,
                unplayedCount = normalizedUnplayed
            )
        }
    }
}
