# Source-analysis timeout diagnostics — issue #61

Native287 on PR66 source `c800707d22da1ebac446dc387020d1088444f800` passed
the strict HTTPS crash/readiness/terminal-cause tests on API29, but the
unchanged main source UI failed to reach READY. Job140662559390 retained
operation `f4af8652-4591-4cea-9a38-4bee14fdb768`: error2, elapsed30246ms,
worker8508, protection255, confirmed death, HTTPS requests0, result calls0.
The supervisor reported `NATIVE_BOOTSTRAP_6` followed by EOF on forced
retirement. Stage6 is emitted **after** Py_InitializeFromConfig succeeds;
zero result calls is not proof that Python never initialized. The exact
stall remains unconfirmed. This diagnostic branch is not a timeout fix.

Each source operation now records first timestamps for14 fixed owner stages:
submission, preparation, resources ready, network client created, binding,
Service connection, authenticated supervisor and announced child, armed limits, Python
dispatch entered, first fetch enter/return, retiring and completed. These
observations are separate from the original six-state OperationTrace and
cannot authorize success, death, cleanup or admission. The first timestamp
of each enum value is retained; bounded snapshots contain no URL or user data.
Original deadline/retirement/resource gates and wire protocol are unchanged.

The source journal also retains actual python_entered, observer PID, sample
count and exit signal/code independently of the result's python_calls. The
trusted Service records fixed dispatch-handshake/running and fetch-pending/
returned phases with the validated operation UUID, without new AIDL methods,
child opcodes or Python APIs. JNI code, dependencies and fences are unchanged.

On a failed bridge attempt, the driver collects the existing owner runtime
journal and source journal, correlates **the same operation ID and worker
identity**, and prints whitelisted phase/resource/HTTPS readiness fields into
the raw host log. It explicitly retrieves fixed supervisor lifecycle logs.
Instrumentation System.out is not guaranteed to appear in am instrument
output; absence of its marker alone does not prove diagnostic capture failed.
Missing/stale/ambiguous/malformed or oversized evidence prints unavailable,
retains the original test failure and never grants acceptance. Original
artifacts remain available; primary source history is not truncated by this
change. Host negatives check identity, bounds, false proof and secret omission.

This branch targets approved rebuild4086 separately from runtime PR66 and
format PR63. All95 existing native cases and all41 main API35 tests remain
mandatory, alongside API26/29, JVM, Lint, host and policy. Compilation with
cached native assets is not runtime evidence. Even a complete successful
matrix validates the diagnostic candidate, not #61's root-cause correction.

Next, compare measured preparation/bind/dispatch/fetch gaps on a real failing
attempt. Do not increase30s source deadlines,35s UI waits or2500ms retirement,
retry until green, weaken proof, or infer successful timeout from missing data.
Physical ARM64/Samsung remains NOT_RUN; no unchanged phone rerun is requested.
APK89, Windows race, long background, deep Doze and other open gates remain
separate. Main, branch protection, signing, release/publication and network
scope are unchanged. production_ready=false; automatic_publication=false.

## Resource preparation follow-up

On the D2 candidate `051282a`, [#311 API29](https://github.com/aslanprp09-source/TheKaiN-Video/actions/runs/46592644291/job/142458530791)
failed before format selection. The correlated operation reached Python and
completed an HTTPS fetch, then reached the existing deadline at 30,092 ms.
Preparation took 20,243 ms, service binding 3,458 ms and the first fetch
1,745 ms. Other operations in the same job also slowed across several
stages. The preparation interval included the guard and descriptor work,
so it could not identify the fraction spent writing the ZIP.

The owner now buffers writes beneath `ZipOutputStream` with a fixed 64 KiB
buffer. The ZIP entry order and contents, individual SHA-256 and CRC checks,
full on-disk ZIP SHA-256, deadline checks and sealing path remain in force.
An eight-run Linux JDK probe across 3,252 existing assets measured median ZIP
construction time of 592 ms before buffering and 185 ms with buffering. The
eight archives had identical SHA-256. A separate same-run asset probe measured
317,030 delegate writes before buffering and 744 with buffering, with
byte-identical ZIP output. Android timing still requires on-device evidence.

The existing bounded source timeline now records guard creation, inventory
read, ZIP entries written, ZIP finalization and ZIP digest completion.
`RESOURCES_READY` follows descriptor preparation and unlink. Legacy
14-stage receipts retain their original whitelist. The 19-stage receipts
grant no new authority and contain elapsed and wall-clock timestamps only.
The current accepted base includes 97 native cases per API. A fresh
source-built matrix and the original product, JVM, Lint, host and policy
gates validate this change. #61 remains open pending exact-source evidence.

## Per-resource allocations

The combined D2 commit `29130dc` reached the 30-second source deadline in
the earlier single-format UI test on
[#316 API29](https://github.com/aslanprp09-source/TheKaiN-Video/actions/runs/46624488818/job/142568443765).
The owned runtime journal recorded 23,906 ms of preparation, including
21,533 ms in the asset entry loop. Binding took 4,696 ms. The worker never
entered Python and the broker received zero requests for this operation.
Several earlier operations in the same job completed preparation in
roughly 1,700 ms. The entry loop timing includes reads, hashing and writes.

Each entry now reads into one array sized by its validated inventory length.
The reader checks cancellation and the absolute deadline before allocating,
before reads of up to 16 KiB, and before checking EOF. It rejects short or
overlong assets. The loop reuses its SHA-256 and CRC32 instances for the next
entry. The owner still validates every SHA-256 and independently rehashes
the finished ZIP before handing off the unlinked read-only descriptor.

An eight-run Linux JDK probe modeled both read loops against 3,252 runtime
assets. Median cumulative thread allocation fell from 203.6 MB to 56.3 MB.
All output archives shared the same SHA-256. This measures host allocations
during construction. Android latency and resident memory require device
evidence. The existing Android asset-cancellation case also exercises exact
and empty assets, truncated and overlong inputs, the per-entry limit,
the absolute deadline and cancellation between chunks.

## Owner preparation CPU time

On protected `6f522c2`, the existing owned-source UI operation in
[#338 API 29](https://github.com/aslanprp09-source/TheKaiN-Video/actions/runs/46875012968/job/143446896551)
retired at 30,235 ms. It spent 21,877 ms preparing resources, including
19,566 ms in the asset entry loop, then 5,322 ms binding the service. The
worker had reached child announcement, with zero Python calls and zero
HTTPS requests. The timeline ends before Python entry. The same-tree control in
[#336 API 29](https://github.com/aslanprp09-source/TheKaiN-Video/actions/runs/46865817913/artifacts/15599926433)
prepared its assets in 10,881 ms. These are elapsed-time observations from
separately scheduled guests.

The owner now records cumulative `preparation_cpu_ms` alongside elapsed
time on the preparation executor. Subtract successive readings to measure
CPU time at the guard, inventory, ZIP entries, finalization, full digest and
resource handoff boundaries. An exception before the resources are ready
ends that series at `PREPARATION_INTERRUPTED` after resource preparation
unwinds. Each operation starts the CPU counter at zero. The bounded
timeline accepts historical 14- and
19-stage journals. The new observations are diagnostic only.

Run the existing owned-source UI and early cancellation cases with the full
native matrix. Match `main/ui.json`'s operation ID to `main-runtime-journal.jsonl`
in the device artifact. Compare the preparation CPU and elapsed intervals
for that operation. The difference includes scheduler delays, I/O and
other waits. These counters alone cannot distinguish them. The
existing 30-second analysis deadline and resource verification apply to
each observation. Issue #61 tracks the remaining latency investigation.

## API 29 scheduler capture

After the normal native run has finished and saved its evidence, a disposable
API 29 guest can capture separate Perfetto traces of the existing owned-source
Home test. Each profile starts a fresh app process. The driver keeps the original
test exit status and gives the captures a bounded window. CI saves each trace,
instrumentation result, exact configuration and copied journals under
`source-scheduler/`.

The comparison on `be3b04c` used the original system animation scale, then
zero, then the original scale restored. Under the restored and initial scale,
preparation took 4.995 and 5.159 seconds. It took 1.007 seconds at scale zero.
The system setting applies to multiple animations. [The three captures and journals](https://github.com/aslanprp09-source/TheKaiN-Video/actions/runs/47065225387/artifacts/15700781402)

The indicator comparison keeps the app and test APKs, guest and all three
system animation scales fixed. The same test renders the original Home analysis
indicator, a stationary indeterminate indicator, then the original again.
The override is supplied by instrumentation only to the internal debug build.
The comparison reads the animation scales before and after each capture. It
requires the same values throughout and a positive or unset animator scale.
The test marker `TheKaiN indicator animated` or `TheKaiN indicator static`
starts when Compose places the indicator and closes when it leaves composition.
Use that slice in the source owner's process to check that the intended
indicator was present during preparation.

In the trace, find the closed `TheKaiN prepare <UUID>` slice on the preparation
thread of `com.thekain.video.rebuild`. Match its operation ID and owner PID
against the captured runtime and source journals. Clip scheduler state durations
to that slice. `Running` is scheduled execution, `R` and `R+` are runnable
intervals and other states describe the recorded waits. Report missing intervals
and trace loss with the result. A sleeping or uninterruptible thread state
alone does not identify an I/O wait. The separate capture includes tracing
overhead and uses the existing 30-second analysis budget.
