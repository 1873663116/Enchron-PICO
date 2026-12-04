---
{"actor":{"actorId":"checker:regression-review-stage","environmentDigest":"sha256:35c3078c3a8b33d4627a51c0fd23926aa7507cc215807b00ed14438dacc98c9b"},"issuedAt":"2026-12-03T15:25:00Z","packetDigest":"sha256:64446c45074b75167d31f287abb6631e4104bb8c6120bec569bd747c0063986d","packetId":"review-packet:deterministic-64446c45074b7516","reviewer":"deterministic","schema":"enchron.regression.review-report","schemaVersion":1,"usage":{"inputTokens":2895,"reviewItems":12}}
---

# Deterministic Catalog review

This report accepts `review-packet:deterministic-64446c45074b7516` (`sha256:64446c45074b75167d31f287abb6631e4104bb8c6120bec569bd747c0063986d`).

## Catalog-wide checks

- Catalog digest: `sha256:221e522a3fb2e4ee5f48acc330c9e6f5cb56d880b726456b4376fd0e972d63e2`
- Review plan digest: `sha256:d0126af62aa0b623854b2dc8d65849ee50873d7e916f6db117076013a4112923`
- Target Promises: `64`
- Selected Scenarios: `70`
- MainGate attempts: `simulator=scenario:local-media-lifecycle:clean-flat-playback-main-gate, device=scenario:local-media-lifecycle:clean-flat-playback-main-gate`
- Journey ordering edges involving a MainGate: `0`
- Verified Operation and Oracle locators: `46`

## Implementation locators

- `operation:accessibility.activate@2` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `operation:accessibility.inspect@2` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `operation:accessibility.type@2` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `operation:app.relaunch@1` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `operation:diagnostics.browse-hierarchy@1` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `operation:diagnostics.playback-state@1` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `operation:diagnostics.surface-probe@1` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `operation:evidence.capture-audio@2` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `operation:evidence.capture-frames@1` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `operation:evidence.structural-test@1` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `operation:format.apply@2` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `operation:harness.assert-channels@2` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `operation:harness.ensure-session@1` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `operation:harness.reset-product-state@2` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `operation:host.preflight@1` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `operation:input.device-hub-pinch@2` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `operation:input.device-hub-prepare@1` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `operation:issue.present@1` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `operation:library.snapshot@1` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `operation:media.import-staged@2` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `operation:media.open@2` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `operation:media.stage-fixture@2` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `operation:navigation.select-tab@1` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `operation:playback.await-window-state@1` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `operation:playback.seek@2` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `operation:playback.select-subtitle@1` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `operation:playback.wait-position@2` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `operation:preparation.local-directory-subtitle-source@1` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `operation:presentation.enter-docked-default@1` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `operation:presentation.enter-panorama@1` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `operation:presentation.exit-spatial@1` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `operation:storage.clear@1` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `operation:transition-trace.arm@1` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `operation:transition-trace.disarm@1` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `operation:transition-trace.fetch@1` uses `scripts/verification/regression_operation_adapter.py` at `sha256:429696886a6421da6137eabfb2b9c9ec3e9dc0294d17689b12bfc180a21bc96c`
- `oracle:agent-audio@2` uses `scripts/verification/regression_oracle_adapter.py` at `sha256:995029add2c7fcd447ec9967432c56f9eda038f7720c5fdad20043eef6e38c2e`
- `oracle:agent-structured-accessibility-tree@1` uses `scripts/verification/regression_oracle_adapter.py` at `sha256:995029add2c7fcd447ec9967432c56f9eda038f7720c5fdad20043eef6e38c2e`
- `oracle:agent-structured-emby-evidence@1` uses `scripts/verification/regression_oracle_adapter.py` at `sha256:995029add2c7fcd447ec9967432c56f9eda038f7720c5fdad20043eef6e38c2e`
- `oracle:agent-structured-interaction-trace@1` uses `scripts/verification/regression_oracle_adapter.py` at `sha256:995029add2c7fcd447ec9967432c56f9eda038f7720c5fdad20043eef6e38c2e`
- `oracle:agent-structured-library-command@1` uses `scripts/verification/regression_oracle_adapter.py` at `sha256:995029add2c7fcd447ec9967432c56f9eda038f7720c5fdad20043eef6e38c2e`
- `oracle:agent-structured-playback-probe@1` uses `scripts/verification/regression_oracle_adapter.py` at `sha256:995029add2c7fcd447ec9967432c56f9eda038f7720c5fdad20043eef6e38c2e`
- `oracle:agent-structured-spatial-input@1` uses `scripts/verification/regression_oracle_adapter.py` at `sha256:995029add2c7fcd447ec9967432c56f9eda038f7720c5fdad20043eef6e38c2e`
- `oracle:agent-structured-structural-test@2` uses `scripts/verification/regression_oracle_adapter.py` at `sha256:995029add2c7fcd447ec9967432c56f9eda038f7720c5fdad20043eef6e38c2e`
- `oracle:agent-structured-transition@1` uses `scripts/verification/regression_oracle_adapter.py` at `sha256:995029add2c7fcd447ec9967432c56f9eda038f7720c5fdad20043eef6e38c2e`
- `oracle:agent-structured-window-control-plane@1` uses `scripts/verification/regression_oracle_adapter.py` at `sha256:995029add2c7fcd447ec9967432c56f9eda038f7720c5fdad20043eef6e38c2e`
- `oracle:agent-visual@2` uses `scripts/verification/regression_oracle_adapter.py` at `sha256:995029add2c7fcd447ec9967432c56f9eda038f7720c5fdad20043eef6e38c2e`

## Packet units

- `operation:operation:accessibility.type@2` `sha256:42f111e03b22b3ef5cc4ea40c429516c720833061c52a4208a9db89f3bfa0296` from `regression/operations/accessibility-type-v2.md`
- `operation:operation:app.relaunch@1` `sha256:c140ea3bd5e581969590889d4bcf7f4466df2305845f128b92b877d0f69a9769` from `regression/operations/app-relaunch-v1.md`
- `operation:operation:diagnostics.browse-hierarchy@1` `sha256:fb9c352f4e04cb1738eb70d58ed5c7137169c84a4771c74d404ec2be3c8c95a0` from `regression/operations/diagnostics-browse-hierarchy-v1.md`
- `operation:operation:diagnostics.playback-state@1` `sha256:022fb4ce57afe72d9ee77d768d4bf2a912ab797d74a207c113109557e6a86f3b` from `regression/operations/diagnostics-playback-state-v1.md`
- `operation:operation:diagnostics.surface-probe@1` `sha256:d6a956f5398677347cabc71c33cb9cb54aee10c2bd5cd62d9da746bfa960ad37` from `regression/operations/diagnostics-surface-probe-v1.md`
- `operation:operation:evidence.capture-audio@2` `sha256:dbee71004fbeec518dcba9ce708492aeef97b8632b8f176f387fc3972dd7e88a` from `regression/operations/evidence-capture-audio-v2.md`
- `operation:operation:evidence.capture-frames@1` `sha256:6bd94d929558f8b2e7ed8ecfa927c0faadfe5c1c898cd81721926ef81f3a67f4` from `regression/operations/evidence-capture-frames-v1.md`
- `operation:operation:evidence.structural-test@1` `sha256:f6b90dedde5ab7fe150b086662682924a0d160690fd424364c767ab992aaaa03` from `regression/operations/evidence-structural-test-v1.md`
- `operation:operation:format.apply@2` `sha256:b4eab7ebf4b0ccb01f007c6b639cb9e1641219661de4536e23dd846c88fbc1dc` from `regression/operations/format-apply-v2.md`
- `operation:operation:harness.assert-channels@2` `sha256:60d54f81406c8df4e10b80cab7e8a293597b2ffce5ba7eba63de3ba28ad6b464` from `regression/operations/harness-assert-channels-v2.md`
- `operation:operation:harness.ensure-session@1` `sha256:05a887862443041bd802da9b11c58a8c6404537b8fded0b90907985815b08604` from `regression/operations/harness-ensure-session-v1.md`
- `operation:operation:harness.reset-product-state@2` `sha256:2da15e7e3c41e3fe7f084b1614aa3ab2645ce503907da4b33519fbbce83e0328` from `regression/operations/harness-reset-product-state-v2.md`
