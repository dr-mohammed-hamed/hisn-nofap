# adb-kt-local (Pinned Local Patch Module)

- **Upstream Repository**: `https://github.com/rhythmcache/adb-kt`
- **Pinned Upstream Version / Commit**: `v1.0.13` (`394dea235b4bfb2ebbfba5a821bbe4f6cd59e460`, 2026-09-20)
- **License**: Apache License 2.0 (see [`LICENSE`](./LICENSE))
- **SPAKE2 Dependency**: Uses the local pure-JVM `:spake2-compat` module (the project's API 26+ SPAKE2 implementation, unchanged) instead of the external `com.github.rhythmcache:spake2-kt` binary artifact.
- **Consumer ProGuard / R8 Rules**: Preserved verbatim from upstream under `src/main/resources/META-INF/proguard/adb-kt.pro` and `src/main/resources/META-INF/com.android.tools/r8/adb-kt.pro`.

## Minimal Local Diff vs. Upstream `394dea235b4bfb2ebbfba5a821bbe4f6cd59e460`

Exactly two files are modified relative to upstream `v1.0.13`:

1. `src/main/kotlin/io/github/rhythmcache/adb/connection/AdbConnection.kt`:
   - Rejects entry immediately when the caller's coroutine context is already cancelled (`ensureActive()`) or the connection scope is closed, and enforces a single monotonic deadline (`System.nanoTime()` + `withTimeoutOrNull(openTimeoutMs)`) started before `openChannel.send(reg)` covering queue wait, wire send, and peer reply.
   - Captures `val openSignal = CompletableDeferred<Int>()` locally before queueing `StreamReg`, eliminating the `shared.openSignal!!` `NullPointerException` race when `readerJob` processes an immediate `A_OKAY` or `A_CLSE` prior to `await()`.
   - Shares an atomic `OpenState` (`QUEUED`, `DISPATCHING`, `OPENED`, `ABORTED_BEFORE_SEND`, `ABORTED_AFTER_SEND`), monotonic open deadline, and timeout-scope `Job` (`openAttemptJob`) between `open()`, `regJob`, and `dispatch()`.
   - In `regJob`, checks `isOpenExpiredOrCancelled()` (monotonic deadline + `!openAttemptJob.isActive`) before allocating and again *after* acquiring `streamsMutex` right before committing `QUEUED -> DISPATCHING` and inserting `streams[localId]`, releasing `streamsMutex` before calling `transport.send()`. Because liveness and expiration are checked directly on the shared attempt metadata, expired or cancelled queued requests are skipped even if the caller's dispatcher has not resumed `open()` yet.
   - In `dispatch(OKAY)`, checks `!entry.isOpenExpiredOrCancelled()` only on the initial `A_OKAY` (`entry.remoteId == null`, never on already-opened streams). If the open attempt already timed out or was cancelled before the first `A_OKAY` arrived, it transitions atomically to `ABORTED_AFTER_SEND`, removes the stream, and sends a single `A_CLSE` via `enqueueClose()` without waiting for caller resumption and without tearing down the healthy session.
   - Guarantee boundary: once committed and handed to `transport.send()`, an in-flight `A_OPEN` packet cannot be retracted on the wire, and for state-mutating commands the device-side effect remains unknown until verified by the caller; `abortOpen()` is idempotent so `A_CLSE` is sent at most once.
2. `src/main/kotlin/io/github/rhythmcache/adb/connection/AdbStream.kt`:
   - Adds `OpenState`, `@Volatile var remoteId`, `openState`, monotonic open deadline fields, `openAttemptJob`, and `isOpenExpiredOrCancelled()` on internal `StreamShared`.
   - Replaces `val current = pending!!` in `AdbStream.read()` with a non-null local reference (`pending ?: run { ... }`) while preserving `pendingOffset` and EOF semantics.

No cryptographic algorithms, pairing math, TLS protocols, library versions, or ADB wire framing semantics were modified.
