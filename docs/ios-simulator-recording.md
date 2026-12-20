# Configurable iOS simulator recording

The default backend remains Apple's `simctl` recorder. The optional `idb` backend records H.264 directly with configurable bitrate, scale and frame rate. Android and physical-device recording are unchanged. No video transcoding runs after recording.

Export these variables in the environment of the Maestro process:

```sh
export MAESTRO_IOS_RECORDING_BACKEND=idb
export MAESTRO_IOS_RECORDING_BITRATE=600000
export MAESTRO_IOS_RECORDING_SCALE=0.375
export MAESTRO_IOS_RECORDING_FPS=15
maestro test flow.yaml
```

These are process environment variables; YAML `startRecording` and `stopRecording` commands stay the same.

| Variable | Default | Accepted values |
| --- | --- | --- |
| `MAESTRO_IOS_RECORDING_BACKEND` | `simctl` | `simctl`, `idb` |
| `MAESTRO_IOS_RECORDING_BITRATE` | `600000` with idb | Positive integer, average bits per second target |
| `MAESTRO_IOS_RECORDING_SCALE` | `0.375` with idb | Greater than 0 and at most 1; preserves aspect ratio |
| `MAESTRO_IOS_RECORDING_FPS` | `15` with idb | Positive integer frames per second target |
| `MAESTRO_IOS_RECORDING_IDB_PATH` | Bundled `lib/idb/sim-video` | Optional path to an executable for development/custom distributions |

Scale 0.375 produces 452×984 on iPhone 18 Pro and 616×886 on iPad (A16); dimensions depend on the simulator and orientation, with encoder rounding. A bitrate target is not a guaranteed file bitrate, particularly on static screens. No simulator display geometry is changed.

The macOS fork release bundles the official idb v1.8.0 Apple Silicon build. The idb backend therefore requires an Apple Silicon Mac with Xcode/CoreSimulator. Selecting idb in a distribution without the helper fails with an actionable error; it never silently switches recording settings. Unset the backend or select `simctl` to retain the original behavior.

The recorder waits for idb's first-frame signal, with a 20-second startup timeout. Stopping closes stdin, waits up to 20 seconds for queued frames and file finalization, checks the exit status and metadata, then preserves Maestro's existing duration normalization and artifact handling. Timeout paths terminate the owned recorder process. Readiness, finalization time, dimensions, duration and size are written to Maestro's logs.

## Building the fork distribution without rebuilding runners

Build and test the host module with JDK 17:

```sh
./gradlew :maestro-ios-driver:test :maestro-ios-driver:jar \
  -x :maestro-ios-driver:buildIosDriver --no-daemon --max-workers=2
```

`scripts/package-ios-idb-release.py` verifies the checksums of the macOS `cli-2.8.0-atlassian.5` distribution and official idb archive. It replaces only compiled classes/Kotlin module metadata in the iOS driver JAR, retains all original JAR resources byte-for-byte, and bundles idb beside the JAR. Every other original distribution entry remains unchanged. This reuses the already validated XCTest runners and Android APKs. Do not copy stale checked-in native resources into the new release.

Required inputs: the `.5` macOS ZIP, the newly compiled host JAR, `idb-companion.macos-arm64.tar.gz` from idb v1.8.0, its `LICENSE`, a new output ZIP path, and the source commit. Run the packager with `--help` for arguments. The archive includes an `atlassian-release.json` provenance manifest, and the packager writes a companion SHA-256 file. A normal Gradle distribution does not automatically download idb; use this packager or the explicit executable override.

Never move a published release tag or replace an uploaded asset. Further code changes require a new release and checksum.

## Related upstream requests

- [#1933 — Reduce IOS video size](https://github.com/mobile-dev-inc/Maestro/issues/1933): smaller iOS video artifacts through recording settings.
- [#3696 — Configurable video recording bitrate and size on Android](https://github.com/mobile-dev-inc/Maestro/issues/3696): configurable recording controls. This fork change implements the iOS simulator backend; it does not change Android recording or claim to close that request.
