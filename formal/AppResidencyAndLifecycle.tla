-------------------- MODULE AppResidencyAndLifecycle --------------------
EXTENDS Naturals, FiniteSets

Residencies == {
  "browsing",
  "playing_window",
  "paused_window",
  "playing_stage",
  "paused_stage",
  "suspended_window",
  "suspended_stage",
  "closing"
}

ForegroundStates == {
  "foreground",
  "background_interactive",
  "screen_off"
}

InternalTransitions == {
  "none",
  "opening_player",
  "entering_stage",
  "exiting_stage_to_player",
  "closing_to_browse"
}

VARIABLES
  residency,
  appForeground,
  browseVisible,
  playerWindowAlive,
  stageAlive,
  audioActive,
  internalTransition,
  processLive,
  orphanPlayerLaunched

vars == <<
  residency,
  appForeground,
  browseVisible,
  playerWindowAlive,
  stageAlive,
  audioActive,
  internalTransition,
  processLive,
  orphanPlayerLaunched
>>

PlaybackActiveResidency(r) == r # "browsing"

Init ==
  /\ residency = "browsing"
  /\ appForeground = "foreground"
  /\ browseVisible = TRUE
  /\ playerWindowAlive = FALSE
  /\ stageAlive = FALSE
  /\ audioActive = FALSE
  /\ internalTransition = "none"
  /\ processLive = TRUE
  /\ orphanPlayerLaunched = FALSE

EnterEnvironmentPreview ==
  /\ processLive
  /\ ~orphanPlayerLaunched
  /\ appForeground = "foreground"
  /\ residency = "browsing"
  /\ internalTransition = "none"
  /\ ~stageAlive
  /\ stageAlive' = TRUE
  /\ UNCHANGED <<residency, appForeground, browseVisible, playerWindowAlive, audioActive, internalTransition, processLive, orphanPlayerLaunched>>

ExitEnvironmentPreview ==
  /\ processLive
  /\ ~orphanPlayerLaunched
  /\ residency = "browsing"
  /\ stageAlive
  /\ stageAlive' = FALSE
  /\ UNCHANGED <<residency, appForeground, browseVisible, playerWindowAlive, audioActive, internalTransition, processLive, orphanPlayerLaunched>>

OpenPlaybackWindow ==
  /\ processLive
  /\ ~orphanPlayerLaunched
  /\ appForeground = "foreground"
  /\ residency = "browsing"
  /\ internalTransition = "none"
  /\ residency' = "playing_window"
  /\ browseVisible' = FALSE
  /\ playerWindowAlive' = TRUE
  /\ stageAlive' = FALSE
  /\ audioActive' = TRUE
  /\ internalTransition' = "opening_player"
  /\ UNCHANGED <<appForeground, processLive, orphanPlayerLaunched>>

CompleteInternalTransition ==
  /\ processLive
  /\ ~orphanPlayerLaunched
  /\ internalTransition \in {"opening_player", "entering_stage", "exiting_stage_to_player"}
  /\ internalTransition' = "none"
  /\ UNCHANGED <<residency, appForeground, browseVisible, playerWindowAlive, stageAlive, audioActive, processLive, orphanPlayerLaunched>>

UserPause ==
  /\ processLive
  /\ ~orphanPlayerLaunched
  /\ appForeground = "foreground"
  /\ internalTransition = "none"
  /\ \/ /\ residency = "playing_window"
        /\ residency' = "paused_window"
     \/ /\ residency = "playing_stage"
        /\ residency' = "paused_stage"
  /\ audioActive' = FALSE
  /\ UNCHANGED <<appForeground, browseVisible, playerWindowAlive, stageAlive, internalTransition, processLive, orphanPlayerLaunched>>

UserResume ==
  /\ processLive
  /\ ~orphanPlayerLaunched
  /\ appForeground = "foreground"
  /\ internalTransition = "none"
  /\ \/ /\ residency = "paused_window"
        /\ playerWindowAlive
        /\ residency' = "playing_window"
     \/ /\ residency = "paused_stage"
        /\ stageAlive
        /\ residency' = "playing_stage"
  /\ audioActive' = TRUE
  /\ UNCHANGED <<appForeground, browseVisible, playerWindowAlive, stageAlive, internalTransition, processLive, orphanPlayerLaunched>>

EnterImmersiveStage ==
  /\ processLive
  /\ ~orphanPlayerLaunched
  /\ appForeground = "foreground"
  /\ residency \in {"playing_window", "paused_window"}
  /\ playerWindowAlive
  /\ internalTransition = "none"
  /\ residency' = IF residency = "playing_window" THEN "playing_stage" ELSE "paused_stage"
  /\ stageAlive' = TRUE
  /\ playerWindowAlive' = FALSE
  /\ browseVisible' = FALSE
  /\ internalTransition' = "entering_stage"
  /\ UNCHANGED <<appForeground, audioActive, processLive, orphanPlayerLaunched>>

ExitStageToPlayer ==
  /\ processLive
  /\ ~orphanPlayerLaunched
  /\ appForeground = "foreground"
  /\ residency \in {"playing_stage", "paused_stage"}
  /\ stageAlive
  /\ internalTransition = "none"
  /\ residency' = IF residency = "playing_stage" THEN "playing_window" ELSE "paused_window"
  /\ stageAlive' = FALSE
  /\ playerWindowAlive' = TRUE
  /\ browseVisible' = FALSE
  /\ internalTransition' = "exiting_stage_to_player"
  /\ UNCHANGED <<appForeground, audioActive, processLive, orphanPlayerLaunched>>

BeginClosingToBrowse ==
  /\ processLive
  /\ ~orphanPlayerLaunched
  /\ residency \in {"playing_window", "paused_window", "playing_stage", "paused_stage", "suspended_window", "suspended_stage"}
  /\ internalTransition = "none"
  /\ residency' = "closing"
  /\ audioActive' = FALSE
  /\ stageAlive' = FALSE
  /\ playerWindowAlive' = FALSE
  /\ internalTransition' = "closing_to_browse"
  /\ UNCHANGED <<appForeground, browseVisible, processLive, orphanPlayerLaunched>>

CompleteClosingToBrowse ==
  /\ processLive
  /\ ~orphanPlayerLaunched
  /\ residency = "closing"
  /\ internalTransition = "closing_to_browse"
  /\ residency' = "browsing"
  /\ browseVisible' = TRUE
  /\ playerWindowAlive' = FALSE
  /\ stageAlive' = FALSE
  /\ audioActive' = FALSE
  /\ internalTransition' = "none"
  /\ UNCHANGED <<appForeground, processLive, orphanPlayerLaunched>>

ScreenOffLock ==
  /\ processLive
  /\ ~orphanPlayerLaunched
  /\ appForeground = "foreground"
  /\ appForeground' = "screen_off"
  /\ audioActive' = FALSE
  /\ internalTransition' = IF internalTransition = "closing_to_browse" THEN "closing_to_browse" ELSE "none"
  /\ residency' =
      CASE residency \in {"playing_window", "paused_window"} -> "suspended_window"
        [] residency \in {"playing_stage", "paused_stage"} -> "suspended_stage"
        [] OTHER -> residency
  /\ UNCHANGED <<browseVisible, playerWindowAlive, stageAlive, processLive, orphanPlayerLaunched>>

SystemBackgroundOrHome ==
  /\ processLive
  /\ ~orphanPlayerLaunched
  /\ appForeground = "foreground"
  /\ appForeground' = "background_interactive"
  /\ audioActive' = FALSE
  /\ CASE residency \in {"playing_window", "paused_window"} ->
            /\ residency' = "suspended_window"
            /\ internalTransition' = "none"
            /\ UNCHANGED <<browseVisible, playerWindowAlive, stageAlive>>
       [] residency \in {"playing_stage", "paused_stage"} ->
            /\ residency' = "closing"
            /\ stageAlive' = FALSE
            /\ playerWindowAlive' = FALSE
            /\ internalTransition' = "closing_to_browse"
            /\ UNCHANGED <<browseVisible>>
       [] residency = "browsing" ->
            /\ stageAlive' = FALSE
            /\ internalTransition' = "none"
            /\ UNCHANGED <<residency, browseVisible, playerWindowAlive>>
       [] residency = "browsing" ->
            /\ browseVisible' = TRUE
            /\ UNCHANGED <<residency, playerWindowAlive, stageAlive, internalTransition>>
       [] OTHER ->
            /\ UNCHANGED <<residency, browseVisible, playerWindowAlive, stageAlive, internalTransition>>
  /\ UNCHANGED <<processLive, orphanPlayerLaunched>>

OSSystemDestroyPlayerWindow ==
  /\ processLive
  /\ ~orphanPlayerLaunched
  /\ playerWindowAlive
  /\ internalTransition = "none"
  /\ residency \in {"playing_window", "paused_window", "suspended_window"}
  /\ playerWindowAlive' = FALSE
  /\ stageAlive' = FALSE
  /\ audioActive' = FALSE
  /\ browseVisible' = FALSE
  /\ residency' = "browsing"
  /\ appForeground' = IF appForeground = "screen_off" THEN "screen_off" ELSE "background_interactive"
  /\ internalTransition' = "none"
  /\ UNCHANGED <<processLive, orphanPlayerLaunched>>

OSSystemDestroyStageWhileSuspended ==
  /\ processLive
  /\ ~orphanPlayerLaunched
  /\ residency = "suspended_stage"
  /\ stageAlive
  /\ appForeground # "foreground"
  /\ stageAlive' = FALSE
  /\ UNCHANGED <<residency, appForeground, browseVisible, playerWindowAlive, audioActive, internalTransition, processLive, orphanPlayerLaunched>>

ReturnToForeground ==
  /\ processLive
  /\ ~orphanPlayerLaunched
  /\ appForeground # "foreground"
  /\ appForeground' = "foreground"
  /\ audioActive' = FALSE
  /\ CASE residency = "suspended_window" ->
            IF playerWindowAlive THEN
              /\ residency' = "paused_window"
              /\ UNCHANGED <<browseVisible, playerWindowAlive, stageAlive, internalTransition>>
            ELSE
              /\ residency' = "closing"
              /\ internalTransition' = "closing_to_browse"
              /\ UNCHANGED <<browseVisible, playerWindowAlive, stageAlive>>
       [] residency = "suspended_stage" ->
            IF stageAlive THEN
              /\ residency' = "paused_stage"
              /\ UNCHANGED <<browseVisible, playerWindowAlive, stageAlive, internalTransition>>
            ELSE
              /\ residency' = "paused_window"
              /\ playerWindowAlive' = TRUE
              /\ UNCHANGED <<browseVisible, stageAlive, internalTransition>>
       [] residency = "browsing" ->
            /\ browseVisible' = TRUE
            /\ UNCHANGED <<residency, playerWindowAlive, stageAlive, internalTransition>>
       [] OTHER ->
            /\ UNCHANGED <<residency, browseVisible, playerWindowAlive, stageAlive, internalTransition>>
  /\ UNCHANGED <<processLive, orphanPlayerLaunched>>

ProcessKilledByLMK ==
  /\ processLive
  /\ processLive' = FALSE
  /\ audioActive' = FALSE
  /\ playerWindowAlive' = FALSE
  /\ stageAlive' = FALSE
  /\ browseVisible' = FALSE
  /\ internalTransition' = "none"
  /\ orphanPlayerLaunched' = FALSE
  /\ UNCHANGED <<residency, appForeground>>

ColdReloadDirectMain ==
  /\ ~processLive
  /\ processLive' = TRUE
  /\ orphanPlayerLaunched' = FALSE
  /\ residency' = "browsing"
  /\ appForeground' = "foreground"
  /\ browseVisible' = TRUE
  /\ playerWindowAlive' = FALSE
  /\ stageAlive' = FALSE
  /\ audioActive' = FALSE
  /\ internalTransition' = "none"

ColdReloadViaOrphanStub ==
  /\ ~processLive
  /\ processLive' = TRUE
  /\ orphanPlayerLaunched' = TRUE
  /\ residency' = "browsing"
  /\ appForeground' = "foreground"
  /\ browseVisible' = FALSE
  /\ playerWindowAlive' = FALSE
  /\ stageAlive' = FALSE
  /\ audioActive' = FALSE
  /\ internalTransition' = "none"

FinishOrphanStubRecovery ==
  /\ processLive
  /\ orphanPlayerLaunched
  /\ orphanPlayerLaunched' = FALSE
  /\ residency' = "browsing"
  /\ browseVisible' = TRUE
  /\ playerWindowAlive' = FALSE
  /\ stageAlive' = FALSE
  /\ audioActive' = FALSE
  /\ internalTransition' = "none"
  /\ UNCHANGED <<appForeground, processLive>>

Next ==
  \/ EnterEnvironmentPreview
  \/ ExitEnvironmentPreview
  \/ OpenPlaybackWindow
  \/ CompleteInternalTransition
  \/ UserPause
  \/ UserResume
  \/ EnterImmersiveStage
  \/ ExitStageToPlayer
  \/ BeginClosingToBrowse
  \/ CompleteClosingToBrowse
  \/ ScreenOffLock
  \/ SystemBackgroundOrHome
  \/ OSSystemDestroyPlayerWindow
  \/ OSSystemDestroyStageWhileSuspended
  \/ ReturnToForeground
  \/ ProcessKilledByLMK
  \/ ColdReloadDirectMain
  \/ ColdReloadViaOrphanStub
  \/ FinishOrphanStubRecovery

Spec == Init /\ [][Next]_vars

TypeOK ==
  /\ residency \in Residencies
  /\ appForeground \in ForegroundStates
  /\ browseVisible \in BOOLEAN
  /\ playerWindowAlive \in BOOLEAN
  /\ stageAlive \in BOOLEAN
  /\ audioActive \in BOOLEAN
  /\ internalTransition \in InternalTransitions
  /\ processLive \in BOOLEAN
  /\ orphanPlayerLaunched \in BOOLEAN

BrowseHiddenWhenPlaybackActive ==
  (processLive /\ PlaybackActiveResidency(residency)) => ~browseVisible

AudioNeverActiveInBackground ==
  (appForeground # "foreground" \/ residency \in {"browsing", "paused_window", "paused_stage", "suspended_window", "suspended_stage", "closing"} \/ ~processLive \/ orphanPlayerLaunched)
    => ~audioActive

AudioActiveRequiresAliveHost ==
  audioActive =>
    /\ processLive
    /\ ~orphanPlayerLaunched
    /\ \/ (residency = "playing_window" /\ playerWindowAlive /\ ~stageAlive)
       \/ (residency = "playing_stage" /\ stageAlive /\ ~playerWindowAlive)

SingleActivePlaybackHost ==
  ~(playerWindowAlive /\ stageAlive)

StageHomeExitNeverStaysInStage ==
  (processLive /\ appForeground = "background_interactive" /\ residency \in {"playing_stage", "paused_stage"}) => FALSE

ColdOrphanNeverPlaysAudio ==
  orphanPlayerLaunched => (~audioActive /\ residency = "browsing")
====
