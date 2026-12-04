---
{
  "id": "catalog-presentation-tour-window-docked-round-trip",
  "layer": 3,
  "requires": [
    "python",
    "emulator"
  ],
  "role": "catalog",
  "pace": "catalog",
  "cases": [
    {
      "key": "default",
      "start": 1
    }
  ],
  "actions": [
    {
      "verb": "device.session.ensure",
      "args": {
        "lane": "simulator"
      }
    },
    {
      "verb": "app.relaunch",
      "args": {}
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "selectTab",
        "arguments": {
          "tab": "files"
        }
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "playLocal",
        "arguments": {
          "path": "/data/local/tmp/enchron_e2e/sdr-bframe-multiaudio-avsync-120s.mp4"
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
        "verb": "armTransitionTrace",
        "arguments": {}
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
      "verb": "device.app-command",
      "args": {
        "verb": "exitImmersive",
        "arguments": {}
      }
    },
    {
      "verb": "device.probe",
      "args": {
        "probe": "transitionTraceFetch"
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "disarmTransitionTrace",
        "arguments": {}
      }
    },
    {
      "verb": "device.snapshot",
      "args": {}
    }
  ],
  "terminal": {
    "kind": "artifact",
    "path": "hierarchy.json"
  }
}
---

# Window 与 Docked 双向切换

Source scenario: `scenario:presentation-tour:window-docked-round-trip`
