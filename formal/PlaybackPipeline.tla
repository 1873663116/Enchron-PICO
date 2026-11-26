------------------------ MODULE PlaybackPipeline ------------------------
EXTENDS Naturals, Sequences, FiniteSets

CONSTANTS MaxEpoch, MaxQueue, MaxPts

VARIABLES epoch, state, inQueue, outQueue, audioClock, displayedEpoch,
          displayedPts, flushing

vars == <<epoch, state, inQueue, outQueue, audioClock, displayedEpoch,
          displayedPts, flushing>>

States == {"running", "paused", "starved"}

FrameSet == [e : 0..MaxEpoch, pts : 0..MaxPts]

Init ==
  /\ epoch = 0
  /\ state = "paused"
  /\ inQueue = <<>>
  /\ outQueue = <<>>
  /\ audioClock = 0
  /\ displayedEpoch = 0
  /\ displayedPts = 0
  /\ flushing = FALSE

DemuxEnqueue(p) ==
  /\ ~flushing
  /\ Len(inQueue) < MaxQueue
  /\ p \in 0..MaxPts
  /\ inQueue' = Append(inQueue, [e |-> epoch, pts |-> p])
  /\ UNCHANGED <<epoch, state, outQueue, audioClock, displayedEpoch,
                 displayedPts, flushing>>

CodecDecode ==
  /\ ~flushing
  /\ Len(inQueue) > 0
  /\ Len(outQueue) < MaxQueue
  /\ LET f == Head(inQueue) IN
       /\ inQueue' = Tail(inQueue)
       /\ outQueue' = IF f.e = epoch THEN Append(outQueue, f) ELSE outQueue
  /\ UNCHANGED <<epoch, state, audioClock, displayedEpoch, displayedPts,
                 flushing>>

RenderFrame ==
  /\ ~flushing
  /\ state = "running"
  /\ Len(outQueue) > 0
  /\ LET f == Head(outQueue) IN
       /\ outQueue' = Tail(outQueue)
       /\ IF f.e = epoch
          THEN /\ displayedEpoch' = f.e
               /\ displayedPts' = f.pts
          ELSE /\ UNCHANGED <<displayedEpoch, displayedPts>>
  /\ UNCHANGED <<epoch, state, inQueue, audioClock, flushing>>

AdvanceAudioClock ==
  /\ ~flushing
  /\ state = "running"
  /\ audioClock < MaxPts
  /\ audioClock' = audioClock + 1
  /\ UNCHANGED <<epoch, state, inQueue, outQueue, displayedEpoch,
                 displayedPts, flushing>>

StartPlayback ==
  /\ ~flushing
  /\ state = "paused"
  /\ state' = "running"
  /\ UNCHANGED <<epoch, inQueue, outQueue, audioClock, displayedEpoch,
                 displayedPts, flushing>>

PausePlayback ==
  /\ ~flushing
  /\ state = "running"
  /\ state' = "paused"
  /\ UNCHANGED <<epoch, inQueue, outQueue, audioClock, displayedEpoch,
                 displayedPts, flushing>>

EnterStarved ==
  /\ ~flushing
  /\ state = "running"
  /\ Len(outQueue) = 0
  /\ state' = "starved"
  /\ UNCHANGED <<epoch, inQueue, outQueue, audioClock, displayedEpoch,
                 displayedPts, flushing>>

RecoverFromStarved ==
  /\ ~flushing
  /\ state = "starved"
  /\ Len(outQueue) > 0
  /\ state' = "running"
  /\ UNCHANGED <<epoch, inQueue, outQueue, audioClock, displayedEpoch,
                 displayedPts, flushing>>

BeginSeek(targetPts) ==
  /\ epoch < MaxEpoch
  /\ targetPts \in 0..MaxPts
  /\ epoch' = epoch + 1
  /\ flushing' = TRUE
  /\ audioClock' = targetPts
  /\ displayedEpoch' = epoch + 1
  /\ displayedPts' = targetPts
  /\ UNCHANGED <<state, inQueue, outQueue>>

CompleteFlush ==
  /\ flushing
  /\ inQueue' = <<>>
  /\ outQueue' = <<>>
  /\ flushing' = FALSE
  /\ UNCHANGED <<epoch, state, audioClock, displayedEpoch, displayedPts>>

Next ==
  \/ \E p \in 0..MaxPts : DemuxEnqueue(p)
  \/ CodecDecode
  \/ RenderFrame
  \/ AdvanceAudioClock
  \/ StartPlayback
  \/ PausePlayback
  \/ EnterStarved
  \/ RecoverFromStarved
  \/ \E t \in 0..MaxPts : BeginSeek(t)
  \/ CompleteFlush

Spec == Init /\ [][Next]_vars

TypeOK ==
  /\ epoch \in 0..MaxEpoch
  /\ state \in States
  /\ Len(inQueue) <= MaxQueue
  /\ Len(outQueue) <= MaxQueue
  /\ audioClock \in 0..MaxPts
  /\ displayedEpoch \in 0..MaxEpoch
  /\ displayedPts \in 0..MaxPts
  /\ flushing \in BOOLEAN

NoStaleEpochDisplayed ==
  displayedEpoch = epoch

OutQueueMatchesEpochWhenActive ==
  ~flushing => \A i \in 1..Len(outQueue) : outQueue[i].e = epoch

QueuesBounded ==
  /\ Len(inQueue) <= MaxQueue
  /\ Len(outQueue) <= MaxQueue
====
