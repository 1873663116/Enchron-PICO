package com.xiongzhipeng.enchron

enum class ContainerKind {
    BROWSE,
    PLAYER_WINDOW,
    IMMERSIVE_STAGE
}

enum class AppResidencyPhase {
    BROWSING,
    PLAYING_WINDOW,
    PAUSED_WINDOW,
    PLAYING_STAGE,
    PAUSED_STAGE,
    SUSPENDED_WINDOW,
    SUSPENDED_STAGE,
    CLOSING
}

enum class AppForegroundState {
    FOREGROUND,
    BACKGROUND_INTERACTIVE,
    SCREEN_OFF
}

enum class InternalTransitionKind {
    NONE,
    OPENING_PLAYER,
    ENTERING_STAGE,
    EXITING_STAGE_TO_PLAYER,
    CLOSING_TO_BROWSE
}

sealed interface ResidencyAction {
    data object OpenPlaybackWindow : ResidencyAction
    data object EnterImmersiveStage : ResidencyAction
    data object EnterImmersiveStageRetainingPlayer : ResidencyAction
    data object ExitImmersiveStageToPlayer : ResidencyAction
    data object ClosePlaybackToBrowse : ResidencyAction
    data object CloseEnvironmentPreview : ResidencyAction
    data class PlaybackSessionSynced(
        val hasActiveSession: Boolean,
        val isPlaying: Boolean
    ) : ResidencyAction
    data class ContainerStaged(val kind: ContainerKind) : ResidencyAction
    data class ContainerUnstagedOrStopped(
        val kind: ContainerKind,
        val isInteractive: Boolean
    ) : ResidencyAction
    data class ContainerDestroyed(
        val kind: ContainerKind,
        val isFinishing: Boolean
    ) : ResidencyAction
    data object ScreenOffLock : ResidencyAction
    data class ReturnToForeground(val isInteractive: Boolean = true) : ResidencyAction
    data class ColdOrphanContainerDetected(val kind: ContainerKind) : ResidencyAction
    data object CompleteInternalTransition : ResidencyAction
    data object CompleteClosingToBrowse : ResidencyAction
    data object FinishOrphanStubRecovery : ResidencyAction
}

sealed interface ResidencyEffect {
    data object MinimizeBrowseWindow : ResidencyEffect
    data object RestoreBrowseWindow : ResidencyEffect
    data object OpenPlayerWindow : ResidencyEffect
    data object RestoreOrOpenPlayerWindow : ResidencyEffect
    data object MinimizePlayerWindow : ResidencyEffect
    data object ClosePlayerWindow : ResidencyEffect
    data object OpenStage : ResidencyEffect
    data object CloseStage : ResidencyEffect
    data object PausePlaybackAndFlushProgress : ResidencyEffect
    data object StopPlaybackAndFlushProgress : ResidencyEffect
    data object FlushViewingProgress : ResidencyEffect
    data class FinishOrphanContainer(val kind: ContainerKind) : ResidencyEffect
}

data class PlayerWindowResidencySlice(
    val phase: AppResidencyPhase = AppResidencyPhase.BROWSING,
    val hasActiveSession: Boolean = false,
    val orphanPlayerLaunched: Boolean = false
)

data class StageResidencySlice(
    val hasActiveSession: Boolean = false,
    val environmentPreviewOpen: Boolean = false,
    val orphanPlayerLaunched: Boolean = false
)

data class AppResidencyState(
    val phase: AppResidencyPhase = AppResidencyPhase.BROWSING,
    val appForeground: AppForegroundState = AppForegroundState.FOREGROUND,
    val browseVisible: Boolean = true,
    val playerWindowAlive: Boolean = false,
    val stageAlive: Boolean = false,
    val environmentPreviewOpen: Boolean = false,
    val audioActive: Boolean = false,
    val internalTransition: InternalTransitionKind = InternalTransitionKind.NONE,
    val hasActiveSession: Boolean = false,
    val orphanPlayerLaunched: Boolean = false,
    val orphanBlockedCount: Int = 0
) {
    val shouldComposeBrowseShell: Boolean
        get() = browseVisible || phase == AppResidencyPhase.CLOSING

    fun toPlayerWindowResidencySlice(): PlayerWindowResidencySlice = PlayerWindowResidencySlice(
        phase = phase,
        hasActiveSession = hasActiveSession,
        orphanPlayerLaunched = orphanPlayerLaunched
    )

    fun toStageResidencySlice(): StageResidencySlice = StageResidencySlice(
        hasActiveSession = hasActiveSession,
        environmentPreviewOpen = environmentPreviewOpen,
        orphanPlayerLaunched = orphanPlayerLaunched
    )

    val activeContainerName: String
        get() = when (phase) {
            AppResidencyPhase.BROWSING ->
                if (environmentPreviewOpen) EnchronApplication.IMMERSIVE_STAGE_ID else "browse_window"
            AppResidencyPhase.PLAYING_WINDOW,
            AppResidencyPhase.PAUSED_WINDOW,
            AppResidencyPhase.SUSPENDED_WINDOW -> EnchronApplication.PLAYER_WINDOW_ID
            AppResidencyPhase.PLAYING_STAGE,
            AppResidencyPhase.PAUSED_STAGE,
            AppResidencyPhase.SUSPENDED_STAGE -> EnchronApplication.IMMERSIVE_STAGE_ID
            AppResidencyPhase.CLOSING -> "browse_window"
        }
}

object AppResidencyReducer {
    fun reduce(
        state: AppResidencyState,
        action: ResidencyAction
    ): Pair<AppResidencyState, List<ResidencyEffect>> {
        if (state.orphanPlayerLaunched && action !is ResidencyAction.FinishOrphanStubRecovery) {
            return state to emptyList()
        }
        return when (action) {
            ResidencyAction.OpenPlaybackWindow -> reduceOpenPlaybackWindow(state)
            ResidencyAction.EnterImmersiveStage -> reduceEnterImmersiveStage(state, retainPlayerWindow = false)
            ResidencyAction.EnterImmersiveStageRetainingPlayer -> reduceEnterImmersiveStage(state, retainPlayerWindow = true)
            ResidencyAction.ExitImmersiveStageToPlayer -> reduceExitImmersiveStageToPlayer(state)
            ResidencyAction.ClosePlaybackToBrowse -> reduceClosePlaybackToBrowse(state)
            ResidencyAction.CloseEnvironmentPreview -> reduceCloseEnvironmentPreview(state)
            is ResidencyAction.PlaybackSessionSynced -> reducePlaybackSessionSynced(state, action)
            is ResidencyAction.ContainerStaged -> reduceContainerStaged(state, action)
            is ResidencyAction.ContainerUnstagedOrStopped -> reduceContainerUnstagedOrStopped(state, action)
            is ResidencyAction.ContainerDestroyed -> reduceContainerDestroyed(state, action)
            ResidencyAction.ScreenOffLock -> reduceScreenOffLock(state)
            is ResidencyAction.ReturnToForeground -> reduceReturnToForeground(state, action)
            is ResidencyAction.ColdOrphanContainerDetected -> reduceColdOrphanDetected(state, action)
            ResidencyAction.CompleteInternalTransition -> reduceCompleteInternalTransition(state)
            ResidencyAction.CompleteClosingToBrowse -> reduceCompleteClosingToBrowse(state)
            ResidencyAction.FinishOrphanStubRecovery -> reduceFinishOrphanStubRecovery(state)
        }
    }

    private fun reduceOpenPlaybackWindow(
        state: AppResidencyState
    ): Pair<AppResidencyState, List<ResidencyEffect>> {
        if (state.appForeground != AppForegroundState.FOREGROUND) {
            return state to emptyList()
        }
        if (state.phase == AppResidencyPhase.PLAYING_WINDOW || state.phase == AppResidencyPhase.PAUSED_WINDOW) {
            val next = state.copy(
                browseVisible = false,
                playerWindowAlive = true,
                stageAlive = false,
                environmentPreviewOpen = false,
                hasActiveSession = true
            )
            return next to listOf(
                ResidencyEffect.OpenPlayerWindow,
                ResidencyEffect.MinimizeBrowseWindow
            )
        }
        val effects = buildList {
            if (state.stageAlive || state.environmentPreviewOpen) {
                add(ResidencyEffect.CloseStage)
            }
            add(ResidencyEffect.OpenPlayerWindow)
            add(ResidencyEffect.MinimizeBrowseWindow)
        }
        val next = state.copy(
            phase = AppResidencyPhase.PLAYING_WINDOW,
            browseVisible = false,
            playerWindowAlive = true,
            stageAlive = false,
            environmentPreviewOpen = false,
            audioActive = true,
            hasActiveSession = true,
            internalTransition = InternalTransitionKind.OPENING_PLAYER
        )
        return next to effects
    }

    private fun reduceEnterImmersiveStage(
        state: AppResidencyState,
        retainPlayerWindow: Boolean = false
    ): Pair<AppResidencyState, List<ResidencyEffect>> {
        if (state.appForeground != AppForegroundState.FOREGROUND) {
            return state to emptyList()
        }
        return when (state.phase) {
            AppResidencyPhase.BROWSING -> {
                if (!state.hasActiveSession) {
                    val next = state.copy(
                        stageAlive = true,
                        environmentPreviewOpen = true,
                        browseVisible = true,
                        playerWindowAlive = false,
                        audioActive = false
                    )
                    next to listOf(ResidencyEffect.OpenStage)
                } else {
                    val next = state.copy(
                        phase = AppResidencyPhase.PLAYING_STAGE,
                        browseVisible = false,
                        playerWindowAlive = if (retainPlayerWindow) state.playerWindowAlive else false,
                        stageAlive = true,
                        environmentPreviewOpen = false,
                        audioActive = true,
                        internalTransition = InternalTransitionKind.ENTERING_STAGE
                    )
                    next to listOf(
                        ResidencyEffect.OpenStage,
                        ResidencyEffect.MinimizeBrowseWindow
                    )
                }
            }
            AppResidencyPhase.PLAYING_WINDOW,
            AppResidencyPhase.PAUSED_WINDOW -> {
                val targetPhase = if (state.phase == AppResidencyPhase.PLAYING_WINDOW) {
                    AppResidencyPhase.PLAYING_STAGE
                } else {
                    AppResidencyPhase.PAUSED_STAGE
                }
                val next = state.copy(
                    phase = targetPhase,
                    browseVisible = false,
                    playerWindowAlive = retainPlayerWindow,
                    stageAlive = true,
                    environmentPreviewOpen = false,
                    internalTransition = InternalTransitionKind.ENTERING_STAGE
                )
                val effects = buildList {
                    add(ResidencyEffect.OpenStage)
                    if (!retainPlayerWindow) {
                        add(ResidencyEffect.MinimizePlayerWindow)
                    }
                    add(ResidencyEffect.MinimizeBrowseWindow)
                }
                next to effects
            }
            AppResidencyPhase.PLAYING_STAGE,
            AppResidencyPhase.PAUSED_STAGE -> {
                state.copy(
                    browseVisible = false,
                    stageAlive = true,
                    playerWindowAlive = if (retainPlayerWindow) state.playerWindowAlive else false
                ) to listOf(
                    ResidencyEffect.OpenStage,
                    ResidencyEffect.MinimizeBrowseWindow
                )
            }
            else -> state to emptyList()
        }
    }

    private fun reduceExitImmersiveStageToPlayer(
        state: AppResidencyState
    ): Pair<AppResidencyState, List<ResidencyEffect>> {
        if (state.phase == AppResidencyPhase.BROWSING) {
            return reduceCloseEnvironmentPreview(state)
        }
        if (state.phase != AppResidencyPhase.PLAYING_STAGE && state.phase != AppResidencyPhase.PAUSED_STAGE) {
            return state to emptyList()
        }
        val targetPhase = if (state.phase == AppResidencyPhase.PLAYING_STAGE) {
            AppResidencyPhase.PLAYING_WINDOW
        } else {
            AppResidencyPhase.PAUSED_WINDOW
        }
        val next = state.copy(
            phase = targetPhase,
            stageAlive = false,
            environmentPreviewOpen = false,
            playerWindowAlive = true,
            browseVisible = false,
            internalTransition = InternalTransitionKind.EXITING_STAGE_TO_PLAYER
        )
        return next to listOf(
            ResidencyEffect.CloseStage,
            ResidencyEffect.RestoreOrOpenPlayerWindow
        )
    }

    private fun reduceCloseEnvironmentPreview(
        state: AppResidencyState
    ): Pair<AppResidencyState, List<ResidencyEffect>> {
        if (state.phase != AppResidencyPhase.BROWSING || (!state.environmentPreviewOpen && !state.stageAlive)) {
            return state to emptyList()
        }
        val next = state.copy(
            stageAlive = false,
            environmentPreviewOpen = false,
            browseVisible = true,
            audioActive = false
        )
        return next to listOf(ResidencyEffect.CloseStage)
    }

    private fun reduceClosePlaybackToBrowse(
        state: AppResidencyState
    ): Pair<AppResidencyState, List<ResidencyEffect>> {
        if (state.phase == AppResidencyPhase.BROWSING) {
            val effects = if (state.environmentPreviewOpen || state.stageAlive) {
                listOf(ResidencyEffect.CloseStage)
            } else {
                emptyList()
            }
            val next = state.copy(
                browseVisible = true,
                stageAlive = false,
                environmentPreviewOpen = false,
                playerWindowAlive = false,
                audioActive = false,
                hasActiveSession = false,
                internalTransition = InternalTransitionKind.NONE
            )
            return next to effects
        }
        if (state.phase == AppResidencyPhase.CLOSING) {
            return state to listOf(ResidencyEffect.RestoreBrowseWindow)
        }
        val effects = buildList {
            add(ResidencyEffect.StopPlaybackAndFlushProgress)
            if (state.stageAlive || state.phase == AppResidencyPhase.PLAYING_STAGE ||
                state.phase == AppResidencyPhase.PAUSED_STAGE || state.phase == AppResidencyPhase.SUSPENDED_STAGE
            ) {
                add(ResidencyEffect.CloseStage)
            }
            if (state.playerWindowAlive || state.phase == AppResidencyPhase.PLAYING_WINDOW ||
                state.phase == AppResidencyPhase.PAUSED_WINDOW || state.phase == AppResidencyPhase.SUSPENDED_WINDOW
            ) {
                add(ResidencyEffect.ClosePlayerWindow)
            }
            add(ResidencyEffect.RestoreBrowseWindow)
        }
        val next = state.copy(
            phase = AppResidencyPhase.CLOSING,
            browseVisible = false,
            playerWindowAlive = false,
            stageAlive = false,
            environmentPreviewOpen = false,
            audioActive = false,
            hasActiveSession = false,
            internalTransition = InternalTransitionKind.CLOSING_TO_BROWSE
        )
        return next to effects
    }

    private fun reducePlaybackSessionSynced(
        state: AppResidencyState,
        action: ResidencyAction.PlaybackSessionSynced
    ): Pair<AppResidencyState, List<ResidencyEffect>> {
        if (!action.hasActiveSession) {
            val pausedPhase = when (state.phase) {
                AppResidencyPhase.PLAYING_WINDOW -> AppResidencyPhase.PAUSED_WINDOW
                AppResidencyPhase.PLAYING_STAGE -> AppResidencyPhase.PAUSED_STAGE
                else -> state.phase
            }
            return state.copy(
                phase = pausedPhase,
                hasActiveSession = false,
                audioActive = false
            ) to emptyList()
        }
        if (state.appForeground != AppForegroundState.FOREGROUND) {
            val effects = if (action.isPlaying) {
                listOf(ResidencyEffect.PausePlaybackAndFlushProgress)
            } else {
                emptyList()
            }
            return state.copy(
                hasActiveSession = true,
                audioActive = false
            ) to effects
        }
        return when (state.phase) {
            AppResidencyPhase.PLAYING_WINDOW -> {
                if (!action.isPlaying) {
                    state.copy(
                        phase = AppResidencyPhase.PAUSED_WINDOW,
                        hasActiveSession = true,
                        audioActive = false
                    ) to emptyList()
                } else {
                    state.copy(hasActiveSession = true, audioActive = state.playerWindowAlive) to emptyList()
                }
            }
            AppResidencyPhase.PAUSED_WINDOW -> {
                if (action.isPlaying && state.playerWindowAlive) {
                    state.copy(
                        phase = AppResidencyPhase.PLAYING_WINDOW,
                        hasActiveSession = true,
                        audioActive = true
                    ) to emptyList()
                } else {
                    state.copy(hasActiveSession = true, audioActive = false) to emptyList()
                }
            }
            AppResidencyPhase.PLAYING_STAGE -> {
                if (!action.isPlaying) {
                    state.copy(
                        phase = AppResidencyPhase.PAUSED_STAGE,
                        hasActiveSession = true,
                        audioActive = false
                    ) to emptyList()
                } else {
                    state.copy(hasActiveSession = true, audioActive = state.stageAlive) to emptyList()
                }
            }
            AppResidencyPhase.PAUSED_STAGE -> {
                if (action.isPlaying && state.stageAlive) {
                    state.copy(
                        phase = AppResidencyPhase.PLAYING_STAGE,
                        hasActiveSession = true,
                        audioActive = true
                    ) to emptyList()
                } else {
                    state.copy(hasActiveSession = true, audioActive = false) to emptyList()
                }
            }
            else -> state.copy(hasActiveSession = true, audioActive = false) to emptyList()
        }
    }

    private fun reduceContainerStaged(
        state: AppResidencyState,
        action: ResidencyAction.ContainerStaged
    ): Pair<AppResidencyState, List<ResidencyEffect>> {
        return when (action.kind) {
            ContainerKind.BROWSE -> {
                when (state.phase) {
                    AppResidencyPhase.CLOSING -> {
                        state.copy(
                            phase = AppResidencyPhase.BROWSING,
                            appForeground = AppForegroundState.FOREGROUND,
                            browseVisible = true,
                            playerWindowAlive = false,
                            stageAlive = false,
                            environmentPreviewOpen = false,
                            audioActive = false,
                            internalTransition = InternalTransitionKind.NONE
                        ) to emptyList()
                    }
                    AppResidencyPhase.BROWSING -> {
                        state.copy(
                            appForeground = AppForegroundState.FOREGROUND,
                            browseVisible = true
                        ) to emptyList()
                    }
                    AppResidencyPhase.SUSPENDED_WINDOW -> {
                        if (state.playerWindowAlive) {
                            state.copy(
                                phase = AppResidencyPhase.PAUSED_WINDOW,
                                appForeground = AppForegroundState.FOREGROUND,
                                browseVisible = false,
                                audioActive = false
                            ) to listOf(
                                ResidencyEffect.MinimizeBrowseWindow,
                                ResidencyEffect.RestoreOrOpenPlayerWindow
                            )
                        } else {
                            reduceClosePlaybackToBrowse(state)
                        }
                    }
                    AppResidencyPhase.SUSPENDED_STAGE -> {
                        if (state.stageAlive) {
                            state.copy(
                                phase = AppResidencyPhase.PAUSED_STAGE,
                                appForeground = AppForegroundState.FOREGROUND,
                                browseVisible = false,
                                audioActive = false
                            ) to listOf(
                                ResidencyEffect.MinimizeBrowseWindow,
                                ResidencyEffect.OpenStage
                            )
                        } else {
                            state.copy(
                                phase = AppResidencyPhase.PAUSED_WINDOW,
                                appForeground = AppForegroundState.FOREGROUND,
                                browseVisible = false,
                                playerWindowAlive = true,
                                stageAlive = false,
                                audioActive = false
                            ) to listOf(
                                ResidencyEffect.MinimizeBrowseWindow,
                                ResidencyEffect.RestoreOrOpenPlayerWindow
                            )
                        }
                    }
                    AppResidencyPhase.PLAYING_WINDOW,
                    AppResidencyPhase.PAUSED_WINDOW -> {
                        if (state.internalTransition == InternalTransitionKind.NONE) {
                            state.copy(browseVisible = false) to listOf(
                                ResidencyEffect.MinimizeBrowseWindow,
                                ResidencyEffect.RestoreOrOpenPlayerWindow
                            )
                        } else {
                            state to emptyList()
                        }
                    }
                    AppResidencyPhase.PLAYING_STAGE,
                    AppResidencyPhase.PAUSED_STAGE -> {
                        if (state.internalTransition == InternalTransitionKind.NONE) {
                            state.copy(browseVisible = false) to listOf(ResidencyEffect.MinimizeBrowseWindow)
                        } else {
                            state to emptyList()
                        }
                    }
                }
            }
            ContainerKind.PLAYER_WINDOW -> {
                if (state.phase == AppResidencyPhase.BROWSING && !state.hasActiveSession) {
                    return reduceColdOrphanDetected(state, ResidencyAction.ColdOrphanContainerDetected(ContainerKind.PLAYER_WINDOW))
                }
                when (state.phase) {
                    AppResidencyPhase.PLAYING_WINDOW,
                    AppResidencyPhase.PAUSED_WINDOW -> {
                        val nextTransition = if (
                            state.internalTransition == InternalTransitionKind.OPENING_PLAYER ||
                            state.internalTransition == InternalTransitionKind.EXITING_STAGE_TO_PLAYER
                        ) {
                            InternalTransitionKind.NONE
                        } else {
                            state.internalTransition
                        }
                        state.copy(
                            appForeground = AppForegroundState.FOREGROUND,
                            browseVisible = false,
                            playerWindowAlive = true,
                            internalTransition = nextTransition
                        ) to emptyList()
                    }
                    AppResidencyPhase.SUSPENDED_WINDOW -> {
                        state.copy(
                            phase = AppResidencyPhase.PAUSED_WINDOW,
                            appForeground = AppForegroundState.FOREGROUND,
                            browseVisible = false,
                            playerWindowAlive = true,
                            audioActive = false
                        ) to emptyList()
                    }
                    else -> state to emptyList()
                }
            }
            ContainerKind.IMMERSIVE_STAGE -> {
                if (state.phase == AppResidencyPhase.BROWSING && !state.hasActiveSession && !state.environmentPreviewOpen) {
                    return reduceColdOrphanDetected(state, ResidencyAction.ColdOrphanContainerDetected(ContainerKind.IMMERSIVE_STAGE))
                }
                when (state.phase) {
                    AppResidencyPhase.PLAYING_STAGE,
                    AppResidencyPhase.PAUSED_STAGE -> {
                        val nextTransition = if (state.internalTransition == InternalTransitionKind.ENTERING_STAGE) {
                            InternalTransitionKind.NONE
                        } else {
                            state.internalTransition
                        }
                        state.copy(
                            appForeground = AppForegroundState.FOREGROUND,
                            browseVisible = false,
                            stageAlive = true,
                            internalTransition = nextTransition
                        ) to emptyList()
                    }
                    AppResidencyPhase.SUSPENDED_STAGE -> {
                        state.copy(
                            phase = AppResidencyPhase.PAUSED_STAGE,
                            appForeground = AppForegroundState.FOREGROUND,
                            browseVisible = false,
                            stageAlive = true,
                            audioActive = false
                        ) to emptyList()
                    }
                    AppResidencyPhase.BROWSING -> {
                        if (state.environmentPreviewOpen) {
                            state.copy(stageAlive = true) to emptyList()
                        } else {
                            state to emptyList()
                        }
                    }
                    else -> state to emptyList()
                }
            }
        }
    }

    private fun reduceContainerUnstagedOrStopped(
        state: AppResidencyState,
        action: ResidencyAction.ContainerUnstagedOrStopped
    ): Pair<AppResidencyState, List<ResidencyEffect>> {
        if (!action.isInteractive) {
            return when {
                action.kind == ContainerKind.BROWSE &&
                    state.phase == AppResidencyPhase.BROWSING -> reduceScreenOffLock(state)
                action.kind == ContainerKind.PLAYER_WINDOW &&
                    (state.phase == AppResidencyPhase.PLAYING_WINDOW || state.phase == AppResidencyPhase.PAUSED_WINDOW) -> reduceScreenOffLock(state)
                action.kind == ContainerKind.IMMERSIVE_STAGE &&
                    (state.phase == AppResidencyPhase.PLAYING_STAGE || state.phase == AppResidencyPhase.PAUSED_STAGE ||
                        (state.phase == AppResidencyPhase.BROWSING && state.environmentPreviewOpen)) -> reduceScreenOffLock(state)
                else -> state to emptyList()
            }
        }

        return when (action.kind) {
            ContainerKind.PLAYER_WINDOW -> {
                if (state.internalTransition != InternalTransitionKind.NONE) {
                    return state to emptyList()
                }
                if (state.phase == AppResidencyPhase.PLAYING_WINDOW ||
                    state.phase == AppResidencyPhase.PAUSED_WINDOW ||
                    state.phase == AppResidencyPhase.SUSPENDED_WINDOW
                ) {
                    val next = state.copy(
                        phase = AppResidencyPhase.SUSPENDED_WINDOW,
                        appForeground = AppForegroundState.BACKGROUND_INTERACTIVE,
                        audioActive = false,
                        internalTransition = InternalTransitionKind.NONE
                    )
                    next to listOf(ResidencyEffect.PausePlaybackAndFlushProgress)
                } else {
                    state to emptyList()
                }
            }
            ContainerKind.IMMERSIVE_STAGE -> {
                if (state.internalTransition != InternalTransitionKind.NONE) {
                    return state to emptyList()
                }
                when (state.phase) {
                    AppResidencyPhase.PLAYING_STAGE,
                    AppResidencyPhase.PAUSED_STAGE -> {
                        val next = state.copy(
                            phase = AppResidencyPhase.CLOSING,
                            appForeground = AppForegroundState.BACKGROUND_INTERACTIVE,
                            audioActive = false,
                            stageAlive = false,
                            environmentPreviewOpen = false,
                            playerWindowAlive = false,
                            hasActiveSession = false,
                            internalTransition = InternalTransitionKind.CLOSING_TO_BROWSE
                        )
                        val effects = buildList {
                            add(ResidencyEffect.StopPlaybackAndFlushProgress)
                            add(ResidencyEffect.CloseStage)
                            if (state.playerWindowAlive) {
                                add(ResidencyEffect.ClosePlayerWindow)
                            }
                            add(ResidencyEffect.RestoreBrowseWindow)
                        }
                        next to effects
                    }
                    AppResidencyPhase.BROWSING -> {
                        if (state.environmentPreviewOpen || state.stageAlive) {
                            val next = state.copy(
                                appForeground = AppForegroundState.BACKGROUND_INTERACTIVE,
                                stageAlive = false,
                                environmentPreviewOpen = false,
                                audioActive = false
                            )
                            next to listOf(ResidencyEffect.CloseStage)
                        } else {
                            state to emptyList()
                        }
                    }
                    else -> state to emptyList()
                }
            }
            ContainerKind.BROWSE -> {
                if (state.phase != AppResidencyPhase.BROWSING ||
                    state.internalTransition == InternalTransitionKind.OPENING_PLAYER
                ) {
                    return state to emptyList()
                }
                val effects = if (state.stageAlive || state.environmentPreviewOpen) {
                    listOf(ResidencyEffect.CloseStage)
                } else {
                    emptyList()
                }
                val next = state.copy(
                    appForeground = AppForegroundState.BACKGROUND_INTERACTIVE,
                    stageAlive = false,
                    environmentPreviewOpen = false,
                    audioActive = false
                )
                next to effects
            }
        }
    }

    private fun reduceContainerDestroyed(
        state: AppResidencyState,
        action: ResidencyAction.ContainerDestroyed
    ): Pair<AppResidencyState, List<ResidencyEffect>> {
        return when (action.kind) {
            ContainerKind.PLAYER_WINDOW -> {
                if (state.internalTransition != InternalTransitionKind.NONE) {
                    return state to emptyList()
                }
                if (state.phase == AppResidencyPhase.PLAYING_WINDOW ||
                    state.phase == AppResidencyPhase.PAUSED_WINDOW ||
                    state.phase == AppResidencyPhase.SUSPENDED_WINDOW
                ) {
                    if (action.isFinishing) {
                        val nextForeground = if (state.appForeground == AppForegroundState.SCREEN_OFF) {
                            AppForegroundState.SCREEN_OFF
                        } else {
                            AppForegroundState.BACKGROUND_INTERACTIVE
                        }
                        val next = state.copy(
                            phase = AppResidencyPhase.BROWSING,
                            appForeground = nextForeground,
                            browseVisible = false,
                            playerWindowAlive = false,
                            stageAlive = false,
                            environmentPreviewOpen = false,
                            audioActive = false,
                            hasActiveSession = false,
                            internalTransition = InternalTransitionKind.NONE
                        )
                        next to listOf(ResidencyEffect.StopPlaybackAndFlushProgress)
                    } else {
                        val next = state.copy(
                            playerWindowAlive = false,
                            audioActive = false
                        )
                        next to listOf(ResidencyEffect.PausePlaybackAndFlushProgress)
                    }
                } else if ((state.phase == AppResidencyPhase.PLAYING_STAGE ||
                        state.phase == AppResidencyPhase.PAUSED_STAGE) &&
                    state.playerWindowAlive &&
                    action.isFinishing
                ) {
                    val next = state.copy(
                        phase = AppResidencyPhase.CLOSING,
                        stageAlive = false,
                        environmentPreviewOpen = false,
                        playerWindowAlive = false,
                        audioActive = false,
                        hasActiveSession = false,
                        internalTransition = InternalTransitionKind.CLOSING_TO_BROWSE
                    )
                    next to listOf(
                        ResidencyEffect.StopPlaybackAndFlushProgress,
                        ResidencyEffect.CloseStage,
                        ResidencyEffect.RestoreBrowseWindow
                    )
                } else {
                    state to emptyList()
                }
            }
            ContainerKind.IMMERSIVE_STAGE -> {
                if (state.internalTransition != InternalTransitionKind.NONE) {
                    return state to emptyList()
                }
                when {
                    state.phase == AppResidencyPhase.SUSPENDED_STAGE ||
                        ((state.phase == AppResidencyPhase.PLAYING_STAGE || state.phase == AppResidencyPhase.PAUSED_STAGE) &&
                            state.appForeground != AppForegroundState.FOREGROUND) -> {
                        state.copy(
                            stageAlive = false,
                            environmentPreviewOpen = false,
                            audioActive = false
                        ) to emptyList()
                    }
                    (state.phase == AppResidencyPhase.PLAYING_STAGE || state.phase == AppResidencyPhase.PAUSED_STAGE) &&
                        action.isFinishing -> {
                        val next = state.copy(
                            phase = AppResidencyPhase.CLOSING,
                            stageAlive = false,
                            environmentPreviewOpen = false,
                            playerWindowAlive = false,
                            audioActive = false,
                            hasActiveSession = false,
                            internalTransition = InternalTransitionKind.CLOSING_TO_BROWSE
                        )
                        val effects = buildList {
                            add(ResidencyEffect.StopPlaybackAndFlushProgress)
                            if (state.playerWindowAlive) {
                                add(ResidencyEffect.ClosePlayerWindow)
                            }
                            add(ResidencyEffect.RestoreBrowseWindow)
                        }
                        next to effects
                    }
                    state.phase == AppResidencyPhase.BROWSING && (state.environmentPreviewOpen || state.stageAlive) -> {
                        state.copy(
                            stageAlive = false,
                            environmentPreviewOpen = false
                        ) to emptyList()
                    }
                    else -> state to emptyList()
                }
            }
            ContainerKind.BROWSE -> state to emptyList()
        }
    }

    private fun reduceScreenOffLock(
        state: AppResidencyState
    ): Pair<AppResidencyState, List<ResidencyEffect>> {
        val nextPhase = when (state.phase) {
            AppResidencyPhase.PLAYING_WINDOW,
            AppResidencyPhase.PAUSED_WINDOW -> AppResidencyPhase.SUSPENDED_WINDOW
            AppResidencyPhase.PLAYING_STAGE,
            AppResidencyPhase.PAUSED_STAGE -> AppResidencyPhase.SUSPENDED_STAGE
            else -> state.phase
        }
        val nextTransition = if (state.internalTransition == InternalTransitionKind.CLOSING_TO_BROWSE) {
            InternalTransitionKind.CLOSING_TO_BROWSE
        } else {
            InternalTransitionKind.NONE
        }
        val shouldPauseAndFlush = state.phase in setOf(
            AppResidencyPhase.PLAYING_WINDOW,
            AppResidencyPhase.PAUSED_WINDOW,
            AppResidencyPhase.PLAYING_STAGE,
            AppResidencyPhase.PAUSED_STAGE,
            AppResidencyPhase.SUSPENDED_WINDOW,
            AppResidencyPhase.SUSPENDED_STAGE
        )
        val effects = if (shouldPauseAndFlush) {
            listOf(ResidencyEffect.PausePlaybackAndFlushProgress)
        } else {
            emptyList()
        }
        val next = state.copy(
            phase = nextPhase,
            appForeground = AppForegroundState.SCREEN_OFF,
            audioActive = false,
            internalTransition = nextTransition
        )
        return next to effects
    }

    private fun reduceReturnToForeground(
        state: AppResidencyState,
        action: ResidencyAction.ReturnToForeground
    ): Pair<AppResidencyState, List<ResidencyEffect>> {
        if (!action.isInteractive) {
            return state to emptyList()
        }
        if (state.appForeground == AppForegroundState.FOREGROUND) {
            return state to emptyList()
        }
        return when (state.phase) {
            AppResidencyPhase.SUSPENDED_WINDOW -> {
                if (state.playerWindowAlive) {
                    state.copy(
                        phase = AppResidencyPhase.PAUSED_WINDOW,
                        appForeground = AppForegroundState.FOREGROUND,
                        browseVisible = false,
                        audioActive = false
                    ) to emptyList()
                } else {
                    state.copy(
                        phase = AppResidencyPhase.CLOSING,
                        appForeground = AppForegroundState.FOREGROUND,
                        browseVisible = false,
                        hasActiveSession = false,
                        audioActive = false,
                        internalTransition = InternalTransitionKind.CLOSING_TO_BROWSE
                    ) to listOf(
                        ResidencyEffect.StopPlaybackAndFlushProgress,
                        ResidencyEffect.RestoreBrowseWindow
                    )
                }
            }
            AppResidencyPhase.SUSPENDED_STAGE -> {
                if (state.stageAlive) {
                    state.copy(
                        phase = AppResidencyPhase.PAUSED_STAGE,
                        appForeground = AppForegroundState.FOREGROUND,
                        browseVisible = false,
                        audioActive = false
                    ) to emptyList()
                } else {
                    state.copy(
                        phase = AppResidencyPhase.PAUSED_WINDOW,
                        appForeground = AppForegroundState.FOREGROUND,
                        browseVisible = false,
                        playerWindowAlive = true,
                        stageAlive = false,
                        audioActive = false
                    ) to listOf(ResidencyEffect.RestoreOrOpenPlayerWindow)
                }
            }
            AppResidencyPhase.CLOSING -> {
                state.copy(
                    appForeground = AppForegroundState.FOREGROUND,
                    audioActive = false
                ) to listOf(ResidencyEffect.RestoreBrowseWindow)
            }
            AppResidencyPhase.BROWSING -> {
                state.copy(
                    appForeground = AppForegroundState.FOREGROUND,
                    browseVisible = true,
                    audioActive = false
                ) to emptyList()
            }
            else -> {
                state.copy(
                    appForeground = AppForegroundState.FOREGROUND,
                    audioActive = false
                ) to emptyList()
            }
        }
    }

    private fun reduceColdOrphanDetected(
        state: AppResidencyState,
        action: ResidencyAction.ColdOrphanContainerDetected
    ): Pair<AppResidencyState, List<ResidencyEffect>> {
        val isOrphan = state.phase == AppResidencyPhase.BROWSING &&
            !state.hasActiveSession &&
            (action.kind == ContainerKind.PLAYER_WINDOW ||
                (action.kind == ContainerKind.IMMERSIVE_STAGE && !state.environmentPreviewOpen))
        if (!isOrphan) {
            return state to emptyList()
        }
        val next = state.copy(
            phase = AppResidencyPhase.BROWSING,
            appForeground = AppForegroundState.FOREGROUND,
            browseVisible = false,
            playerWindowAlive = false,
            stageAlive = false,
            environmentPreviewOpen = false,
            audioActive = false,
            internalTransition = InternalTransitionKind.NONE,
            orphanPlayerLaunched = true,
            orphanBlockedCount = state.orphanBlockedCount + 1
        )
        return next to listOf(
            ResidencyEffect.StopPlaybackAndFlushProgress,
            ResidencyEffect.FinishOrphanContainer(action.kind),
            ResidencyEffect.RestoreBrowseWindow
        )
    }

    private fun reduceCompleteInternalTransition(
        state: AppResidencyState
    ): Pair<AppResidencyState, List<ResidencyEffect>> {
        if (state.internalTransition == InternalTransitionKind.OPENING_PLAYER ||
            state.internalTransition == InternalTransitionKind.ENTERING_STAGE ||
            state.internalTransition == InternalTransitionKind.EXITING_STAGE_TO_PLAYER
        ) {
            return state.copy(internalTransition = InternalTransitionKind.NONE) to emptyList()
        }
        return state to emptyList()
    }

    private fun reduceCompleteClosingToBrowse(
        state: AppResidencyState
    ): Pair<AppResidencyState, List<ResidencyEffect>> {
        if (state.phase != AppResidencyPhase.CLOSING && state.internalTransition != InternalTransitionKind.CLOSING_TO_BROWSE) {
            return state to emptyList()
        }
        val next = state.copy(
            phase = AppResidencyPhase.BROWSING,
            browseVisible = true,
            playerWindowAlive = false,
            stageAlive = false,
            environmentPreviewOpen = false,
            audioActive = false,
            hasActiveSession = false,
            internalTransition = InternalTransitionKind.NONE
        )
        return next to emptyList()
    }

    private fun reduceFinishOrphanStubRecovery(
        state: AppResidencyState
    ): Pair<AppResidencyState, List<ResidencyEffect>> {
        if (!state.orphanPlayerLaunched) {
            return state to emptyList()
        }
        val next = state.copy(
            phase = AppResidencyPhase.BROWSING,
            browseVisible = true,
            playerWindowAlive = false,
            stageAlive = false,
            environmentPreviewOpen = false,
            audioActive = false,
            internalTransition = InternalTransitionKind.NONE,
            orphanPlayerLaunched = false
        )
        return next to emptyList()
    }
}
