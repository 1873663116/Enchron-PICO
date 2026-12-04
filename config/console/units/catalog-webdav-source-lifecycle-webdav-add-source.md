---
{
  "id": "catalog-webdav-source-lifecycle-webdav-add-source",
  "layer": 3,
  "requires": [
    "python",
    "emulator"
  ],
  "role": "catalog",
  "pace": "catalog",
  "cases": [
    {
      "key": "default",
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
          "operation": "operation:host.preflight@1"
        }
      }
    },
    {
      "verb": "device.home",
      "args": {
        "clean": true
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
      "verb": "device.command",
      "args": {
        "action": "typeText",
        "identifier": "FileBrowsing-SourceConnection-webDAV-name",
        "text": "Enchron Regression WebDAV"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "typeText",
        "identifier": "FileBrowsing-SourceConnection-webDAV-address"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "typeText",
        "identifier": "FileBrowsing-SourceConnection-webDAV-username"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "typeText",
        "identifier": "FileBrowsing-SourceConnection-webDAV-password"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap"
      }
    },
    {
      "verb": "device.viewing-storage",
      "args": {}
    },
    {
      "verb": "device.snapshot",
      "args": {}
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

# 通过产品表单添加 WebDAV 来源

Source scenario: `scenario:webdav-source-lifecycle:webdav-add-source`
