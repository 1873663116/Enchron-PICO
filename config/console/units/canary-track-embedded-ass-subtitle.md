---
{
  "id": "canary-track-embedded-ass-subtitle",
  "layer": 3,
  "requires": [
    "python",
    "emulator"
  ],
  "role": "canary",
  "pace": "scenario",
  "cases": [
    {
      "key": "ass-render",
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
        "timeoutMs": 2500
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
        "timeoutMs": 2000
      }
    },
    {
      "verb": "device.capture-frames",
      "args": {
        "count": 1,
        "intervalMs": 300
      }
    },
    {
      "verb": "device.probe",
      "args": {
        "probe": "playbackProbe"
      },
      "expect": {
        "path": "playback.subtitleOutcome",
        "equals": "PRODUCING"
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
    }
  ],
  "terminal": {
    "kind": "artifact",
    "path": "probe.json"
  }
}
---

# Canary: Embedded ASS Subtitle Rendering

Aligned contract: `scenario:local-media-lifecycle:subtitle-switch-and-off / promise:track-selection:c04`
