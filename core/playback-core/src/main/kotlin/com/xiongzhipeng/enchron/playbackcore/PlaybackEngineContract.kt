package com.xiongzhipeng.enchron.playbackcore

enum class SubtitleTrackOutcome {
    NOT_SELECTED,
    SELECTED,
    PRODUCING,
    PRODUCED_NOTHING,
    UNSUPPORTED,
    RETIRED
}

enum class PlaybackPipelineStatus {
    IDLE,
    PREPARING,
    RUNNING,
    PAUSED,
    STARVED,
    FLUSHING,
    STOPPED,
    FAILED
}

data class PlaybackPipelineSnapshot(
    val epoch: Long,
    val status: PlaybackPipelineStatus,
    val audioClockUs: Long,
    val displayedPtsUs: Long,
    val subtitleOutcome: SubtitleTrackOutcome
)
