---
{
  "id": "journey-smoke-core-loop",
  "layer": 3,
  "requires": [
    "python",
    "emulator"
  ],
  "role": "user-journey",
  "pace": "scenario",
  "cases": [
    {
      "key": "smoke",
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
        "stringKey": "str:str_files_abc7e9",
        "role": "Button"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:pico_toggle_sidebar",
        "role": "Button"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:pico_toggle_sidebar",
        "role": "Button"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_list_view_5d8c3e"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_grid_view_47da4e"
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
        "stringKey": "str:str_environments_07437c",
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
        "action": "gfxinfo"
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
  "terminal": {
    "kind": "artifact",
    "path": "oracle.json"
  }
}
---

# Smoke Journey: Core Navigation, View Modes, Environments and Multi-Modal Oracles

Aligned with `promise:clean-state-playback:c01 / coverage-authority:smoke`.
