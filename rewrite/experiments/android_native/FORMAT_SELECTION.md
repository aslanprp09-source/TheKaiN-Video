# Real progressive format selection in the internal main APK

The accepted runtime integration (PR #73, rebuild merge
`0d908102f717b7a88ebf91b2a4c7d8592eb9c4c8`) is incorporated by normal merge.
The source preparation changes from PR #74 are also incorporated from
rebuild merge `f20b6d7bcb990786c1cd7ec504e8ec015af336de`.
The bounded asset-read changes from PR #75 are incorporated from rebuild
merge `3f5df9549e2620a24ad5e847de9b71db63d82c99`.
The baseline contains 97 native cases per API, including two HTTPS terminal
cases and the strengthened frame-refusal case. This change adds two format
cases. A fresh 99-case matrix on the combined commit remains the acceptance
gate. The cold-start root cause in #61 remains open.

Issue #62 follows approved PR #57. This is a small continuation of stage D,
not a declaration of YouTube, arbitrary-site, separate-track or mux support.

## Behavior

The existing format selector now includes extracted dimensions when known:
`320 × 180 · MP4 · —` versus `160 × 90 · MP4 · —`. A known height without
width appears as `180p`; wholly unknown dimensions add no quality claim.
Choices sort by declared height/width/FPS descending, with unknowns last;
equal/wholly unknown choices retain their source order.
Unknown filesize/FPS/codecs stay unknown. Existing format IDs, selection,
download submission and direct/static-source paths are reused.

For the explicit internal runtime build, paste:

```
https://raw.githubusercontent.com/aslanprp09-source/TheKaiN-Video/<build-source>/rewrite/android/app/src/androidTest/assets/owned-formats-page.html
```

Replace `<build-source>` with the exact receipt's source commit, not a branch.
Real isolated CPython/pinned yt-dlp reads the repository-owned HTML page and
returns two actual MP4 candidates. The HTML declares true dimensions and
AVC/AAC codecs; the pinned extractor currently drops the HTML video codec,
so video codec, filesize and FPS deliberately remain unknown in the result.
No title/size/quality is synthesized from a test oracle for the application.

The original 160×90 fixture is unchanged at commit `11fa103624275958f089d9566c7722fc64133094`.
The new synthetic 320×180 fixture is immutable at `5e3b70b75a3d70780e49e24ddbf64a10356f2c09`.
Generation, real media properties and independent hashes are documented in
`rewrite/android/app/src/androidTest/assets/OWNED_FORMATS.md`.

## Authority and unchanged safety boundaries

The application separately grants exactly these immutable owned MP4 URLs.
The extractor still returns `download_enabled=false`. The old C2 page stays
analysis-only; the old D1 download page grants only its original fixture.
The new two-format page may grant both. Transfer admission separately checks
the exact two-URL set, MIME and persisted isolated backend. Queries, mutable
branch aliases, different repository paths and explicit-port aliases are
refused before creating a network worker or staging file. Host membership
alone never grants a transfer.

The Python isolated UID, typed metadata/AIDL, no main-process Python, ordinary
app-UID trusted disposable HTTPS Service, public-address/all-DNS checks,
socket-pinned system TLS, no redirects, fixed 512 MiB/30 s transfer cap,
sampled resource limits and confirmed process/Binder/Service/lease retirement
are unchanged from `PROGRESSIVE_TRANSFER.md`. No new permission, executable,
native library or dependency is packaged. Developer-only FFmpeg generates
synthetic fixtures; Android does not run FFmpeg in this stage.

The existing Room schema/migration, WorkManager, verification and scoped
publication are unchanged. Distinct selected URLs and verified output URIs
survive Activity recreation and reopening the actual Room database. Neither
a successful network receipt nor the selector's source declaration can mark
a job completed without the existing media verification.

## Acceptance

`OwnedFormatsUiTest` adds two cases on each native API26/29/35/36 matrix entry:

1. Real main Home input/Analyze → actual isolated extraction of both variants.
   Open the real selector, check distinct dimension labels, explicitly choose
   the higher variant first and the lower one next. For each choice, assert
   the persisted URL/backend, distinct actual output bytes/SHA-256, one H.264
   video track of the selected dimensions, one AAC audio track, real samples
   in both tracks and Android MediaPlayer playback. Recreate the Activity,
   reopen the database and check both original records and Open actions.
   Retain selector screenshots, history screenshot and typed process receipts.
   Format items expose their own resource semantics. The selector must have a
   full 48dp visible touch target and stable coordinates before its single tap.
   The options group has a localized accessibility description and its own
   resource ID. The test requires both items to be visible, enabled and clickable.
   A failing attempt independently captures a screenshot, bounded URL-redacted
   accessibility-node snapshot (also printed in the raw log), and hierarchy
   before cleanup changes UI. One diagnostic failure cannot erase the others.
2. Exact-grant negative cases must refuse four ungranted aliases before network,
   identity/progress callbacks or staging. No direct-backend fallback.

`formats-smoke.sh` and `formats_report.py` require both raw successful cases,
all current-source/API/page identities, both independently pinned media
oracles, distinct jobs/process operations, isolated Python, confirmed process
cleanup, both-track samples, playback, history and three PNGs. Missing results
or screenshots fail. Host negatives reject stale/wrong source, wrong variant,
missing audio, duplicate output, missing death/lease/Service and false receipt
completion. Another host test runs the real pinned extractor offline under
the installed audit hook over the committed HTML, checking both candidates
and unknown fields against actual committed fixture bytes/hashes.

The 95 earlier native cases, two terminal cases and two format cases make
**99 per native API**. The terminal and format host intake suites and native
drivers remain in the combined workflow.
All original 41 main API35 tests and standard
API26/29, JVM, Lint, host and CI-policy gates remain intact. Results and resource
measurements belong to the exact-HEAD PR evidence, not compilation claims.

## Earlier device failures

At source `9416bd4a594ec57f4a4c07278c20025bc4e98b76`, run46019812339 did not
pass any complete native API entry. API35 and29 exposed the separate broker
terminal-cause issue #64; API36 hit the still-unconfirmed source UI deadline
#61. API26 reached D2 but could not find the popup container after a real tap.
The [API26 evidence artifact](https://github.com/aslanprp09-source/TheKaiN-Video/actions/runs/46019812339/artifacts/15210275321)
shows both format rows visible in the failure screenshot. At that point the
popup held window focus and MainActivity was resumed and unlocked. The same
capture's accessibility hierarchy exposed the popup's `android:id/content`
container without the popup resource ID or menu item nodes. The driver now
exports bounded, redacted saved nodes directly into the host log.

The follow-up added accessible names and independent diagnostics. On
[`685f610` in #309](https://github.com/aslanprp09-source/TheKaiN-Video/actions/runs/46589651168/job/142450125743),
the popup was visible and both row IDs appeared in the raw accessibility
nodes. API26 reported the popup window at `[84,494][499,788]` while its nodes
were at `[84,1297][499,1591]`. The bounds did not intersect, so the rows
were flagged invisible and could not be selected through accessibility.

The selector now expands the choices in the activity's scrollable content
and brings the block into view above the fixed download button. The resource
IDs, localized description, descending order, 48dp targets and both real
selection taps remain part of acceptance. Both complete downloads and history
checks must pass on all four APIs.

At `051282a`, [#311](https://github.com/aslanprp09-source/TheKaiN-Video/actions/runs/46592644291)
passed all 99 cases on API26, API35 and API36. On API29, the real two-format
analysis reached the 30-second deadline before the selector opened. Resource
preparation took 20,243 ms. [PR #74](https://github.com/aslanprp09-source/TheKaiN-Video/pull/74)
buffered ZIP writes and added preparation timings. Its own matrix passed,
including the earlier single-format source scenario on API29. The two-format
scenario still requires the fresh combined matrix.

At `29130dc`, [#316](https://github.com/aslanprp09-source/TheKaiN-Video/actions/runs/46624488818)
passed all 99 cases on API26, API35 and API36. On API29, the preceding
single-format source analysis expired before D2 could run. The 23,906 ms
preparation included 21,533 ms in the asset-entry loop. [PR #75](https://github.com/aslanprp09-source/TheKaiN-Video/pull/75)
reduced asset-read allocations. Its own [#318](https://github.com/aslanprp09-source/TheKaiN-Video/actions/runs/46627789148)
passed all 97 cases per API, including the corresponding API29 analysis in
18,269 ms. The D2 cases require separate verification on the combined commit.

At `f731409`, [#322 on API29](https://github.com/aslanprp09-source/TheKaiN-Video/actions/runs/46635390600/job/142607222468)
reached READY for both C2 and D2. D2 resolved two variants in 8,124 ms and
loaded the first selection. After selecting the second variant, the queue
confirmation covered the primary download action before the second tap.
The failure screenshot and accessibility snapshot show the obstruction.
An initial layout moved the action above navigation but let transient feedback
cover the format selector in [standard CI #323](https://github.com/aslanprp09-source/TheKaiN-Video/actions/runs/46638963837).
The scaffold now measures a dedicated notification row above the action and
navigation, with the scrollable content ending above that row. The standard
Compose test holds the notification on screen while selecting a format,
checks that the row stays clear of the content and action, and taps the
enabled action. D2 still requires both transfers and history.

## Limits

Physical ARM64/current-source Samsung acceptance remains NOT_RUN. #46 and #61
remain unconfirmed; a successful emulator retry does not fix either. Sampled
RSS/CPU are not instantaneous hard limits or physical-device budgets. No
separate audio/video merging, unsupported format enablement, source thumbnail
invention, long-transfer acceptance or YouTube support is added. APK #89,
Windows race, long background, deep Doze and existing infrastructure issues
remain separate open work. `production_ready=false`; `automatic_publication=false`.
