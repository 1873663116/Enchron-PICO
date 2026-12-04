---
{
  "id": "canary-remote-webdav-404-surface",
  "layer": 3,
  "requires": [
    "python",
    "emulator"
  ],
  "role": "canary",
  "pace": "scenario",
  "cases": [
    {
      "key": "http-404",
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
      "verb": "device.home",
      "args": {
        "clean": true
      }
    },
    {
      "verb": "device.connect-source",
      "args": {
        "provider": "webdav",
        "name": "canary-dav-404",
        "recipe": "http-404",
        "expectFailure": true
      },
      "expect": {
        "path": "commandResult.ok",
        "equals": false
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
      }
    }
  ],
  "terminal": {
    "kind": "artifact",
    "path": "probe.json"
  }
}
---

# Canary: WebDAV HTTP 404 Issue Surface

Aligned contract: `scenario:issue-surface-behavior:source-failure-guidance-matrix / promise:issue-surface:c02`
