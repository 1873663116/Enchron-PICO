---
{
  "id": "catalog-network-resilience-recoverable-read-resumes-from-checkpoint",
  "layer": 3,
  "requires": [
    "python",
    "emulator"
  ],
  "role": "catalog",
  "pace": "catalog",
  "cases": [
    {
      "key": "single-read-failure",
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
        "verb": "selectTab",
        "arguments": {
          "tab": "files"
        }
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
      "verb": "device.probe",
      "args": {
        "probe": "playbackProbe"
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "snapshot",
        "arguments": {
          "operation": "operation:host.preflight@1"
        }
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
      "verb": "device.probe",
      "args": {
        "probe": "playbackProbe"
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "snapshot",
        "arguments": {
          "operation": "operation:host.preflight@1"
        }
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
    }
  ],
  "terminal": {
    "kind": "artifact",
    "path": "hierarchy.json"
  }
}
---

# 可恢复读失败与流结束分离

Source scenario: `scenario:network-resilience:recoverable-read-resumes-from-checkpoint`
