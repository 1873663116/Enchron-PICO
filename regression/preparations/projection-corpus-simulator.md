---
{
  "schema": "enchron.regression.preparation",
  "schemaVersion": 1,
  "id": "preparation:projection-corpus-simulator",
  "title": "Prepare projection corpus (PICO Emulator)",
  "lane": "simulator",
  "estimatedCostMillis": 60000,
  "readiness": "ready",
  "blockers": [],
  "prerequisites": [],
  "operations": [
    {
      "callId": "call:preparation:projection-corpus-simulator:01",
      "operation": "operation:harness.ensure-session@1",
      "arguments": {},
      "maxInvocations": 1
    },
    {
      "callId": "call:preparation:projection-corpus-simulator:02",
      "operation": "operation:app.relaunch@1",
      "arguments": {},
      "maxInvocations": 1
    },
    {
      "callId": "call:preparation:projection-corpus-simulator:03",
      "operation": "operation:harness.reset-product-state@2",
      "arguments": {
        "rootFolderName": "Journey Fixture"
      },
      "maxInvocations": 1
    },
    {
      "callId": "call:preparation:projection-corpus-simulator:04",
      "operation": "operation:harness.assert-channels@2",
      "arguments": {},
      "maxInvocations": 1
    },
    {
      "callId": "call:preparation:projection-corpus-simulator:05",
      "operation": "operation:media.stage-fixture@2",
      "arguments": {
        "fixtureID": "internal-apple-dolby-vision-p20-3d-v1",
        "sourceRoot": "workspace://TestMedia"
      },
      "maxInvocations": 1
    },
    {
      "callId": "call:preparation:projection-corpus-simulator:06",
      "operation": "operation:media.import-staged@2",
      "arguments": {
        "fileName": "3D-example.mp4"
      },
      "maxInvocations": 1
    },
    {
      "callId": "call:preparation:projection-corpus-simulator:07",
      "operation": "operation:media.stage-fixture@2",
      "arguments": {
        "fixtureID": "internal-spatial-180-sbs-v1",
        "sourceRoot": "workspace://TestMedia"
      },
      "maxInvocations": 1
    },
    {
      "callId": "call:preparation:projection-corpus-simulator:08",
      "operation": "operation:media.import-staged@2",
      "arguments": {
        "fileName": "180_3D.mp4"
      },
      "maxInvocations": 1
    },
    {
      "callId": "call:preparation:projection-corpus-simulator:09",
      "operation": "operation:media.stage-fixture@2",
      "arguments": {
        "fixtureID": "internal-spatial-180-tb-v1",
        "sourceRoot": "workspace://TestMedia"
      },
      "maxInvocations": 1
    },
    {
      "callId": "call:preparation:projection-corpus-simulator:10",
      "operation": "operation:media.import-staged@2",
      "arguments": {
        "fileName": "180_3D_TB.mp4"
      },
      "maxInvocations": 1
    },
    {
      "callId": "call:preparation:projection-corpus-simulator:11",
      "operation": "operation:media.stage-fixture@2",
      "arguments": {
        "fixtureID": "internal-spatial-360-mono-v1",
        "sourceRoot": "workspace://TestMedia"
      },
      "maxInvocations": 1
    },
    {
      "callId": "call:preparation:projection-corpus-simulator:12",
      "operation": "operation:media.import-staged@2",
      "arguments": {
        "fileName": "360.mp4"
      },
      "maxInvocations": 1
    },
    {
      "callId": "call:preparation:projection-corpus-simulator:13",
      "operation": "operation:media.stage-fixture@2",
      "arguments": {
        "fixtureID": "internal-apple-mvhevc-short-v1",
        "sourceRoot": "workspace://TestMedia"
      },
      "maxInvocations": 1
    },
    {
      "callId": "call:preparation:projection-corpus-simulator:14",
      "operation": "operation:media.import-staged@2",
      "arguments": {
        "fileName": "spatial_lighthouse_flowers_waves_short.mov"
      },
      "maxInvocations": 1
    },
    {
      "callId": "call:preparation:projection-corpus-simulator:15",
      "operation": "operation:media.stage-fixture@2",
      "arguments": {
        "fixtureID": "internal-apple-apmp-180-v1",
        "sourceRoot": "workspace://TestMedia"
      },
      "maxInvocations": 1
    },
    {
      "callId": "call:preparation:projection-corpus-simulator:16",
      "operation": "operation:media.import-staged@2",
      "arguments": {
        "fileName": "APMP-180-example.mp4"
      },
      "maxInvocations": 1
    },
    {
      "callId": "call:preparation:projection-corpus-simulator:17",
      "operation": "operation:media.stage-fixture@2",
      "arguments": {
        "fixtureID": "internal-apple-apmp-360-v1",
        "sourceRoot": "workspace://TestMedia"
      },
      "maxInvocations": 1
    },
    {
      "callId": "call:preparation:projection-corpus-simulator:18",
      "operation": "operation:media.import-staged@2",
      "arguments": {
        "fileName": "APMP-360-example.mp4"
      },
      "maxInvocations": 1
    },
    {
      "callId": "call:preparation:projection-corpus-simulator:19",
      "operation": "operation:media.stage-fixture@2",
      "arguments": {
        "fixtureID": "internal-apple-immersive-video-beach-v1",
        "sourceRoot": "workspace://TestMedia"
      },
      "maxInvocations": 1
    },
    {
      "callId": "call:preparation:projection-corpus-simulator:20",
      "operation": "operation:media.import-staged@2",
      "arguments": {
        "fileName": "Immersive-Video-example.f99766.mp4"
      },
      "maxInvocations": 1
    },
    {
      "callId": "call:preparation:projection-corpus-simulator:21",
      "operation": "operation:media.stage-fixture@2",
      "arguments": {
        "fixtureID": "generated-sdr-avc-bframe-multiaudio-avsync-120s-v1",
        "sourceRoot": "workspace://TestMedia"
      },
      "maxInvocations": 1
    },
    {
      "callId": "call:preparation:projection-corpus-simulator:22",
      "operation": "operation:media.import-staged@2",
      "arguments": {
        "fileName": "sdr-bframe-multiaudio-avsync-120s.mp4"
      },
      "maxInvocations": 1
    },
    {
      "callId": "call:preparation:projection-corpus-simulator:23",
      "operation": "operation:library.snapshot@1",
      "arguments": {},
      "maxInvocations": 1
    },
    {
      "callId": "call:preparation:projection-corpus-simulator:24",
      "operation": "operation:harness.assert-channels@2",
      "arguments": {},
      "maxInvocations": 1
    }
  ],
  "produces": [
    {
      "key": "projection-corpus-ready",
      "schema": "fixture-set.projection-stereo@2",
      "producedByCall": "call:preparation:projection-corpus-simulator:24",
      "dependsOnTags": [
        "app.session",
        "display.capture",
        "fixture.corpus",
        "lane.instance",
        "library.contents"
      ]
    }
  ]
}
---

# Prepare projection corpus

The runtime Preparation adapter supplies this Preparation plan, implementation identity, readiness, blockers, and produced state.
