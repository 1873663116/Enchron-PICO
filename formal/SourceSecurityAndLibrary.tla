-------------------- MODULE SourceSecurityAndLibrary --------------------
EXTENDS Naturals, FiniteSets

VARIABLES persistedSources, pendingSecurityPrompt, playbackPausedForCert, activeServerPresent, staleShelvesPresent, libraryDepth

vars == <<persistedSources, pendingSecurityPrompt, playbackPausedForCert, activeServerPresent, staleShelvesPresent, libraryDepth>>

Init ==
  /\ persistedSources = 0
  /\ pendingSecurityPrompt = "none"
  /\ playbackPausedForCert = FALSE
  /\ activeServerPresent = FALSE
  /\ staleShelvesPresent = FALSE
  /\ libraryDepth = 0

AddHealthySource ==
  /\ persistedSources < 3
  /\ pendingSecurityPrompt = "none"
  /\ persistedSources' = persistedSources + 1
  /\ UNCHANGED <<pendingSecurityPrompt, playbackPausedForCert, activeServerPresent, staleShelvesPresent, libraryDepth>>

AddFailedSourceRollsBack ==
  /\ pendingSecurityPrompt = "none"
  /\ UNCHANGED vars

RequestCleartextPrompt ==
  /\ pendingSecurityPrompt = "none"
  /\ pendingSecurityPrompt' = "cleartext"
  /\ UNCHANGED <<persistedSources, playbackPausedForCert, activeServerPresent, staleShelvesPresent, libraryDepth>>

RequestCertPrompt ==
  /\ pendingSecurityPrompt = "none"
  /\ pendingSecurityPrompt' = "cert"
  /\ UNCHANGED <<persistedSources, playbackPausedForCert, activeServerPresent, staleShelvesPresent, libraryDepth>>

ResolveSecurityPromptApprove ==
  /\ pendingSecurityPrompt # "none"
  /\ pendingSecurityPrompt' = "none"
  /\ UNCHANGED <<persistedSources, playbackPausedForCert, activeServerPresent, staleShelvesPresent, libraryDepth>>

ResolveSecurityPromptCancel ==
  /\ pendingSecurityPrompt # "none"
  /\ pendingSecurityPrompt' = "none"
  /\ UNCHANGED <<persistedSources, playbackPausedForCert, activeServerPresent, staleShelvesPresent, libraryDepth>>

DetectCertificateChange ==
  /\ playbackPausedForCert' = TRUE
  /\ UNCHANGED <<persistedSources, pendingSecurityPrompt, activeServerPresent, staleShelvesPresent, libraryDepth>>

ResumeAfterCertResolved ==
  /\ playbackPausedForCert
  /\ playbackPausedForCert' = FALSE
  /\ UNCHANGED <<persistedSources, pendingSecurityPrompt, activeServerPresent, staleShelvesPresent, libraryDepth>>

ConnectMediaServer ==
  /\ ~activeServerPresent
  /\ activeServerPresent' = TRUE
  /\ staleShelvesPresent' = FALSE
  /\ UNCHANGED <<persistedSources, pendingSecurityPrompt, playbackPausedForCert, libraryDepth>>

RemoveMediaServer ==
  /\ activeServerPresent
  /\ activeServerPresent' = FALSE
  /\ staleShelvesPresent' = FALSE
  /\ UNCHANGED <<persistedSources, pendingSecurityPrompt, playbackPausedForCert, libraryDepth>>

LibraryEnterFolder ==
  /\ libraryDepth < 4
  /\ libraryDepth' = libraryDepth + 1
  /\ UNCHANGED <<persistedSources, pendingSecurityPrompt, playbackPausedForCert, activeServerPresent, staleShelvesPresent>>

LibraryNavigateUp ==
  /\ libraryDepth > 0
  /\ libraryDepth' = libraryDepth - 1
  /\ UNCHANGED <<persistedSources, pendingSecurityPrompt, playbackPausedForCert, activeServerPresent, staleShelvesPresent>>

Next ==
  \/ AddHealthySource
  \/ AddFailedSourceRollsBack
  \/ RequestCleartextPrompt
  \/ RequestCertPrompt
  \/ ResolveSecurityPromptApprove
  \/ ResolveSecurityPromptCancel
  \/ DetectCertificateChange
  \/ ResumeAfterCertResolved
  \/ ConnectMediaServer
  \/ RemoveMediaServer
  \/ LibraryEnterFolder
  \/ LibraryNavigateUp

Spec == Init /\ [][Next]_vars

TypeOK ==
  /\ persistedSources \in 0..3
  /\ pendingSecurityPrompt \in {"none", "cleartext", "cert"}
  /\ playbackPausedForCert \in BOOLEAN
  /\ activeServerPresent \in BOOLEAN
  /\ staleShelvesPresent \in BOOLEAN
  /\ libraryDepth \in 0..4

NoStaleShelvesWithoutServer ==
  ~activeServerPresent => ~staleShelvesPresent

LibraryDepthBounded ==
  libraryDepth >= 0 /\ libraryDepth <= 4
====
