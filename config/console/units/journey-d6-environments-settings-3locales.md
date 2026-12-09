---
{
  "id": "journey-d6-environments-settings-3locales",
  "layer": 3,
  "requires": [
    "python",
    "emulator"
  ],
  "role": "user-journey",
  "pace": "scenario",
  "cases": [
    {
      "key": "env-settings-3loc",
      "start": 1
    }
  ],
  "actions": [
    {
      "verb": "device.session.ensure",
      "args": {
        "lane": "simulator",
        "verifySha256": true
      }
    },
    {
      "verb": "device.home",
      "args": {
        "clean": true
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_environments_07437c",
        "role": "Button"
      }
    },
    {
      "verb": "device.capture-frames",
      "args": {
        "count": 1,
        "intervalMs": 200
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_dark_mode_df8c7c",
        "role": "Button"
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "preferences.tidalAppearance",
        "equals": "DARK",
        "timeoutMs": 3000
      }
    },
    {
      "verb": "device.capture-frames",
      "args": {
        "count": 1,
        "intervalMs": 200
      }
    },
    {
      "verb": "device.assert-oracle",
      "args": {
        "kind": "visual.motion",
        "minDelta": 0.002
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_minimize_environments_c03ab8",
        "role": "Button"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_restore_environments_49c469",
        "role": "Button"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_settings_74a883",
        "role": "Button"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_moonlight_791916"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_playback_behavior_908dcc",
        "role": "Button"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_storage_privacy_547547",
        "role": "Button"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_clear_all_ddceb7",
        "role": "Button"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_developer_3fb7b3",
        "role": "Button"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_about_4efca0",
        "role": "Button"
      }
    },
    {
      "verb": "app.relaunch",
      "args": {}
    },
    {
      "verb": "device.probe",
      "args": {
        "probe": "playbackProbe"
      },
      "expect": {
        "path": "preferences.tidalAppearance",
        "equals": "DARK"
      }
    },
    {
      "verb": "device.probe",
      "args": {
        "probe": "playbackProbe"
      },
      "expect": {
        "path": "preferences.moonlightEnabled",
        "equals": true
      }
    },
    {
      "verb": "device.set-locale",
      "args": {
        "locale": "zh-CN",
        "relaunch": true
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_settings_74a883",
        "role": "Button"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_files_abc7e9",
        "role": "Button"
      }
    },
    {
      "verb": "device.set-locale",
      "args": {
        "locale": "de",
        "relaunch": true
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_settings_74a883",
        "role": "Button"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_files_abc7e9",
        "role": "Button"
      }
    },
    {
      "verb": "device.set-locale",
      "args": {
        "locale": "en",
        "relaunch": true
      }
    },
    {
      "verb": "device.snapshot",
      "args": {}
    },
    {
      "verb": "device.probe",
      "args": {
        "probe": "playbackProbe"
      }
    },
    {
      "verb": "device.capture-frames",
      "args": {
        "count": 1,
        "intervalMs": 200
      }
    },
    {
      "verb": "device.perf-trace",
      "args": {
        "action": "gfxinfo",
        "seconds": 3
      }
    },
    {
      "verb": "device.assert-oracle",
      "args": {
        "kind": "visual.non-black"
      }
    },
    {
      "verb": "device.assert-oracle",
      "args": {
        "kind": "semantics.hygiene"
      }
    },
    {
      "verb": "device.assert-oracle",
      "args": {
        "kind": "perf.smoothness"
      }
    }
  ],
  "teardown": [
    {
      "verb": "device.set-locale",
      "args": {
        "locale": "en",
        "relaunch": true
      }
    }
  ],
  "terminal": {
    "kind": "artifact",
    "path": "oracle.json"
  }
}
---

# Domain 6 Journey: Environments Visual Delta, Settings Persistence Across Relaunch, 3 Locales and Runtime Audit

Aligned with `promise:environments-and-settings:c01 / coverage-authority:domain6`.
