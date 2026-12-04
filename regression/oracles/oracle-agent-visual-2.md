---
{
  "schema": "enchron.regression.oracle",
  "schemaVersion": 1,
  "id": "oracle:agent-visual@2",
  "title": "Agent Visual",
  "kind": "agent",
  "evidenceSchemas": [
    {
      "evidenceType": "visual.frames",
      "evidenceSchema": "frame-sequence@2"
    }
  ],
  "implementation": {
    "locator": "scripts/verification/regression_oracle_adapter.py",
    "digest": "sha256:995029add2c7fcd447ec9967432c56f9eda038f7720c5fdad20043eef6e38c2e"
  }
}
---

# Agent Visual

The runtime Oracle adapter accepts exactly its registered evidence type and schema pair and returns ordered typed evaluations.
