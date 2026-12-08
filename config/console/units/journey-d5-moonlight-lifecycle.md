---
{
  "id": "journey-d5-moonlight-lifecycle",
  "layer": 3,
  "requires": [
    "python",
    "emulator"
  ],
  "role": "user-journey",
  "pace": "scenario",
  "cases": [
    {
      "key": "moonlight-ui",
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
      "verb": "device.mock-service",
      "args": {
        "provider": "moonlight",
        "action": "start",
        "recipe": "healthy",
        "paired": false
      },
      "capture": {
        "port": "mlPort"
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
        "stringKey": "str:str_moonlight_791916",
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
    }
  ],
  "teardown": [
    {
      "verb": "device.mock-service",
      "args": {
        "provider": "moonlight",
        "action": "stop"
      }
    }
  ],
  "terminal": {
    "kind": "artifact",
    "path": "oracle.json"
  }
}
---

# Domain 5 Journey: Moonlight Tab Enablement, Host Add Validation and MockSunshine Probe

Aligned with `promise:moonlight-streaming:c01 / coverage-authority:domain5`.
