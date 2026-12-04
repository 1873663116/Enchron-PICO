---
{
  "schema": "enchron.regression.operation",
  "schemaVersion": 1,
  "id": "operation:transition-trace.disarm@1",
  "title": "Transition Trace Disarm",
  "role": "evidence",
  "lanes": [
    "device",
    "simulator"
  ],
  "argumentSchema": {
    "fields": [
      {
        "name": "generationToken",
        "type": "string",
        "required": true
      }
    ],
    "rules": [],
    "additionalProperties": false
  },
  "invalidatesTags": [],
  "evidenceSchemas": [
    {
      "evidenceType": "transition.trace",
      "evidenceSchema": "transition-trace@1"
    }
  ],
  "implementation": {
    "locator": "scripts/verification/regression_operation_adapter.py",
    "digest": "sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c"
  }
}
---

# Transition Trace Disarm

The runtime Operation adapter accepts only its registered arguments and emits only its registered evidence pairs.
