# Building, testing and releasing

Part of the [ScreenLink](../README.md) docs.

## Build

Needs the Android SDK (`sdk.dir` in `local.properties`) and **JDK 17**. The Gradle/Kotlin
build scripts currently fail on JDK 25 (`IllegalArgumentException: 25.0.5.1`); CI pins
Temurin 17.

```bash
./gradlew :app:assembleDebug                # debug APK -> app/build/outputs/apk/debug/
./gradlew :app:assembleRelease              # unsigned unless release signing is supplied

# Private release signing (never commit the key):
./gradlew :app:assembleRelease \
  -Pscreenlink.releaseKeystore=/path/to/release.p12 \
  -Pscreenlink.releaseStorePassword=... \
  -Pscreenlink.releaseKeyAlias=... \
  -Pscreenlink.releaseKeyPassword=...
./gradlew :app:testDebugUnitTest            # 1412 JVM tests (10 E2E tests skip unless configured)
./gradlew :app:lint                         # 0 errors / 4 pre-existing warnings, all variants
./gradlew :app:connectedDebugAndroidTest    # on-device SSH + SFTP + screen lifecycle
```

## CI and releases

CI ([`ci.yml`](../.github/workflows/ci.yml)) runs that same gate on every push and pull request;
the emulator suite stays a local step. Pushing a `v*` tag that matches `versionName` publishes
the **debug APK** to a [release](https://github.com/fulvius31/ScreenLink/releases). That asset
is intentionally debuggable and for sideloading/community distribution only: a Play upload
needs a private release key and a release build.

([`release.yml`](../.github/workflows/release.yml)) - debuggable on purpose for sideload testing,
because an unsigned release APK cannot be installed. It is signed with a throwaway debug key
generated on the build runner, so **no two releases share a signature**: installing one over
an existing install needs an uninstall first, which discards the saved connections, pinned
host keys and SSH keys. For real distribution, build a release APK signed with the private
keystore described above.

## Local end-to-end test (SSH + mock harnesses)

The three native harness transports have an opt-in JVM end-to-end suite that runs against a
real loopback SSH server and the mock harness binaries in `tools/e2e`:

```bash
./tools/e2e/run-local-e2e.sh
./tools/e2e/run-local-e2e.sh --real   # smoke-test installed Codex/Claude/OpenCode
```

The script creates temporary host/client keys, starts a loopback-only `sshd`, exports the test
environment, runs the E2E tests with `--rerun-tasks`, and cleans up on exit. The mock suite
covers Codex JSON-RPC approvals and streaming, Claude stream-json permissions and structured
questions, and OpenCode v2 HTTP/SSE hydration, typed forms, form cancellation, permissions,
streaming and reconnect behavior. The `--real` smoke tests verify the real Codex and Claude
wire paths and, when an OpenCode binary is installed, real OpenCode server startup, session
creation and SSE readiness. Expired credentials are accepted as long as the harness reaches a
terminal result. The `--real` sshd deliberately exposes a minimal `PATH` and runs the account's
real login shell (zsh included), so the suite exercises the same login-PATH resolution the app
uses on a normal server. See [`tools/e2e/README.md`](../tools/e2e/README.md) for details. The E2E
tests are skipped by the normal CI gate unless their environment variables are set.

## Tech stack and attribution

Kotlin 2.1.20 and Jetpack Compose (Material 3), Room plus the Android Keystore,
`com.github.mwiede:jsch:2.28.8` with `org.bouncycastle:bcprov-jdk18on:1.86`, compile/target
SDK 36, and the terminal emulator and rendering view **vendored into this app's own package** -
rewritten in Kotlin from [termux/termux-app](https://github.com/termux/termux-app) `v0.118.0`
(Apache-2.0), with the attribution in [`NOTICE`](../NOTICE) and, as Apache-2.0 requires of the
distributed artifact, inside the APK as `app/src/main/assets/NOTICE.txt`.
