-------------------- MODULE MoonlightAndPreferences --------------------
EXTENDS Naturals

VARIABLES sessionState, launchJobActive, statusVisible, nsdListenerHeld, discovering, envOpen, selectedTabVisible

vars == <<sessionState, launchJobActive, statusVisible, nsdListenerHeld, discovering, envOpen, selectedTabVisible>>

States == {"IDLE", "PAIRING", "CONNECTING", "STREAMING", "FAILED", "DISCONNECTED"}

Init ==
  /\ sessionState = "IDLE"
  /\ launchJobActive = FALSE
  /\ statusVisible = FALSE
  /\ nsdListenerHeld = FALSE
  /\ discovering = FALSE
  /\ envOpen = FALSE
  /\ selectedTabVisible = TRUE

BeginPair ==
  /\ sessionState \in {"IDLE", "FAILED", "DISCONNECTED"}
  /\ sessionState' = "PAIRING"
  /\ statusVisible' = FALSE
  /\ UNCHANGED <<launchJobActive, nsdListenerHeld, discovering, envOpen, selectedTabVisible>>

FinishPairSuccess ==
  /\ sessionState = "PAIRING"
  /\ sessionState' = "IDLE"
  /\ UNCHANGED <<launchJobActive, statusVisible, nsdListenerHeld, discovering, envOpen, selectedTabVisible>>

FinishPairFail ==
  /\ sessionState = "PAIRING"
  /\ sessionState' = "FAILED"
  /\ statusVisible' = TRUE
  /\ UNCHANGED <<launchJobActive, nsdListenerHeld, discovering, envOpen, selectedTabVisible>>

BeginConnect ==
  /\ sessionState \in {"IDLE", "DISCONNECTED", "FAILED"}
  /\ sessionState' = "CONNECTING"
  /\ launchJobActive' = TRUE
  /\ statusVisible' = FALSE
  /\ UNCHANGED <<nsdListenerHeld, discovering, envOpen, selectedTabVisible>>

ConnectSucceeds ==
  /\ sessionState = "CONNECTING"
  /\ launchJobActive
  /\ sessionState' = "STREAMING"
  /\ launchJobActive' = FALSE
  /\ UNCHANGED <<statusVisible, nsdListenerHeld, discovering, envOpen, selectedTabVisible>>

ConnectFails ==
  /\ sessionState = "CONNECTING"
  /\ launchJobActive
  /\ sessionState' = "FAILED"
  /\ launchJobActive' = FALSE
  /\ statusVisible' = TRUE
  /\ UNCHANGED <<nsdListenerHeld, discovering, envOpen, selectedTabVisible>>

Disconnect ==
  /\ sessionState \in {"CONNECTING", "STREAMING"}
  /\ sessionState' = "DISCONNECTED"
  /\ launchJobActive' = FALSE
  /\ UNCHANGED <<statusVisible, nsdListenerHeld, discovering, envOpen, selectedTabVisible>>

StartDiscoverySuccess ==
  /\ ~nsdListenerHeld
  /\ nsdListenerHeld' = TRUE
  /\ discovering' = TRUE
  /\ UNCHANGED <<sessionState, launchJobActive, statusVisible, envOpen, selectedTabVisible>>

StartDiscoveryFailCleansUp ==
  /\ ~nsdListenerHeld
  /\ nsdListenerHeld' = FALSE
  /\ discovering' = FALSE
  /\ UNCHANGED <<sessionState, launchJobActive, statusVisible, envOpen, selectedTabVisible>>

StopDiscovery ==
  /\ nsdListenerHeld
  /\ nsdListenerHeld' = FALSE
  /\ discovering' = FALSE
  /\ UNCHANGED <<sessionState, launchJobActive, statusVisible, envOpen, selectedTabVisible>>

ToggleEnvironment ==
  /\ envOpen' = ~envOpen
  /\ UNCHANGED <<sessionState, launchJobActive, statusVisible, nsdListenerHeld, discovering, selectedTabVisible>>

HideSelectedTabFallback ==
  /\ selectedTabVisible' = TRUE
  /\ UNCHANGED <<sessionState, launchJobActive, statusVisible, nsdListenerHeld, discovering, envOpen>>

Next ==
  \/ BeginPair
  \/ FinishPairSuccess
  \/ FinishPairFail
  \/ BeginConnect
  \/ ConnectSucceeds
  \/ ConnectFails
  \/ Disconnect
  \/ StartDiscoverySuccess
  \/ StartDiscoveryFailCleansUp
  \/ StopDiscovery
  \/ ToggleEnvironment
  \/ HideSelectedTabFallback

Spec == Init /\ [][Next]_vars

TypeOK ==
  /\ sessionState \in States
  /\ launchJobActive \in BOOLEAN
  /\ statusVisible \in BOOLEAN
  /\ nsdListenerHeld \in BOOLEAN
  /\ discovering \in BOOLEAN
  /\ envOpen \in BOOLEAN
  /\ selectedTabVisible \in BOOLEAN

FailedAlwaysVisible ==
  sessionState = "FAILED" => statusVisible

DisconnectedCancelsLaunch ==
  sessionState = "DISCONNECTED" => ~launchJobActive

DiscoveryStateConsistent ==
  discovering => nsdListenerHeld

SelectedTabAlwaysVisible ==
  selectedTabVisible
====
