---
{
  "schema": "enchron.regression.rubric",
  "schemaVersion": 1,
  "id": "rubric:presentation-tour.spatial-controls-summon.o01@1",
  "title": "Spatial Controls Summon",
  "criteria": [
    "After one successful spatial window preparation, the bound case starts from its registered fresh Docked or Panorama baseline; a show case sends exactly one accepted spatialTap and ends controlsVisible=true, while a hide case sends exactly two ordered accepted spatialTap events and ends controlsVisible=false.",
    "Every accepted event in the bound trace names the active presentation's real input entity, precedes a toggle source=spatialTap, and for a show case completes placement before entity enablement; no spatial input event arrives from outside the bound window container."
  ],
  "negativeControls": [
    "allowSmall, an unprepared or small spatial window, a tap that never reaches the window container, a diagnostic probe entity, a missing or extra spatialTap, a toggle without the input event, wrong final parity, or controls enabled before placement fails the rubric."
  ]
}
---
# Spatial Controls Summon

The Oracle evaluates only the bound case artifact and returns a structured result for every criterion and negative control.
