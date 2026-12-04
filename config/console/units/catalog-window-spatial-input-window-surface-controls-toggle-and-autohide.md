---
{
  "id": "catalog-window-spatial-input-window-surface-controls-toggle-and-autohide",
  "layer": 3,
  "requires": [
    "python",
    "emulator"
  ],
  "role": "catalog",
  "pace": "catalog",
  "cases": [
    {
      "key": "three-toggle-sequence-and-autohide",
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
      "verb": "device.app-command",
      "args": {
        "verb": "playLocal",
        "arguments": {
          "path": "/data/local/tmp/enchron_e2e/sdr-bframe-multiaudio-avsync-120s.mp4"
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
      "verb": "device.app-command",
      "args": {
        "verb": "snapshot",
        "arguments": {
          "operation": "operation:input.device-hub-pinch@2"
        }
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "snapshot",
        "arguments": {
          "operation": "operation:input.device-hub-pinch@2"
        }
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "snapshot",
        "arguments": {
          "operation": "operation:input.device-hub-pinch@2"
        }
      }
    },
    {
      "verb": "device.viewing-storage",
      "args": {}
    }
  ],
  "terminal": {
    "kind": "artifact",
    "path": "viewing-storage.json"
  }
}
---

# 窗口空间输入切换并自动隐藏控件

Source scenario: `scenario:window-spatial-input:window-surface-controls-toggle-and-autohide`
