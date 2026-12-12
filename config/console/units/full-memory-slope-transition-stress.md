---
{
  "id": "full-memory-slope-transition-stress",
  "layer": 3,
  "requires": [
    "python",
    "emulator"
  ],
  "role": "codec-matrix",
  "pace": "scenario",
  "cases": [
    {
      "key": "memory-slope-6x",
      "start": 1
    }
  ],
  "actions": [
    {
      "verb": "device.session.ensure",
      "args": {
        "lane": "simulator",
        "verifySha256": true
      }
    },
    {
      "verb": "device.stage-media",
      "args": {
        "source": "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-30s.mp4",
        "target": "/data/local/tmp/enchron_e2e/sdr_multiaudio.mp4"
      }
    },
    {
      "verb": "device.home",
      "args": {
        "clean": true
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "playLocal",
        "arguments": {
          "path": "/data/local/tmp/enchron_e2e/sdr_multiaudio.mp4"
        }
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.decodedVideoFrames",
        "mode": "settle",
        "timeoutMs": 3000
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "enterImmersive",
        "arguments": {
          "environment": "QUIET_ROOM"
        }
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.surfaceOwner",
        "equals": "STAGE",
        "timeoutMs": 5000
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.stageScreenHalfWidth",
        "gte": 1.0,
        "timeoutMs": 8000
      }
    },
    {
      "verb": "device.probe",
      "args": {
        "probe": "playbackProbe"
      }
    },
    {
      "verb": "device.assert-oracle",
      "args": {
        "kind": "transition.invariants",
        "expectPresentation": "DOCKED"
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "exitImmersive",
        "arguments": {}
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.surfaceOwner",
        "equals": "WINDOW",
        "timeoutMs": 5000
      }
    },
    {
      "verb": "device.probe",
      "args": {
        "probe": "playbackProbe"
      }
    },
    {
      "verb": "device.assert-oracle",
      "args": {
        "kind": "transition.invariants",
        "expectPresentation": "WINDOW"
      }
    },
    {
      "verb": "device.perf-trace",
      "args": {
        "action": "gfxinfo",
        "seconds": 3
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "enterImmersive",
        "arguments": {
          "environment": "TIDAL",
          "appearance": "LIGHT"
        }
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.surfaceOwner",
        "equals": "STAGE",
        "timeoutMs": 5000
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.stageScreenHalfWidth",
        "gte": 1.0,
        "timeoutMs": 8000
      }
    },
    {
      "verb": "device.probe",
      "args": {
        "probe": "playbackProbe"
      }
    },
    {
      "verb": "device.assert-oracle",
      "args": {
        "kind": "transition.invariants",
        "expectPresentation": "DOCKED"
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "exitImmersive",
        "arguments": {}
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.surfaceOwner",
        "equals": "WINDOW",
        "timeoutMs": 5000
      }
    },
    {
      "verb": "device.probe",
      "args": {
        "probe": "playbackProbe"
      }
    },
    {
      "verb": "device.assert-oracle",
      "args": {
        "kind": "transition.invariants",
        "expectPresentation": "WINDOW"
      }
    },
    {
      "verb": "device.perf-trace",
      "args": {
        "action": "gfxinfo",
        "seconds": 3
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "enterImmersive",
        "arguments": {
          "environment": "TIDAL",
          "appearance": "DARK"
        }
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.surfaceOwner",
        "equals": "STAGE",
        "timeoutMs": 5000
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.stageScreenHalfWidth",
        "gte": 1.0,
        "timeoutMs": 8000
      }
    },
    {
      "verb": "device.probe",
      "args": {
        "probe": "playbackProbe"
      }
    },
    {
      "verb": "device.assert-oracle",
      "args": {
        "kind": "transition.invariants",
        "expectPresentation": "DOCKED"
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "exitImmersive",
        "arguments": {}
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.surfaceOwner",
        "equals": "WINDOW",
        "timeoutMs": 5000
      }
    },
    {
      "verb": "device.probe",
      "args": {
        "probe": "playbackProbe"
      }
    },
    {
      "verb": "device.assert-oracle",
      "args": {
        "kind": "transition.invariants",
        "expectPresentation": "WINDOW"
      }
    },
    {
      "verb": "device.perf-trace",
      "args": {
        "action": "gfxinfo",
        "seconds": 3
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "enterImmersive",
        "arguments": {
          "environment": "QUIET_ROOM"
        }
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.surfaceOwner",
        "equals": "STAGE",
        "timeoutMs": 5000
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.stageScreenHalfWidth",
        "gte": 1.0,
        "timeoutMs": 8000
      }
    },
    {
      "verb": "device.probe",
      "args": {
        "probe": "playbackProbe"
      }
    },
    {
      "verb": "device.assert-oracle",
      "args": {
        "kind": "transition.invariants",
        "expectPresentation": "DOCKED"
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "exitImmersive",
        "arguments": {}
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.surfaceOwner",
        "equals": "WINDOW",
        "timeoutMs": 5000
      }
    },
    {
      "verb": "device.probe",
      "args": {
        "probe": "playbackProbe"
      }
    },
    {
      "verb": "device.assert-oracle",
      "args": {
        "kind": "transition.invariants",
        "expectPresentation": "WINDOW"
      }
    },
    {
      "verb": "device.perf-trace",
      "args": {
        "action": "gfxinfo",
        "seconds": 3
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "enterImmersive",
        "arguments": {
          "environment": "TIDAL",
          "appearance": "LIGHT"
        }
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.surfaceOwner",
        "equals": "STAGE",
        "timeoutMs": 5000
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.stageScreenHalfWidth",
        "gte": 1.0,
        "timeoutMs": 8000
      }
    },
    {
      "verb": "device.probe",
      "args": {
        "probe": "playbackProbe"
      }
    },
    {
      "verb": "device.assert-oracle",
      "args": {
        "kind": "transition.invariants",
        "expectPresentation": "DOCKED"
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "exitImmersive",
        "arguments": {}
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.surfaceOwner",
        "equals": "WINDOW",
        "timeoutMs": 5000
      }
    },
    {
      "verb": "device.probe",
      "args": {
        "probe": "playbackProbe"
      }
    },
    {
      "verb": "device.assert-oracle",
      "args": {
        "kind": "transition.invariants",
        "expectPresentation": "WINDOW"
      }
    },
    {
      "verb": "device.perf-trace",
      "args": {
        "action": "gfxinfo",
        "seconds": 3
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "enterImmersive",
        "arguments": {
          "environment": "TIDAL",
          "appearance": "DARK"
        }
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.surfaceOwner",
        "equals": "STAGE",
        "timeoutMs": 5000
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.stageScreenHalfWidth",
        "gte": 1.0,
        "timeoutMs": 8000
      }
    },
    {
      "verb": "device.probe",
      "args": {
        "probe": "playbackProbe"
      }
    },
    {
      "verb": "device.assert-oracle",
      "args": {
        "kind": "transition.invariants",
        "expectPresentation": "DOCKED"
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "exitImmersive",
        "arguments": {}
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.surfaceOwner",
        "equals": "WINDOW",
        "timeoutMs": 5000
      }
    },
    {
      "verb": "device.probe",
      "args": {
        "probe": "playbackProbe"
      }
    },
    {
      "verb": "device.assert-oracle",
      "args": {
        "kind": "transition.invariants",
        "expectPresentation": "WINDOW"
      }
    },
    {
      "verb": "device.perf-trace",
      "args": {
        "action": "gfxinfo",
        "seconds": 3
      }
    },
    {
      "verb": "device.capture-frames",
      "args": {
        "count": 1,
        "intervalMs": 200
      }
    },
    {
      "verb": "device.assert-oracle",
      "args": {
        "kind": "visual.non-black"
      }
    },
    {
      "verb": "device.assert-oracle",
      "args": {
        "kind": "perf.smoothness"
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "stopPlayback",
        "arguments": {}
      }
    }
  ],
  "teardown": [
    {
      "verb": "device.app-command",
      "args": {
        "verb": "stopPlayback",
        "arguments": {}
      }
    }
  ],
  "terminal": {
    "kind": "artifact",
    "path": "oracle.json"
  }
}
---

# Full Tier Memory Slope Stress: 6 Consecutive Spatial Transitions with RSS/PSS Leak and Jank Oracles

Aligned with `promise:performance-and-stability:c01 / coverage-authority:memory-slope-stress`.
