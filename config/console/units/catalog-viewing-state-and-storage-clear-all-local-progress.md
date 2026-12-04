---
{
  "id": "catalog-viewing-state-and-storage-clear-all-local-progress",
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
      "verb": "device.stage-media",
      "args": {
        "source": "testmedia:TestVectors/Enchron/PlaybackBehavior/viewing-storage-16m01s.mp4",
        "target": "/data/local/tmp/enchron_e2e/viewing-storage-16m01s.mp4"
      }
    },
    {
      "verb": "device.stage-media",
      "args": {
        "source": "testmedia:TestVectors/Enchron/PlaybackBehavior/viewing-storage-16m01s-b.mp4",
        "target": "/data/local/tmp/enchron_e2e/viewing-storage-16m01s-b.mp4"
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "playLocal",
        "arguments": {
          "path": "/data/local/tmp/enchron_e2e/viewing-storage-16m01s.mp4"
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
      "verb": "device.app-command",
      "args": {
        "verb": "playLocal",
        "arguments": {
          "path": "/data/local/tmp/enchron_e2e/viewing-storage-16m01s-b.mp4"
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
        "verb": "seek",
        "arguments": {
          "positionMillionths": 997000,
          "summonControls": true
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

# Playback Progress 清除全部本地观看状态

Source scenario: `scenario:viewing-state-and-storage:clear-all-local-progress`
