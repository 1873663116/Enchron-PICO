---
{
  "id": "journey-d3-media-servers-emby-plex-jellyfin",
  "layer": 3,
  "requires": [
    "python",
    "emulator"
  ],
  "role": "user-journey",
  "pace": "scenario",
  "cases": [
    {
      "key": "media-servers-ui",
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
        "provider": "emby",
        "action": "start",
        "recipe": "healthy"
      },
      "capture": {
        "url": "embyUrl"
      }
    },
    {
      "verb": "device.mock-service",
      "args": {
        "provider": "plex",
        "action": "start",
        "recipe": "healthy"
      },
      "capture": {
        "url": "plexUrl"
      }
    },
    {
      "verb": "device.mock-service",
      "args": {
        "provider": "jellyfin",
        "action": "start",
        "recipe": "healthy"
      },
      "capture": {
        "url": "jfUrl"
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
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "mediaServers.serversCount",
        "equals": 1,
        "timeoutMs": 6000
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "mediaServers.librariesCount",
        "gte": 1,
        "timeoutMs": 6000
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "label": "Enchron Sample Film"
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "mediaServers.hasDetailBundle",
        "equals": true,
        "timeoutMs": 5000
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:pico_play"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_play_from_start_2d5355"
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.decodedVideoFrames",
        "mode": "settle",
        "timeoutMs": 6000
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
      "verb": "device.probe",
      "args": {
        "probe": "playbackProbe"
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
        "kind": "audio.pcm",
        "expectAudible": true
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_close_7d9eb7"
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.isActive",
        "equals": false,
        "timeoutMs": 4000
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_plex_f9624f",
        "role": "Button"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "typeText",
        "stringKey": "str:pico_server_address_placeholder",
        "index": 0,
        "text": "$plexUrl"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "typeText",
        "stringKey": "str:pico_x_plex_token",
        "index": 1,
        "text": "mock-plex-token-001"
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
        "equals": 2,
        "timeoutMs": 6000
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "tap",
        "stringKey": "str:str_jellyfin_8e03b3",
        "role": "Button"
      }
    },
    {
      "verb": "device.command",
      "args": {
        "action": "typeText",
        "stringKey": "str:pico_server_address_placeholder",
        "index": 0,
        "text": "$jfUrl"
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
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "mediaServers.serversCount",
        "equals": 3,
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

# Domain 3 Journey: Emby, Plex and Jellyfin Pure-UI Sign-In, Detail, Playback and Multi-Server

Aligned with `promise:media-servers:c01 / coverage-authority:domain3`.
