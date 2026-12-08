package com.xiongzhipeng.enchron.nativemedia

enum class PBFFmpegMode(val rawValue: Int) {
    PBFFmpegModeCompressed(0);

    companion object {
        fun fromRawValue(value: Int): PBFFmpegMode? = entries.firstOrNull { it.rawValue == value }
    }
}

enum class PBFFmpegReadResult(val rawValue: Int) {
    PBFFmpegReadResultSample(0),
    PBFFmpegReadResultEnd(1),
    PBFFmpegReadResultCancelled(2),
    PBFFmpegReadResultError(-1);

    companion object {
        fun fromRawValue(value: Int): PBFFmpegReadResult =
            entries.firstOrNull { it.rawValue == value } ?: PBFFmpegReadResultError
    }
}

enum class PBFFmpegActiveFailureCause(val rawValue: Int) {
    PBFFmpegActiveFailureCauseNone(0),
    PBFFmpegActiveFailureCauseConnectionInterrupted(1),
    PBFFmpegActiveFailureCauseSourceFileMissing(2),
    PBFFmpegActiveFailureCauseSourceAccessDenied(3),
    PBFFmpegActiveFailureCauseMediaDataCorrupt(4);

    companion object {
        fun fromRawValue(value: Int): PBFFmpegActiveFailureCause =
            entries.firstOrNull { it.rawValue == value } ?: PBFFmpegActiveFailureCauseNone
    }
}

enum class PBFFmpegMediaStreamCategory(val rawValue: Int) {
    PBFFmpegMediaStreamCategoryOther(0),
    PBFFmpegMediaStreamCategoryVideo(1),
    PBFFmpegMediaStreamCategoryAudio(2),
    PBFFmpegMediaStreamCategorySubtitle(3);

    companion object {
        fun fromRawValue(value: Int): PBFFmpegMediaStreamCategory =
            entries.firstOrNull { it.rawValue == value } ?: PBFFmpegMediaStreamCategoryOther

        fun fromWireName(name: String): PBFFmpegMediaStreamCategory = when (name) {
            "VIDEO" -> PBFFmpegMediaStreamCategoryVideo
            "AUDIO" -> PBFFmpegMediaStreamCategoryAudio
            "SUBTITLE" -> PBFFmpegMediaStreamCategorySubtitle
            else -> PBFFmpegMediaStreamCategoryOther
        }
    }
}

enum class PBFFmpegAudioCookieSource(val rawValue: Int) {
    PBFFmpegAudioCookieSourceUnavailable(0),
    PBFFmpegAudioCookieSourceExtradata(1),
    PBFFmpegAudioCookieSourceSynthesized(2),
    PBFFmpegAudioCookieSourceFilterOutput(3);

    companion object {
        fun fromRawValue(value: Int): PBFFmpegAudioCookieSource =
            entries.firstOrNull { it.rawValue == value } ?: PBFFmpegAudioCookieSourceUnavailable
    }
}

enum class PBFFmpegDemuxBufferMode(val rawValue: Int) {
    PBFFmpegDemuxBufferModeNone(0),
    PBFFmpegDemuxBufferModeAutomatic(1),
    PBFFmpegDemuxBufferModeBytes(2);

    companion object {
        fun fromRawValue(value: Int): PBFFmpegDemuxBufferMode =
            entries.firstOrNull { it.rawValue == value } ?: PBFFmpegDemuxBufferModeNone
    }
}

enum class PBSubtitleFrameResult(val rawValue: Int) {
    PBSubtitleFrameResultFrame(0),
    PBSubtitleFrameResultEmpty(1),
    PBSubtitleFrameResultUnchanged(2),
    PBSubtitleFrameResultError(-1);

    companion object {
        fun fromRawValue(value: Int): PBSubtitleFrameResult =
            entries.firstOrNull { it.rawValue == value } ?: PBSubtitleFrameResultError
    }
}

enum class PBSubtitleFrameKind(val rawValue: Int) {
    PBSubtitleFrameKindLibass(0),
    PBSubtitleFrameKindBitmap(1);

    companion object {
        fun fromRawValue(value: Int): PBSubtitleFrameKind? = entries.firstOrNull { it.rawValue == value }
    }
}

enum class PBBlurayAccessKind(val rawValue: Int) {
    PBBlurayAccessImage(1),
    PBBlurayAccessFiles(2);

    companion object {
        fun fromRawValue(value: Int): PBBlurayAccessKind? = entries.firstOrNull { it.rawValue == value }
    }
}

enum class PBBlurayStreamKind(val rawValue: Int) {
    PBBlurayStreamVideo(1),
    PBBlurayStreamAudio(2),
    PBBlurayStreamSubtitle(3);

    companion object {
        fun fromRawValue(value: Int): PBBlurayStreamKind? = entries.firstOrNull { it.rawValue == value }
    }
}
