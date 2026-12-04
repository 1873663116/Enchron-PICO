---
{
  "id": "control-sdr-playback-and-srt",
  "layer": 3,
  "requires": [
    "python",
    "emulator"
  ],
  "role": "control",
  "pace": "scenario",
  "cases": [
    {
      "key": "sdr-srt",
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
      "verb": "device.stage-media",
      "args": {
        "source": "builtin:gen-ext-srt",
        "target": "/data/local/tmp/enchron_e2e/enchron_test_sub.srt"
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
        "timeoutMs": 3000
      }
    },
    {
      "verb": "device.probe",
      "args": {
        "probe": "audioOutputProbe"
      },
      "expect": {
        "path": "audioMeter.audible",
        "equals": true
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "addExternalSubtitle",
        "arguments": {
          "path": "/data/local/tmp/enchron_e2e/enchron_test_sub.srt",
          "format": "srt"
        }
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
        "path": "playback.subtitleTrackCount",
        "equals": 1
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

# Control: Flat SDR Playback, Audio PCM Meter, and External SRT

Aligned contract: `scenario:local-media-lifecycle:clean-flat-playback-main-gate / promise:clean-state-playback:c01`
