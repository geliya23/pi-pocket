# Pi Pocket Android

Native Kotlin / Android Views client. No Compose, WebView, DI, Room, foreground service, or background keepalive. Application ID `io.github.geliya23.pipocket`, minSdk 26, compile/targetSdk 35. Version is read from repository-root `VERSION` and `VERSION_CODE`.

## Reproducible build interface

- CI JDK **21**; Java/Kotlin bytecode target **17**
- Gradle **8.9**, AGP **8.7.3**, Kotlin/serialization plugin **2.0.21**
- Android SDK platform **35** (AGP selects build tools)
- From `android/`: `./gradlew --no-daemon --max-workers=2 testDebugUnitTest lintDebug assembleDebug`
- Release: `./gradlew --no-daemon --max-workers=2 assembleRelease lintRelease`
- Release signing environment: `ANDROID_KEYSTORE_PATH` (absolute path recommended), `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS=pipocket`, `ANDROID_KEY_PASSWORD`. Store type **PKCS12**. Release build fails rather than falling back to debug signing when signing inputs are absent.
- Outputs: `app/build/outputs/apk/debug/app-debug.apk`, `app/build/outputs/apk/release/app-release.apk`.
- The `copyReleaseTrust` pre-build task requires `../release-public-key.pem` and packages it as generated `res/raw/release_public_key.pem`. It never generates a trust key. Do not replace this anchor to “fix” a signature error.
- Wrapper JAR is the unmodified Gradle v8.9.0 repository artifact, SHA256 `498495120a03b9a6ab5d155f5de3c8f0d986a449153702fb80fc80e134484f17`. Distribution zip has an enforced official SHA256.

Pinned runtime dependencies: AndroidX core 1.15.0, AppCompat 1.7.0, activity 1.9.3, lifecycle 2.8.7, RecyclerView 1.3.2; coroutines 1.9.0; kotlinx.serialization JSON 1.7.3; OkHttp 4.12.0. Unit tests use JUnit 4.13.2.

## Use

1. Settings: configure an HTTPS origin and connection token. Optional admin token **must be distinct**. HTTP is allowed only for explicit localhost development. Both tokens and host are encrypted together using AES-GCM with an Android Keystore key; backup is disabled, tokens are never placed in URLs or logged.
2. Sessions: select a configured project, create or resume a server-provided session. Session listings and history are paginated and capped in memory.
3. Choose Prompt, Steer, or Follow up, type a message and send. Images are decoded with subsampling to at most 2048px, JPEG-compressed and uploaded before prompt submission (max four pending; **4 MiB combined encoded upload bytes per prompt**, not 4 MiB per image). The original source may be larger because it is subsampled/re-encoded locally; only resulting JPEG bytes count. The client rejects aggregate overflow before uploading an additional image and rechecks the budget before sending. Tap attached-image count to clear pending images.
4. Tool rows are folded by default; tap to expand. CommonMark renders selectable native heading/list/quote/emphasis/code/link spans. HTML stays literal, Markdown image destinations are never fetched, and external browser links require hostname confirmation. Returned image blocks accept only opaque authenticated media refs, not URLs or inline base64.
5. Tap the title for rename, thinking level, compaction, clear queue, history resync, session stats, and uncertain-command acknowledgement. Tap connection status to reconnect.
6. Leaving the foreground closes the WebSocket; the server task survives. Foreground reconnect uses bounded exponential backoff and replay sequence. No prompt/steer/follow-up/stop command is automatically resent after uncertain disconnect. Inspect history before manually retrying. Acknowledging uncertain commands only clears local markers.
7. Settings → Android update: fixed anonymous GitHub stable latest release, ETag cache, signed exact manifest bytes, numeric versionCode, SDK/protocol/server/Pi compatibility, signed asset size/hash, package ID and exact installed signing certificate. Connect to server first for compatibility checks. Download progress and cancel are foreground-only. Grant unknown-source permission, return, explicitly install, then confirm Android's installer.
8. Settings → Server OTA: manual status/check/download/apply/cancel with separate admin bearer. Apply requires explicit confirmation. Server authoritative states, compatibility, idle gating and rollback are shown, not simulated. Refresh is manual; no background polling.

## Bounds and lifecycle

One shared OkHttpClient, at most one WebSocket; incoming channel 64 events, row cap 200, per-row text cap 32,000 characters, sessions/projects cap 200, models cap 500, command queue cap and WebSocket outbound byte cap. Overflow disconnects/resyncs instead of accumulating unbounded events. UI state is sampled at 50 ms; adapter diffs execute via RecyclerView ListAdapter. HTTP payload reads are bounded. APK downloads and hashes stream to private cache. ViewModel owns transport and cancels it on final cleanup; collectors stop with lifecycle. No tokens are embedded in the APK.

## Tests and validation

Unit tests cover combined attachment byte/count limits and overflow rejection, authoritative bridge settled state across queued native events/final responses, native event delta reconstruction, final message replacement, tool folding data, duplicate replay, hello cursor semantics, agent-settled idle semantics, bounded rows/text, native history wrappers, resync/exit, stable semver comparisons, numeric versionCode anti-downgrade, manifest scope/compatibility/artifact rejection, redirect host restrictions, package/version/SDK/certificate verification, exact-byte ECDSA verification/tamper rejection, and SHA256 vectors.

Local environment intentionally has no Java/Android SDK and no compiler was installed; full compilation/tests/lint are performed by CI. Resource XML parsing, wrapper ZIP integrity, shell syntax and whitespace checks were performed locally. Physical-device lifecycle, PackageInstaller confirmation, image orientation, accessibility and long-stream behavior need device acceptance testing. Images are not EXIF-rotated in this baseline. CommonMark core is supported, not arbitrary HTML or every Markdown extension. Returned images use a 4 MiB byte cap, 32 MP source cap, 2048px decoded edge, two concurrent decodes, 16 MiB bitmap LRU and 32 MiB total bitmap budget including displayed leases/reservations. This app does not promise a notification/background connection, since v1 explicitly forbids background keepalive.
