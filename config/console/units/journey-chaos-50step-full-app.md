---
{
  "id": "journey-chaos-50step-full-app",
  "layer": 3,
  "requires": [
    "python",
    "emulator"
  ],
  "role": "chaos",
  "pace": "scenario",
  "cases": [
    {
      "key": "seed-20261208",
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
      "verb": "device.chaos",
      "args": {
        "steps": 50,
        "seed": 20261208,
        "intervalMs": 180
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
  "terminal": {
    "kind": "artifact",
    "path": "oracle.json"
  }
}
---

# Bounded Chaos Journey: 50-Step Fixed-Seed Full-App Real pico-cli Exploration

Aligned with `coverage-authority:bounded-chaos-50step`.
