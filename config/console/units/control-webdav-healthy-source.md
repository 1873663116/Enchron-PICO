---
{
  "id": "control-webdav-healthy-source",
  "layer": 3,
  "requires": [
    "python",
    "emulator"
  ],
  "role": "control",
  "pace": "scenario",
  "cases": [
    {
      "key": "healthy",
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
        "name": "control-dav-healthy",
        "recipe": "healthy",
        "expectFailure": false
      },
      "expect": {
        "path": "commandResult.entryCount",
        "equals": 1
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

# Control: Healthy FaultableWebDAV PROPFIND Listing

Aligned contract: `scenario:webdav-source-lifecycle:webdav-browse-and-open / promise:remote-source-connection:c01`
