---
{
  "id": "canary-picture-360-projection",
  "layer": 3,
  "requires": [
    "python",
    "emulator"
  ],
  "role": "canary",
  "pace": "scenario",
  "cases": [
    {
      "key": "pano360",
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
        "source": "testmedia:Samples/Spatial/Panorama/Apple-Streaming-Examples/APMP-360-example.mp4",
        "target": "/data/local/tmp/enchron_e2e/APMP-360-example.mp4"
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
          "path": "/data/local/tmp/enchron_e2e/APMP-360-example.mp4"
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
        "path": "playback.projectionKind",
        "equals": "EQUIRECTANGULAR360"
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

# Canary: 360 Panorama Auto-Projection Detection

Aligned contract: `scenario:projection-and-stereo:panorama-coverage-angle / promise:picture-interpretation:c04`
