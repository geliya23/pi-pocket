# Pi Pocket 0.2 — mobile-first rebuild

User directive: personal development app; no legacy UI/data migration requirement. Preserve capabilities and safety, not old controls. Root DESIGN.md remains the upstream visual reference, not a mandate to wrap conversations in cards. This task prioritises native Android interaction and reading density over the failed dashboard interpretation.

## Evidence and reference

- Chat anatomy, reading-width assistant replies, stable composer, contextual attachments, streamed/failed states: https://www.appetiteui.com/blog/design-ai-chat-screen-ios-android (read 2026-12-09). This is a commercial design analysis, not an authoritative platform rule. Agent work differs: no blind retry, keep stop accessible while supplementing a running task.
- Android accessibility: https://developer.android.google.cn/guide/topics/ui/accessibility/apps?hl=en — labelled actions, sufficient targets, state announcements, scalable content.
- PackageInstaller docs reviewed by OTA implementation: https://developer.android.google.cn/reference/android/content/pm/PackageInstaller.Session ; install permission is user granted, commit callback is asynchronous; installation never silent.

## Screen model

- No configuration: dedicated Connection screen. No chat editor behind onboarding. Address and secret full-width labelled fields, one Connect action; optional test explicitly scoped to unsaved input. Failures stay on the form. Advanced admin token not part of first connection.
- Sessions screen: current workspace selector, search, session list, new-chat action, settings. Selecting workspace does not create work. Return from chat retains project context/search. Cold launch resumes existing chat when one is selected.
- Chat: compact header (back, conversation, model context, overflow); timeline occupies remaining space; one contextual task row with stop reachable above IME. No persistent successful receipts or unsupported-capability warnings. History belongs to the timeline. Scroll follows only while genuinely at bottom; explicit Latest action otherwise.
- Composer: text, contextual attachments, plus tools menu, Send. Busy state offers explicit Now / After current selection, never silently mutates future drafts. Stop independent of send and keyboard. Empty input cannot submit. Pending delivery does not look like a completed task.
- Settings: Connection, App update, Server management, About. Separate full-page task surfaces, not chained modal navigation. Dialogs only for bounded choices and destructive/privileged confirmations.
- Model and thinking share one context surface. Capabilities and prices are disclosure, not mandatory confirmation for every harmless selection.
- App OTA: explicit phases, one primary action, byte/progress feedback, signed release details, recovery after permission trip and process recreation, no download cancellation when merely leaving a page. System installation confirmation remains required.
- Server OTA: status-driven check/download/apply; poll in-progress status; admin token configuration separate; no six manual REST-operation buttons.

## Safety and state

Connection, task, delivery and local form-probe results are distinct. No raw endpoint/token/exception dumps. Uncertain command: review original text + sync history, then explicit Already received / Not received restore draft; never resend automatically. Ordinary drafts follow sessions; uncertain operations stay isolated. Message acceptance is not task completion. Downloads and installed files are revalidated rather than trusting local flags.

## Required acceptance

1. First connect -> workspace/list -> create/resume, without visiting diagnostics.
2. Back from chat -> same workspace/list; draft preserved across ordinary switches.
3. Typing and IME never hide session identity or stop during execution.
4. Busy submission explains Now vs After; a previous action never contaminates later idle Send.
5. Unknown image/extension/history capability does not occupy normal chat; attempts explain locally.
6. Successful receipts disappear from global chrome; uncertain receives both resolution paths and no blind replay.
7. Assistant answers are selectable full-width; tools compact expandable; copy discoverable; code monospace.
8. Update screen single phase action, permission return recovery, no duplicate install, signature/tamper rejection tests.
9. Light/dark, large font, narrow screen, long name, error and keyboard screenshots reviewed—not only nonzero control bounds.
10. CI/JVM/protocol tests plus actual emulator interaction. No fixture result called real provider inference. Signed release only after acceptance; verify published manifest and APK certificate.
