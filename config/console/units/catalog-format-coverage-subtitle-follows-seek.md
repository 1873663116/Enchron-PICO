---
{
  "id": "catalog-format-coverage-subtitle-follows-seek",
  "layer": 3,
  "requires": [
    "python",
    "emulator"
  ],
  "role": "catalog",
  "pace": "catalog",
  "cases": [
    {
      "key": "seek",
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

# 跳转之后字幕继续跟随

Source scenario: `scenario:format-coverage:subtitle-follows-seek`
