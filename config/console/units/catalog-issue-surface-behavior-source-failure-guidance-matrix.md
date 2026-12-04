---
{
  "id": "catalog-issue-surface-behavior-source-failure-guidance-matrix",
  "layer": 3,
  "requires": [
    "python",
    "emulator"
  ],
  "role": "catalog",
  "pace": "catalog",
  "cases": [
    {
      "key": "credentials-rejected",
      "start": 1
    },
    {
      "key": "server-unreachable",
      "start": 11
    },
    {
      "key": "invalid-address",
      "start": 21
    },
    {
      "key": "requires-https",
      "start": 31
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
        "text": "Failure Matrix credentials-rejected"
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
      "verb": "device.snapshot",
      "args": {}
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
        "text": "Failure Matrix server-unreachable"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "typeText",
        "identifier": "FileBrowsing-SourceConnection-webDAV-address",
        "text": "result://call:issue-surface-behavior:source-failure-guidance-matrix:11/unreachableAddress"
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
      "verb": "device.snapshot",
      "args": {}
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
        "text": "Failure Matrix invalid-address"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "typeText",
        "identifier": "FileBrowsing-SourceConnection-webDAV-address",
        "text": "result://call:issue-surface-behavior:source-failure-guidance-matrix:21/missingPathAddress"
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
      "verb": "device.snapshot",
      "args": {}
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
        "text": "Failure Matrix requires-https"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "typeText",
        "identifier": "FileBrowsing-SourceConnection-webDAV-address",
        "text": "result://call:issue-surface-behavior:source-failure-guidance-matrix:31/httpAddress"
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

# 凭据、主机与地址失败给出可区分下一步

Source scenario: `scenario:issue-surface-behavior:source-failure-guidance-matrix`
