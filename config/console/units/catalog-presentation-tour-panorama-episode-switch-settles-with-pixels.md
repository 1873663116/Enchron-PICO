---
{
  "id": "catalog-presentation-tour-panorama-episode-switch-settles-with-pixels",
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
        "verb": "setPictureFormat",
        "arguments": {
          "deadlineSeconds": 30,
          "projection": "equirectangular180",
          "stereoLayout": "mono",
          "summonControls": true
        }
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "enterImmersive",
        "arguments": {
          "environment": "VOID"
        }
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap"
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "snapshot",
        "arguments": {
          "operation": "operation:harness.assert-channels@2"
        }
      }
    },
    {
      "verb": "device.snapshot",
      "args": {}
    },
    {
      "verb": "device.capture-frames",
      "args": {
        "count": 3,
        "intervalMs": 1000
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "exitImmersive",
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

# Panorama 内切换剧集后以像素证明落地

Source scenario: `scenario:presentation-tour:panorama-episode-switch-settles-with-pixels`
