-------------------- MODULE PresentationTransitions --------------------
EXTENDS Naturals, FiniteSets

CONSTANTS Modes

VARIABLES mode, activeContainer, surfaceOwner, playbackActive, hasError, pendingRollbackTarget

vars == <<mode, activeContainer, surfaceOwner, playbackActive, hasError, pendingRollbackTarget>>

None == "none"

Init ==
  /\ mode = "browse"
  /\ activeContainer = "browse_window"
  /\ surfaceOwner = None
  /\ playbackActive = FALSE
  /\ hasError = FALSE
  /\ pendingRollbackTarget = None

OpenPlaybackWindow ==
  /\ mode = "browse"
  /\ pendingRollbackTarget = None
  /\ mode' = "window"
  /\ activeContainer' = "player_window"
  /\ surfaceOwner' = "window"
  /\ playbackActive' = TRUE
  /\ hasError' = FALSE
  /\ UNCHANGED <<pendingRollbackTarget>>

ClosePlaybackToBrowse ==
  /\ mode \in {"window", "portal", "docked", "panorama"}
  /\ pendingRollbackTarget = None
  /\ mode' = "browse"
  /\ activeContainer' = "browse_window"
  /\ surfaceOwner' = None
  /\ playbackActive' = FALSE
  /\ hasError' = FALSE
  /\ UNCHANGED <<pendingRollbackTarget>>

WindowToPortal ==
  /\ mode = "window"
  /\ playbackActive
  /\ pendingRollbackTarget = None
  /\ mode' = "portal"
  /\ activeContainer' = "player_window"
  /\ surfaceOwner' = "portal"
  /\ UNCHANGED <<playbackActive, hasError, pendingRollbackTarget>>

PortalToWindow ==
  /\ mode = "portal"
  /\ playbackActive
  /\ pendingRollbackTarget = None
  /\ mode' = "window"
  /\ activeContainer' = "player_window"
  /\ surfaceOwner' = "window"
  /\ UNCHANGED <<playbackActive, hasError, pendingRollbackTarget>>

EnterDockedCinema ==
  /\ mode \in {"window", "portal"}
  /\ playbackActive
  /\ pendingRollbackTarget = None
  /\ mode' = "docked"
  /\ activeContainer' = "immersive_stage"
  /\ surfaceOwner' = "immersive"
  /\ UNCHANGED <<playbackActive, hasError, pendingRollbackTarget>>

ExitDockedToWindow ==
  /\ mode = "docked"
  /\ playbackActive
  /\ pendingRollbackTarget = None
  /\ mode' = "window"
  /\ activeContainer' = "player_window"
  /\ surfaceOwner' = "window"
  /\ UNCHANGED <<playbackActive, hasError, pendingRollbackTarget>>

ExitDockedToPortal ==
  /\ mode = "docked"
  /\ playbackActive
  /\ pendingRollbackTarget = None
  /\ mode' = "portal"
  /\ activeContainer' = "player_window"
  /\ surfaceOwner' = "portal"
  /\ UNCHANGED <<playbackActive, hasError, pendingRollbackTarget>>

EnterPanorama ==
  /\ mode \in {"window", "portal", "docked"}
  /\ playbackActive
  /\ pendingRollbackTarget = None
  /\ mode' = "panorama"
  /\ activeContainer' = "immersive_stage"
  /\ surfaceOwner' = "immersive"
  /\ UNCHANGED <<playbackActive, hasError, pendingRollbackTarget>>

ExitPanoramaToWindow ==
  /\ mode = "panorama"
  /\ playbackActive
  /\ pendingRollbackTarget = None
  /\ mode' = "window"
  /\ activeContainer' = "player_window"
  /\ surfaceOwner' = "window"
  /\ UNCHANGED <<playbackActive, hasError, pendingRollbackTarget>>

BeginFailedTransition(target) ==
  /\ target \in {"window", "portal", "docked", "panorama"}
  /\ mode \in {"window", "portal", "docked", "panorama"}
  /\ target # mode
  /\ playbackActive
  /\ pendingRollbackTarget = None
  /\ pendingRollbackTarget' = mode
  /\ hasError' = TRUE
  /\ UNCHANGED <<mode, activeContainer, surfaceOwner, playbackActive>>

CompleteSafeRollback ==
  /\ pendingRollbackTarget # None
  /\ mode' = pendingRollbackTarget
  /\ activeContainer' = IF pendingRollbackTarget \in {"docked", "panorama"} THEN "immersive_stage" ELSE "player_window"
  /\ surfaceOwner' = IF pendingRollbackTarget \in {"docked", "panorama"} THEN "immersive" ELSE pendingRollbackTarget
  /\ pendingRollbackTarget' = None
  /\ UNCHANGED <<playbackActive, hasError>>

DismissError ==
  /\ hasError
  /\ pendingRollbackTarget = None
  /\ hasError' = FALSE
  /\ UNCHANGED <<mode, activeContainer, surfaceOwner, playbackActive, pendingRollbackTarget>>

Next ==
  \/ OpenPlaybackWindow
  \/ ClosePlaybackToBrowse
  \/ WindowToPortal
  \/ PortalToWindow
  \/ EnterDockedCinema
  \/ ExitDockedToWindow
  \/ ExitDockedToPortal
  \/ EnterPanorama
  \/ ExitPanoramaToWindow
  \/ \E t \in {"window", "portal", "docked", "panorama"} : BeginFailedTransition(t)
  \/ CompleteSafeRollback
  \/ DismissError

Spec == Init /\ [][Next]_vars

TypeOK ==
  /\ mode \in Modes
  /\ activeContainer \in {"browse_window", "player_window", "immersive_stage"}
  /\ surfaceOwner \in {None, "window", "portal", "immersive"}
  /\ playbackActive \in BOOLEAN
  /\ hasError \in BOOLEAN
  /\ pendingRollbackTarget \in Modes \cup {None}

SurfaceExclusivity ==
  /\ (mode = "browse") => (surfaceOwner = None /\ activeContainer = "browse_window" /\ ~playbackActive)
  /\ (mode = "window") => (surfaceOwner = "window" /\ activeContainer = "player_window" /\ playbackActive)
  /\ (mode = "portal") => (surfaceOwner = "portal" /\ activeContainer = "player_window" /\ playbackActive)
  /\ (mode \in {"docked", "panorama"}) => (surfaceOwner = "immersive" /\ activeContainer = "immersive_stage" /\ playbackActive)

RollbackAlwaysSurfacesError ==
  pendingRollbackTarget # None => hasError
====
