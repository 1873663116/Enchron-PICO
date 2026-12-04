---
{
  "id": "catalog-format-coverage-audio-retirement-on-failure",
  "layer": 3,
  "requires": [
    "python",
    "emulator"
  ],
  "role": "catalog",
  "pace": "catalog",
  "cases": [
    {
      "key": "open",
      "start": 1
    },
    {
      "key": "prewarm",
      "start": 2
    },
    {
      "key": "playback",
      "start": 3
    },
    {
      "key": "seek",
      "start": 4
    },
    {
      "key": "renderer",
      "start": 5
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
        "verb": "snapshot",
        "arguments": {
          "operation": "operation:evidence.structural-test@1"
        }
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "snapshot",
        "arguments": {
          "operation": "operation:evidence.structural-test@1"
        }
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "snapshot",
        "arguments": {
          "operation": "operation:evidence.structural-test@1"
        }
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "snapshot",
        "arguments": {
          "operation": "operation:evidence.structural-test@1"
        }
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "snapshot",
        "arguments": {
          "operation": "operation:evidence.structural-test@1"
        }
      }
    }
  ],
  "terminal": {
    "kind": "artifact",
    "path": "app-command.json"
  }
}
---

# 音轨失败范围：打开时撤轨，其余阶段整场失败

Source scenario: `scenario:format-coverage:audio-retirement-on-failure`
