---
{
  "id": "surface-parity-tour",
  "layer": 3,
  "requires": [
    "python",
    "emulator"
  ],
  "role": "audit",
  "pace": "scenario",
  "cases": [
    {
      "key": "browse-navigation",
      "start": 1
    },
    {
      "key": "settings-categories",
      "start": 10
    },
    {
      "key": "issue-surface",
      "start": 23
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
        "verb": "selectTab",
        "arguments": {
          "tab": "emby"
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
        "verb": "selectTab",
        "arguments": {
          "tab": "moonlight"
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
        "verb": "selectTab",
        "arguments": {
          "tab": "environments"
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
        "verb": "selectTab",
        "arguments": {
          "tab": "settings"
        }
      }
    },
    {
      "verb": "device.snapshot",
      "args": {}
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "identifier": "SettingsCategory_GENERAL"
      }
    },
    {
      "verb": "device.snapshot",
      "args": {}
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "identifier": "SettingsCategory_PLAYBACK"
      }
    },
    {
      "verb": "device.snapshot",
      "args": {}
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "identifier": "SettingsCategory_MOONLIGHT"
      }
    },
    {
      "verb": "device.snapshot",
      "args": {}
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "identifier": "SettingsCategory_STORAGE"
      }
    },
    {
      "verb": "device.snapshot",
      "args": {}
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "identifier": "SettingsCategory_DEVELOPER"
      }
    },
    {
      "verb": "device.snapshot",
      "args": {}
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "identifier": "SettingsCategory_ABOUT"
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "simulateCertChanged",
        "arguments": {
          "host": "surface-audit.invalid",
          "previousFingerprint": "sha256:aaa",
          "observedFingerprint": "sha256:bbb"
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
        "verb": "dismissIssue",
        "arguments": {}
      }
    },
    {
      "verb": "device.snapshot",
      "args": {}
    }
  ],
  "teardown": [
    {
      "verb": "device.app-command",
      "args": {
        "verb": "dismissIssue",
        "arguments": {}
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
    }
  ],
  "terminal": {
    "kind": "artifact",
    "path": "hierarchy.json",
    "schema": "enchron.console.hierarchy@1"
  }
}
---

# Surface Parity Tour

Traverses primary navigation tabs (`FilesBrowserScreen`, `MediaServerScreen`, `GameStreamingScreen`, `EnvironmentsGalleryScreen`, `SettingsScreen`), every `SettingsCategory_*` pane, and the typed issue surface (`PlaybackIssueBanner_ServerCertificateChanged`) to capture runtime Compose semantics (`hierarchy.json`) for Signal 3 verification against `config/upstream/surfaces.json` (while Spatial SDK attachment/entity contracts remain verified independently via `.pico/accessibility/contract.json` and `pico_console.py contract audit`).
