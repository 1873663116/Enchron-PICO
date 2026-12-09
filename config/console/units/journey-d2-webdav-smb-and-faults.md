---
{
  "id": "journey-d2-webdav-smb-and-faults",
  "layer": 3,
  "requires": [
    "python",
    "emulator"
  ],
  "role": "user-journey",
  "pace": "scenario",
  "cases": [
    {
      "key": "webdav-smb-ui",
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
        "provider": "webdav",
        "action": "start",
        "recipe": "healthy"
      },
      "capture": {
        "url": "davUrl"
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
        "stringKey": "str:str_more_source_actions_f3b507",
        "role": "Button"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:pico_webdav"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "typeText",
        "stringKey": "str:pico_webdav_address_placeholder",
        "index": 1,
        "text": "://bad-url"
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
      "verb": "device.command",
      "args": {
        "action": "replaceText",
        "stringKey": "str:pico_webdav_address_placeholder",
        "index": 1,
        "text": "$davUrl"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "typeText",
        "stringKey": "str:str_username_e3b89e",
        "index": 2,
        "text": "enchron"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "typeText",
        "stringKey": "str:str_password_e7cf3e",
        "index": 3,
        "text": "enchron-test"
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
        "field": "files.sourcesCount",
        "equals": 1,
        "timeoutMs": 4000
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "files.entriesCount",
        "gte": 1,
        "timeoutMs": 4000
      }
    },
    {
      "verb": "device.mock-service",
      "args": {
        "provider": "webdav",
        "action": "fault",
        "recipe": "http-404"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_more_source_actions_f3b507",
        "role": "Button"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_refresh_0e9161"
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.activeIssueCode",
        "equals": "SourceUnavailable",
        "timeoutMs": 4000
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
      "verb": "device.assert-oracle",
      "args": {
        "kind": "semantics.hygiene",
        "expectedIssueCode": "SourceUnavailable"
      }
    },
    {
      "verb": "device.mock-service",
      "args": {
        "provider": "webdav",
        "action": "fault",
        "recipe": "healthy"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_more_source_actions_f3b507",
        "role": "Button"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_refresh_0e9161"
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "files.entriesCount",
        "gte": 1,
        "timeoutMs": 4000
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_more_source_actions_f3b507",
        "role": "Button"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:pico_smb"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "typeText",
        "stringKey": "str:pico_smb_address_placeholder",
        "index": 1,
        "text": "smb://127.0.0.1:99999/Media"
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
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_cancel_19766e",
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
      "verb": "device.assert-oracle",
      "args": {
        "kind": "visual.non-black"
      }
    }
  ],
  "teardown": [
    {
      "verb": "device.mock-service",
      "args": {
        "provider": "webdav",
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

# Domain 2 Journey: WebDAV and SMB Pure-UI Sheets, Validation and Fault Injection

Aligned with `promise:remote-sources:c01 / coverage-authority:domain2`.
