---
{
  "id": "catalog-presentation-tour-format-application-route",
  "layer": 3,
  "requires": [
    "python",
    "emulator"
  ],
  "role": "catalog",
  "pace": "catalog",
  "cases": [
    {
      "key": "panoramic-to-portal",
      "start": 1
    },
    {
      "key": "flat-to-window",
      "start": 9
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
        "verb": "armTransitionTrace",
        "arguments": {}
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "setPictureFormat",
        "arguments": {
          "deadlineSeconds": 30,
          "projection": "equirectangular180",
          "stereoLayout": "mono"
        }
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
        "verb": "setPictureFormat",
        "arguments": {
          "deadlineSeconds": 30,
          "projection": "flat",
          "stereoLayout": "mono"
        }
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
    }
  ],
  "terminal": {
    "kind": "artifact",
    "path": "app-command.json"
  }
}
---

# 格式应用按 Flat 或全景投影路由

Source scenario: `scenario:presentation-tour:format-application-route`
