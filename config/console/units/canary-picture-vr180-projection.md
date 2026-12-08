---
{
  "id": "canary-picture-vr180-projection",
  "layer": 3,
  "requires": [
    "python",
    "emulator"
  ],
  "role": "canary",
  "pace": "scenario",
  "cases": [
    {
      "key": "vr180",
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
        "source": "testmedia:Samples/Spatial/Stereo180/Apple-Streaming-Examples/APMP-180-example.mp4",
        "target": "/data/local/tmp/enchron_e2e/APMP-180-example.mp4"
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
          "path": "/data/local/tmp/enchron_e2e/APMP-180-example.mp4"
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
        "equals": "VR180"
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

# Canary: VR180 Auto-Projection Detection

Aligned contract: `scenario:projection-and-stereo:panorama-coverage-angle / promise:picture-interpretation:c04`
