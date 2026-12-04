---
{
  "id": "static-parity-gate",
  "layer": 2,
  "requires": [
    "python"
  ],
  "role": "gate",
  "pace": "fast",
  "actions": [
    {
      "verb": "static.check",
      "args": {
        "checker": "verify_upstream_parity"
      }
    }
  ],
  "terminal": {
    "kind": "exit"
  }
}
---

# Static Parity Gate
