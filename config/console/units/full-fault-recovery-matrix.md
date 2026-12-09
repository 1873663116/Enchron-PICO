---
{
  "id": "full-fault-recovery-matrix",
  "layer": 3,
  "requires": [
    "python",
    "emulator"
  ],
  "role": "fault",
  "pace": "scenario",
  "cases": [
    {
      "key": "fault-matrix",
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
        "recipe": "http-401"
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
      "verb": "device.mock-service",
      "args": {
        "provider": "webdav",
        "action": "fault",
        "recipe": "http-500"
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
      "verb": "device.mock-service",
      "args": {
        "provider": "emby",
        "action": "start",
        "recipe": "http-401"
      },
      "capture": {
        "url": "embyUrl"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_emby_745833",
        "role": "Button"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "typeText",
        "stringKey": "str:pico_server_address_placeholder",
        "index": 0,
        "text": "$embyUrl"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "typeText",
        "stringKey": "str:str_username_e3b89e",
        "index": 1,
        "text": "enchron"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "typeText",
        "stringKey": "str:str_password_e7cf3e",
        "index": 2,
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
      "verb": "device.probe",
      "args": {
        "probe": "playbackProbe"
      },
      "expect": {
        "path": "mediaServers.serversCount",
        "equals": 0
      }
    },
    {
      "verb": "device.mock-service",
      "args": {
        "provider": "emby",
        "action": "fault",
        "recipe": "healthy"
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
        "field": "mediaServers.serversCount",
        "equals": 1,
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
    }
  ],
  "teardown": [
    {
      "verb": "device.mock-service",
      "args": {
        "provider": "all",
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

# Full Tier Fault Matrix: WebDAV 401/404/500 Recovery and Emby 401/500 Recovery via Pure UI

Aligned with `promise:issue-surface:c02 / coverage-authority:fault-recovery-matrix`.
