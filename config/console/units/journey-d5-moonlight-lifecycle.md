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
        "paired": true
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
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "preferences.moonlightEnabled",
        "equals": true,
        "timeoutMs": 3000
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
        "stringKey": "str:str_moonlight_791916",
        "role": "Button"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_entry_03c9fc",
        "role": "Button"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "typeText",
        "stringKey": "str:pico_host_ip_or_domain",
        "index": 0,
        "text": "127.0.0.1"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "replaceText",
        "stringKey": "str:pico_http_port_placeholder",
        "index": 1,
        "text": "99999"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_connect_1a2303",
        "role": "Button"
      }
    },
    {
      "verb": "device.probe",
      "args": {
        "probe": "playbackProbe"
      },
      "expect": {
        "path": "moonlight.hostsCount",
        "equals": 0
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "replaceText",
        "stringKey": "str:pico_http_port_placeholder",
        "index": 1,
        "text": "$mlPort"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_connect_1a2303",
        "role": "Button"
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "moonlight.hostsCount",
        "equals": 1,
        "timeoutMs": 5000
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "label": "MockSunshineHost"
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "moonlight.appsCount",
        "equals": 2,
        "timeoutMs": 6000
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

# Domain 5 Journey: Moonlight Tab Enablement, Stream Settings, Host Add and mTLS App List

Aligned with `promise:moonlight-streaming:c01 / coverage-authority:domain5`.
