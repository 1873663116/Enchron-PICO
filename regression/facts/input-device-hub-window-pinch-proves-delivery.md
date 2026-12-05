---
{
  "schema": "enchron.regression.fact",
  "schemaVersion": 1,
  "id": "fact:input.device-hub-window-pinch-proves-delivery",
  "title": "Window viewport tap proves delivery",
  "statement": "A PICO emulator viewport tap on the spatial window plus the application probe proves the window input pipeline.",
  "valueType": "boolean",
  "value": true,
  "provenance": {
    "kind": "decision",
    "decision": "HC-005"
  }
}
---
# Window viewport tap proves delivery

The blueprint recorded design-time status `proposal` and value `true`.

Approved design decision `HC-005` is recorded in `Regression/semantic-authority.json`; it excludes subjective input feel and does not interrupt a run.

The tap is delivered to the bound spatial window container and read back through the application probe. The runtime exposes no second window surface that could receive it instead.

The declaration does not certify a value for a run. A compile request must supply the reviewed value and its review provenance.
