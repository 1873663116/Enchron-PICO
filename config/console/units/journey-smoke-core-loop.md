---
{
  "id": "journey-smoke-core-loop",
  "layer": 3,
  "requires": [
    "python",
    "emulator"
  ],
  "role": "user-journey",
  "pace": "scenario",
  "cases": [
    {
      "key": "smoke",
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
      "verb": "device.home",
      "args": {
        "clean": true
      }
    },
    {
      "verb": "device.mock-service",
      "args": {
        "provider": "webdav",
        "action": "start",
        "recipe": "healthy"
      },
      "capture": {
        "url": "davUrl"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_files_abc7e9",
        "role": "Button"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_more_source_actions_f3b507",
        "role": "Button"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:pico_webdav"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "replaceText",
        "stringKey": "str:pico_webdav_address_placeholder",
        "index": 1,
        "text": "$davUrl"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "typeText",
        "stringKey": "str:str_username_e3b89e",
        "index": 2,
        "text": "enchron"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "typeText",
        "stringKey": "str:str_password_e7cf3e",
        "index": 3,
        "text": "enchron-test"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_connect_1a2303",
        "role": "Button"
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "files.entriesCount",
        "gte": 1,
        "timeoutMs": 5000
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "label": "sample.mp4"
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.decodedVideoFrames",
        "mode": "settle",
        "timeoutMs": 5000
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:pico_pause"
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.status",
        "equals": "PAUSED",
        "timeoutMs": 3000
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_dock_49c1e2"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_quiet_c0ebb7"
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.presentation",
        "equals": "DOCKED",
        "timeoutMs": 4000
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
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:pico_play"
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
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.decodedVideoFrames",
        "mode": "settle",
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
        "expectPresentation": "DOCKED"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:pico_pause"
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.status",
        "equals": "PAUSED",
        "timeoutMs": 3000
      }
    },
    {
      "verb": "device.runtime-audit",
      "args": {}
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
      "verb": "device.camera",
      "args": {
        "action": "reset"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_return_to_window_ac5e7e"
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.presentation",
        "equals": "WINDOW",
        "timeoutMs": 4000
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
      "verb": "device.assert-oracle",
      "args": {
        "kind": "visual.camera-6dof-delta",
        "minDelta": 0.002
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
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:pico_play"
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
      "verb": "device.capture-frames",
      "args": {
        "count": 2,
        "intervalMs": 1000
      }
    },
    {
      "verb": "device.probe",
      "args": {
        "probe": "playbackProbe"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_close_7d9eb7"
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.isActive",
        "equals": false,
        "timeoutMs": 4000
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "viewingStateCount",
        "gte": 1,
        "timeoutMs": 3000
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
      "verb": "device.snapshot",
      "args": {}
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
        "minDelta": 0.001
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
      "verb": "device.assert-oracle",
      "args": {
        "kind": "semantics.hygiene"
      }
    }
  ],
  "teardown": [
    {
      "verb": "device.mock-service",
      "args": {
        "provider": "webdav",
        "action": "stop"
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

# Smoke Journey: Pure-UI Browse, Playback, Controls, Immersive 6DoF and Resume Storage

Aligned with `promise:clean-state-playback:c01 / coverage-authority:smoke`.
