package com.xiongzhipeng.enchron.mediasource

object TrackPreferenceScope {
    private val episodePatterns = listOf(
        Regex("""(?i)[\s._-]*S\d{1,2}\s*E\d{1,4}.*$"""),
        Regex("""(?i)[\s._-]*\d{1,2}x\d{1,4}.*$"""),
        Regex("""(?i)[\s._-]*(?:EP|E)\s*\d{1,4}.*$"""),
        Regex("""[\s._-]*第\s*\d{1,4}\s*[集话話].*$"""),
        Regex("""[\s._-]*\[\d{1,4}(?:v\d)?\].*$"""),
        Regex("""\s+-\s+\d{1,4}(?:\s+.*)?$""")
    )

    fun scopeKeyForTitle(parentScope: String, filenameOrTitle: String): String {
        val stem = filenameOrTitle.substringBeforeLast('.')
        var candidate = stem.trim()
        for (pattern in episodePatterns) {
            val stripped = pattern.replace(candidate, "").trim()
            if (stripped.isNotEmpty() && stripped.length < candidate.length) {
                candidate = stripped
                break
            }
        }
        val normalized = candidate
            .replace(Regex("""^\[[^\]]+]\s*"""), "")
            .replace(Regex("""[\s._-]+"""), " ")
            .trim()
            .lowercase()
        val series = normalized.ifBlank { stem.lowercase() }
        return "${parentScope.trim().lowercase()}::series::$series"
    }
}

data class VersionedMediaIdentity(
    val sourceId: String,
    val itemId: String,
    val versionId: String = "default"
) {
    val canonicalKey: String
        get() = "$sourceId::$itemId::$versionId"
}

object NaturalMediaNameOrder : Comparator<String> {
    override fun compare(a: String, b: String): Int {
        var ia = 0
        var ib = 0
        while (ia < a.length && ib < b.length) {
            val ca = a[ia]
            val cb = b[ib]
            if (ca.isDigit() && cb.isDigit()) {
                val startA = ia
                while (ia < a.length && a[ia].isDigit()) ia++
                val startB = ib
                while (ib < b.length && b[ib].isDigit()) ib++
                val numA = a.substring(startA, ia).trimStart('0')
                val numB = b.substring(startB, ib).trimStart('0')
                if (numA.length != numB.length) return numA.length.compareTo(numB.length)
                val cmp = numA.compareTo(numB)
                if (cmp != 0) return cmp
            } else {
                val cmp = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (cmp != 0) return cmp
                ia++
                ib++
            }
        }
        return a.length.compareTo(b.length)
    }
}
