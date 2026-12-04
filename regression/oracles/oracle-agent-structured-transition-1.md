---
{
  "schema": "enchron.regression.oracle",
  "schemaVersion": 1,
  "id": "oracle:agent-structured-transition@1",
  "title": "Agent Structured Transition",
  "kind": "agent",
  "evidenceSchemas": [
    {
      "evidenceType": "transition.trace",
      "evidenceSchema": "transition-trace@1"
    }
  ],
  "implementation": {
    "locator": "scripts/verification/regression_oracle_adapter.py",
    "digest": "sha256:995029add2c7fcd447ec9967432c56f9eda038f7720c5fdad20043eef6e38c2e"
  }
}
---

# Agent Structured Transition

The runtime Oracle adapter accepts exactly its registered evidence type and schema pair and returns ordered typed evaluations.
