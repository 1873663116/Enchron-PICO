---
{
  "id": "full-codec-matrix-containers-codecs-subtitles",
  "layer": 3,
  "requires": [
    "python",
    "emulator"
  ],
  "role": "codec-matrix",
  "pace": "scenario",
  "cases": [
    {
      "key": "codec-matrix",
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
      "verb": "device.stage-media",
      "args": {
        "source": "testmedia:TestVectors/Enchron/PlaybackBehavior/av1-flac-avsync-10s.mkv",
        "target": "/data/local/tmp/enchron_e2e/av1_flac.mkv"
      }
    },
    {
      "verb": "device.stage-media",
      "args": {
        "source": "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-audio-codec-matrix-15s.mkv",
        "target": "/data/local/tmp/enchron_e2e/audio_codec_matrix.mkv"
      }
    },
    {
      "verb": "device.stage-media",
      "args": {
        "source": "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-subtitles-30s.mkv",
        "target": "/data/local/tmp/enchron_e2e/multiaudio_subtitles.mkv"
      }
    },
    {
      "verb": "device.stage-media",
      "args": {
        "source": "testmedia:TestVectors/Enchron/PlaybackBehavior/audio-only-aac-stereo-181s.m4a",
        "target": "/data/local/tmp/enchron_e2e/audio_only.m4a"
      }
    },
    {
      "verb": "device.stage-media",
      "args": {
        "source": "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-video-only-15s.mp4",
        "target": "/data/local/tmp/enchron_e2e/video_only.mp4"
      }
    },
    {
      "verb": "device.stage-media",
      "args": {
        "source": "testmedia:TestVectors/Enchron/PlaybackBehavior/broken-clip.mp4",
        "target": "/data/local/tmp/enchron_e2e/broken_clip.mp4"
      }
    },
    {
      "verb": "device.stage-media",
      "args": {
        "source": "testmedia:TestVectors/Enchron/PlaybackBehavior/EpisodeSeries/S01E01.mkv",
        "target": "/data/local/tmp/enchron_e2e/S01E01.mkv"
      }
    },
    {
      "verb": "device.stage-media",
      "args": {
        "source": "testmedia:TestVectors/Enchron/PlaybackBehavior/EpisodeSeries/S01E02.mkv",
        "target": "/data/local/tmp/enchron_e2e/S01E02.mkv"
      }
    },
    {
      "verb": "device.home",
      "args": {
        "clean": true
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "playLocal",
        "arguments": {
          "path": "/data/local/tmp/enchron_e2e/av1_flac.mkv"
        }
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.decodedVideoFrames",
        "mode": "settle",
        "timeoutMs": 4000
      }
    },
    {
      "verb": "device.capture-frames",
      "args": {
        "count": 1,
        "intervalMs": 300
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
      "verb": "device.app-command",
      "args": {
        "verb": "playLocal",
        "arguments": {
          "path": "/data/local/tmp/enchron_e2e/audio_codec_matrix.mkv"
        }
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.decodedVideoFrames",
        "mode": "settle",
        "timeoutMs": 4000
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.audioTrackCount",
        "gte": 2,
        "timeoutMs": 3000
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
        "kind": "audio.pcm",
        "expectAudible": true
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "playLocal",
        "arguments": {
          "path": "/data/local/tmp/enchron_e2e/multiaudio_subtitles.mkv"
        }
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.decodedVideoFrames",
        "mode": "settle",
        "timeoutMs": 4000
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.subtitleTrackCount",
        "gte": 1,
        "timeoutMs": 3000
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
        "kind": "audio.pcm",
        "expectAudible": true
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "playLocal",
        "arguments": {
          "path": "/data/local/tmp/enchron_e2e/audio_only.m4a"
        }
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "audioMeter.audible",
        "equals": true,
        "timeoutMs": 4000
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
      "verb": "device.app-command",
      "args": {
        "verb": "playLocal",
        "arguments": {
          "path": "/data/local/tmp/enchron_e2e/video_only.mp4"
        }
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.decodedVideoFrames",
        "mode": "settle",
        "timeoutMs": 4000
      }
    },
    {
      "verb": "device.capture-frames",
      "args": {
        "count": 2,
        "intervalMs": 1000
      }
    },
    {
      "verb": "device.assert-oracle",
      "args": {
        "kind": "visual.motion",
        "minDelta": 0.001
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "playLocal",
        "arguments": {
          "path": "/data/local/tmp/enchron_e2e/broken_clip.mp4",
          "expectFailure": true
        }
      },
      "expect": {
        "path": "commandResult.ok",
        "equals": false
      }
    },
    {
      "verb": "device.probe",
      "args": {
        "probe": "playbackProbe"
      },
      "expect": {
        "path": "playback.activeIssueCode",
        "equals": "SourceUnavailable"
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "dismissIssue",
        "arguments": {}
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "enqueueLocalQueue",
        "arguments": {
          "paths": "/data/local/tmp/enchron_e2e/S01E01.mkv,/data/local/tmp/enchron_e2e/S01E02.mkv"
        }
      },
      "expect": {
        "path": "commandResult.queueSize",
        "equals": 2
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.decodedVideoFrames",
        "mode": "settle",
        "timeoutMs": 4000
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "playNext",
        "arguments": {}
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.queueIndex",
        "equals": 1,
        "timeoutMs": 4000
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "playPrevious",
        "arguments": {}
      }
    },
    {
      "verb": "device.await",
      "args": {
        "probe": "playbackProbe",
        "field": "playback.queueIndex",
        "equals": 0,
        "timeoutMs": 4000
      }
    },
    {
      "verb": "device.app-command",
      "args": {
        "verb": "stopPlayback",
        "arguments": {}
      }
    }
  ],
  "teardown": [
    {
      "verb": "device.app-command",
      "args": {
        "verb": "stopPlayback",
        "arguments": {}
      }
    }
  ],
  "terminal": {
    "kind": "artifact",
    "path": "oracle.json"
  }
}
---

# Full Tier Codec Matrix: AV1/FLAC, Multi-Audio, Multi-Subtitle, Audio-Only, Video-Only, Corrupt Recovery and Episode Queue

Aligned with `promise:format-coverage:c01 / coverage-authority:codec-matrix`.
