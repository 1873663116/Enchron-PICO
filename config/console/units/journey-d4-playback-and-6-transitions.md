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
      "verb": "device.stage-media",
      "args": {
        "source": "testmedia:Samples/Spatial/Stereo180/Apple-Streaming-Examples/APMP-180-example.mp4",
        "target": "/data/local/tmp/enchron_e2e/APMP-180-example.mp4"
      }
    },
    {
      "verb": "device.stage-media",
      "args": {
        "source": "builtin:gen-ass-mkv",
        "target": "/data/local/tmp/enchron_e2e/enchron_gen_ass.mkv"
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
        "seconds": 3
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
        "verb": "seek",
        "arguments": {
          "targetUs": "0"
        }
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "seek",
        "arguments": {
          "targetUs": "18000000"
        }
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "seek",
        "arguments": {
          "targetUs": "4000000"
        }
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "seek",
        "arguments": {
          "targetUs": "6000000"
        }
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "seek",
        "arguments": {
          "targetUs": "14000000"
        }
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "seek",
        "arguments": {
          "targetUs": "9000000"
        }
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "seek",
        "arguments": {
          "targetUs": "20000000"
        }
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "seek",
        "arguments": {
          "targetUs": "11000000"
        }
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.status",
        "equals": "RUNNING",
        "timeoutMs": 3000
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "pause",
        "arguments": {}
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "seek",
        "arguments": {
          "targetUs": "8000000"
        }
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "stepFrames",
        "arguments": {
          "delta": "1"
        }
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "stepFrames",
        "arguments": {
          "delta": "-1"
        }
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "play",
        "arguments": {}
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "seek",
        "arguments": {
          "targetUs": "29500000"
        }
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "seek",
        "arguments": {
          "targetUs": "5000000"
        }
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
        "kind": "transition.invariants",
        "expectPresentation": "DOCKED"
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
          "path": "/data/local/tmp/enchron_e2e/enchron_gen_ass.mkv"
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
        "verb": "selectSubtitle",
        "arguments": {
          "streamIndex": "-1"
        }
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "pause",
        "arguments": {}
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "seek",
        "arguments": {
          "targetUs": "2000000"
        }
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "hideControls",
        "arguments": {}
      }
    },
    {
      "verb": "device.capture-frames",
      "args": {
        "count": 1,
        "intervalMs": 400
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "selectSubtitle",
        "arguments": {
          "streamIndex": "2"
        }
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.subtitleOutcome",
        "equals": "PRODUCING",
        "mode": "settle",
        "timeoutMs": 2500
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "hideControls",
        "arguments": {}
      }
    },
    {
      "verb": "device.capture-frames",
      "args": {
        "count": 1,
        "intervalMs": 400
      }
    },
    {
      "verb": "device.assert-oracle",
      "args": {
        "kind": "visual.subtitle-roi",
        "expectVisible": true,
        "minDelta": 0.0015
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "selectSubtitle",
        "arguments": {
          "streamIndex": "-1"
        }
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "hideControls",
        "arguments": {}
      }
    },
    {
      "verb": "device.capture-frames",
      "args": {
        "count": 1,
        "intervalMs": 400
      }
    },
    {
      "verb": "device.assert-oracle",
      "args": {
        "kind": "visual.subtitle-roi",
        "expectVisible": true,
        "minDelta": 0.0015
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
        "kind": "transition.invariants",
        "expectPresentation": "PORTAL"
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "playLocal",
        "arguments": {
          "path": "/data/local/tmp/enchron_e2e/APMP-180-example.mp4"
        }
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.decodedVideoFrames",
        "mode": "settle",
        "timeoutMs": 4000
      }
    },
    {
      "verb": "device.probe",
      "args": {
        "probe": "playbackProbe"
      },
      "expect": {
        "path": "playback.presentation",
        "equals": "PORTAL"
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
      "verb": "device.probe",
      "args": {
        "probe": "playbackProbe"
      }
    },
    {
      "verb": "device.assert-oracle",
      "args": {
        "kind": "transition.invariants",
        "expectPresentation": "PANORAMA"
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
        "expectPresentation": "PORTAL"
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

# Domain 4 Matrix: 6 Seek Equivalence Classes, Subtitle ROI Oracle, 5.0x Speed, 6 Bidirectional Transitions and 4D Oracles

Aligned with `promise:playback-presentation:c01 / coverage-authority:domain4`.
