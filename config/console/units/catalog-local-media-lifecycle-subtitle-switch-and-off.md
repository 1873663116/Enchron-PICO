---
{
  "id": "catalog-local-media-lifecycle-subtitle-switch-and-off",
  "layer": 3,
  "requires": [
    "python",
    "emulator"
  ],
  "role": "catalog",
  "pace": "catalog",
  "cases": [
    {
      "key": "embedded-text",
      "start": 1
    },
    {
      "key": "embedded-bitmap",
      "start": 4
    },
    {
      "key": "off",
      "start": 7
    },
    {
      "key": "restore",
      "start": 10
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
      "verb": "device.stage-media",
      "args": {
        "source": "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-subtitles-30s.mkv",
        "target": "/data/local/tmp/enchron_e2e/sdr-bframe-multiaudio-subtitles-30s.mkv"
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "playLocal",
        "arguments": {
          "path": "/data/local/tmp/enchron_e2e/sdr-bframe-multiaudio-subtitles-30s.mkv"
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
      "verb": "device.command",
      "args": {
        "action": "tap"
      }
    },
    {
      "verb": "device.capture-frames",
      "args": {
        "count": 3,
        "intervalMs": 1000
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap"
      }
    },
    {
      "verb": "device.capture-frames",
      "args": {
        "count": 3,
        "intervalMs": 1000
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap"
      }
    },
    {
      "verb": "device.capture-frames",
      "args": {
        "count": 3,
        "intervalMs": 1000
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap"
      }
    },
    {
      "verb": "device.capture-frames",
      "args": {
        "count": 3,
        "intervalMs": 1000
      }
    }
  ],
  "terminal": {
    "kind": "artifact",
    "path": "frames.json"
  }
}
---

# 字幕切换、关闭与恢复

Source scenario: `scenario:local-media-lifecycle:subtitle-switch-and-off`
