---
{
  "id": "catalog-viewing-state-and-storage-remote-index-reused-on-second-open",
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
      "verb": "device.app-command",
      "args": {
        "verb": "clearArtwork",
        "arguments": {}
      }
    },
    {
      "verb": "device.viewing-storage",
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
      "verb": "device.command",
      "args": {
        "action": "tap"
      }
    },
    {
      "verb": "device.snapshot",
      "args": {}
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "playLocal",
        "arguments": {
          "path": "/data/local/tmp/enchron_e2e/sdr-bframe-multiaudio-avsync-30s.mp4"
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
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.positionUs",
        "mode": "settle",
        "timeoutMs": 3000
      }
    },
    {
      "verb": "device.viewing-storage",
      "args": {}
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap"
      }
    },
    {
      "verb": "device.viewing-storage",
      "args": {}
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap"
      }
    },
    {
      "verb": "device.snapshot",
      "args": {}
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "playLocal",
        "arguments": {
          "path": "/data/local/tmp/enchron_e2e/sdr-bframe-multiaudio-avsync-30s.mp4"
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
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.positionUs",
        "mode": "settle",
        "timeoutMs": 3000
      }
    },
    {
      "verb": "device.viewing-storage",
      "args": {}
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

# 远程文件第二次打开复用容器索引

Source scenario: `scenario:viewing-state-and-storage:remote-index-reused-on-second-open`
