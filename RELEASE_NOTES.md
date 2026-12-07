## Pi Pocket 0.1.0 — initial preview

Native Kotlin/Android Views client and a small Rust bridge for Pi Coding Agent 1.8.0+.

- Authenticated HTTPS/WSS, encrypted on-device tokens, configured projects and persisted Pi sessions.
- Streaming chat/tools, model selection, image uploads and reconnect without automatic prompt replay.
- Signed release manifest, hash/certificate checks, Android user-confirmed APK updates.
- Separate administrator token for server update check/download/apply; idle drain and rollback.
- All Android and Rust builds run on GitHub Actions, not on the target host.

**Security:** this deployment intentionally reuses the host root account. A paired client can run root-level agent tasks. Tokens are not a filesystem sandbox. Do not distribute connection/admin tokens publicly.

**Preview limitations:** real-device Android interaction/PSS and live-provider inference require your device/provider credentials. APK installation always requires Android confirmation. Server does not upgrade Pi itself.

Download `pi-pocket-0.1.0.apk` on Android. `release-manifest.json` + `release-manifest.sig` provide an ECDSA P-256 trust chain; checksums alone are not authentication.
