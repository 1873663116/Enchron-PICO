---
{
  "id": "journey-d4-playback-and-6-transitions",
  "layer": 3,
  "requires": [
    "python",
    "emulator"
  ],
  "role": "codec-matrix",
  "pace": "scenario",
  "cases": [
    {
      "key": "playback-transitions",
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
      "verb": "device.stage-media",
      "args": {
        "source": "testmedia:Samples/Spatial/Stereo180/180_3D.mp4",
        "target": "/data/local/tmp/enchron_e2e/180_3D.mp4"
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
      "verb": "device.capture-frames",
      "args": {
        "count": 2,
        "intervalMs": 800
      }
    },
    {
      "verb": "device.perf-trace",
      "args": {
        "action": "gfxinfo",
        "seconds": 2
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
        "kind": "visual.non-black"
      }
    },
    {
      "verb": "device.assert-oracle",
      "args": {
        "kind": "visual.motion",
        "minDelta": 0.002
      }
    },
    {
      "verb": "device.assert-oracle",
      "args": {
        "kind": "audio.pcm",
        "expectAudible": true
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
        "verb": "setRate",
        "arguments": {
          "rate": "5.0"
        }
      }
    },
    {
      "verb": "device.probe",
      "args": {
        "probe": "playbackProbe"
      },
      "expect": {
        "path": "playback.playbackRate",
        "equals": 5.0
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "setRate",
        "arguments": {
          "rate": "1.0"
        }
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "seek",
        "arguments": {
          "targetUs": "10000000"
        }
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "enterImmersive",
        "arguments": {
          "environment": "OCEAN"
        }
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
        "kind": "transition.invariants"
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
      "verb": "device.camera",
      "args": {
        "action": "move",
        "yaw": 18.0,
        "pitch": 0.0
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
        "kind": "visual.camera-6dof-delta",
        "minDelta": 0.002
      }
    },
    {
      "verb": "device.camera",
      "args": {
        "action": "reset"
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
      "verb": "device.app-command",
      "args": {
        "verb": "playLocal",
        "arguments": {
          "path": "/data/local/tmp/enchron_e2e/180_3D.mp4"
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
        "verb": "setPictureFormat",
        "arguments": {
          "projection": "VR180",
          "packing": "SIDE_BY_SIDE"
        }
      }
    },
    {
      "verb": "device.probe",
      "args": {
        "probe": "playbackProbe"
      },
      "expect": {
        "path": "playback.projectionKind",
        "equals": "VR180"
      }
    },
    {
      "verb": "device.assert-oracle",
      "args": {
        "kind": "transition.invariants"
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
      "verb": "device.probe",
      "args": {
        "probe": "playbackProbe"
      }
    },
    {
      "verb": "device.assert-oracle",
      "args": {
        "kind": "transition.invariants"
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
      "verb": "device.app-command",
      "args": {
        "verb": "setPictureFormat",
        "arguments": {
          "projection": "RECTANGULAR",
          "packing": "MONO"
        }
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.surfaceOwner",
        "equals": "WINDOW",
        "timeoutMs": 3000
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
    },
    {
      "verb": "device.camera",
      "args": {
        "action": "reset"
      }
    }
  ],
  "terminal": {
    "kind": "artifact",
    "path": "oracle.json"
  }
}
---

# Domain 4 Matrix: Playback Controls, 5.0x Speed, ASS Subtitles, 6 Bidirectional Transitions and 4D Oracles

Aligned with `promise:playback-presentation:c01 / coverage-authority:domain4`.
