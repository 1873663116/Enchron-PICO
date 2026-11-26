-------------------- MODULE SpatialSurfaceOwnership --------------------
EXTENDS Naturals, FiniteSets

CONSTANTS Containers

VARIABLES activeOwner, surfaceAlive, codecBoundTo, codecState, transitionTarget

vars == <<activeOwner, surfaceAlive, codecBoundTo, codecState, transitionTarget>>

None == "none"
CodecStates == {"idle", "running", "flushing"}

Init ==
  /\ activeOwner = None
  /\ surfaceAlive = [c \in Containers |-> FALSE]
  /\ codecBoundTo = None
  /\ codecState = "idle"
  /\ transitionTarget = None

OpenContainerSurface(c) ==
  /\ c \in Containers
  /\ ~surfaceAlive[c]
  /\ surfaceAlive' = [surfaceAlive EXCEPT ![c] = TRUE]
  /\ UNCHANGED <<activeOwner, codecBoundTo, codecState, transitionTarget>>

AttachInitial(c) ==
  /\ c \in Containers
  /\ activeOwner = None
  /\ codecBoundTo = None
  /\ surfaceAlive[c]
  /\ activeOwner' = c
  /\ codecBoundTo' = c
  /\ codecState' = "running"
  /\ UNCHANGED <<surfaceAlive, transitionTarget>>

BeginTransition(target) ==
  /\ target \in Containers
  /\ activeOwner # None
  /\ target # activeOwner
  /\ surfaceAlive[target]
  /\ transitionTarget = None
  /\ codecState = "running"
  /\ transitionTarget' = target
  /\ UNCHANGED <<activeOwner, surfaceAlive, codecBoundTo, codecState>>

DynamicSwitchAccepted ==
  /\ transitionTarget # None
  /\ surfaceAlive[transitionTarget]
  /\ codecState = "running"
  /\ activeOwner' = transitionTarget
  /\ codecBoundTo' = transitionTarget
  /\ transitionTarget' = None
  /\ UNCHANGED <<surfaceAlive, codecState>>

DynamicSwitchRejected ==
  /\ transitionTarget # None
  /\ codecState = "running"
  /\ codecState' = "flushing"
  /\ codecBoundTo' = None
  /\ UNCHANGED <<activeOwner, surfaceAlive, transitionTarget>>

CompleteFallbackRebind ==
  /\ transitionTarget # None
  /\ codecState = "flushing"
  /\ surfaceAlive[transitionTarget]
  /\ activeOwner' = transitionTarget
  /\ codecBoundTo' = transitionTarget
  /\ codecState' = "running"
  /\ transitionTarget' = None
  /\ UNCHANGED <<surfaceAlive>>

CloseNonOwnedSurface(c) ==
  /\ c \in Containers
  /\ surfaceAlive[c]
  /\ c # activeOwner
  /\ c # codecBoundTo
  /\ c # transitionTarget
  /\ surfaceAlive' = [surfaceAlive EXCEPT ![c] = FALSE]
  /\ UNCHANGED <<activeOwner, codecBoundTo, codecState, transitionTarget>>

StopPlayback ==
  /\ activeOwner # None
  /\ activeOwner' = None
  /\ codecBoundTo' = None
  /\ codecState' = "idle"
  /\ transitionTarget' = None
  /\ UNCHANGED <<surfaceAlive>>

EnqueueFrame ==
  /\ codecState = "running"
  /\ codecBoundTo # None
  /\ surfaceAlive[codecBoundTo]
  /\ UNCHANGED vars

Next ==
  \/ \E c \in Containers : OpenContainerSurface(c)
  \/ \E c \in Containers : AttachInitial(c)
  \/ \E c \in Containers : BeginTransition(c)
  \/ DynamicSwitchAccepted
  \/ DynamicSwitchRejected
  \/ CompleteFallbackRebind
  \/ \E c \in Containers : CloseNonOwnedSurface(c)
  \/ StopPlayback
  \/ EnqueueFrame

Spec == Init /\ [][Next]_vars

TypeOK ==
  /\ activeOwner \in Containers \cup {None}
  /\ codecBoundTo \in Containers \cup {None}
  /\ transitionTarget \in Containers \cup {None}
  /\ codecState \in CodecStates

NeverBoundToDeadSurface ==
  codecBoundTo # None => surfaceAlive[codecBoundTo]

RunningCodecMatchesOwner ==
  codecState = "running" => (codecBoundTo = activeOwner /\ activeOwner # None)

FlushingCodecIsDetached ==
  codecState = "flushing" => codecBoundTo = None
====
