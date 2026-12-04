---
{
  "id": "catalog-local-media-lifecycle-audio-track-switch-same-session",
  "layer": 3,
  "requires": [
    "python",
    "emulator"
  ],
  "role": "catalog",
  "pace": "catalog",
  "cases": [
    {
      "key": "unique-label",
      "start": 1
    },
    {
      "key": "duplicate-label-index-0",
      "start": 5
    },
    {
      "key": "duplicate-label-index-1",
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
      "verb": "device.stage-media",
      "args": {
        "source": "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-duplicate-label-audio-30s.mkv",
        "target": "/data/local/tmp/enchron_e2e/sdr-bframe-duplicate-label-audio-30s.mkv"
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "playLocal",
        "arguments": {
          "path": "/data/local/tmp/enchron_e2e/sdr-bframe-duplicate-label-audio-30s.mkv"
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
      "verb": "device.probe",
      "args": {
        "probe": "playbackProbe"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap"
      }
    },
    {
      "verb": "device.probe",
      "args": {
        "probe": "audioOutputProbe"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap"
      }
    },
    {
      "verb": "device.probe",
      "args": {
        "probe": "audioOutputProbe"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap"
      }
    },
    {
      "verb": "device.probe",
      "args": {
        "probe": "audioOutputProbe"
      }
    }
  ],
  "terminal": {
    "kind": "artifact",
    "path": "probe.json"
  }
}
---

# 同名与跨编码音轨在同一会话切换

Source scenario: `scenario:local-media-lifecycle:audio-track-switch-same-session`
