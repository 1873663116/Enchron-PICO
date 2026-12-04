---
{
  "id": "control-viewing-state-and-transition-trace",
  "layer": 3,
  "requires": [
    "python",
    "emulator"
  ],
  "role": "control",
  "pace": "scenario",
  "cases": [
    {
      "key": "viewing-and-trace",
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
      "verb": "device.stage-media",
      "args": {
        "source": "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-30s.mp4",
        "target": "/data/local/tmp/enchron_e2e/sdr_multiaudio.mp4"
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
        "verb": "armTransitionTrace",
        "arguments": {}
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
        "timeoutMs": 2500
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "seek",
        "arguments": {
          "targetUs": "12000000"
        }
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.positionUs",
        "mode": "settle",
        "timeoutMs": 2000
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "stopPlayback",
        "arguments": {}
      }
    },
    {
      "verb": "device.viewing-storage",
      "args": {},
      "expect": {
        "path": "viewingStateCount",
        "equals": 1
      }
    }
  ],
  "terminal": {
    "kind": "artifact",
    "path": "viewing-storage.json"
  }
}
---

# Control: Viewing State Persistence and Transition Trace

Aligned contract: `scenario:viewing-state-and-storage:exit-saves-position / promise:viewing-state:c01`
