# Android LSP stdio acceptance checks

Run from the repository root on a POSIX system with Python 3.9+ (standard library only):

```sh
./gradlew :server:installDist
python3 -B integration-tests/run.py
python3 -B integration-tests/run.py --suite resources --latency-json /tmp/android-lsp-latency.json
```

`run.py` launches `server/build/install/android-lsp/bin/android-lsp` directly. The Gradle command above builds the distribution; the client never invokes Gradle. `--server PATH` can point to another installed launcher, and `--timeout SECONDS` bounds each protocol wait, write, and shutdown (60 seconds by default). A check failure exits nonzero and prints the failed check plus the available tail of server stderr.

- **A07 / T01:** initialize with `sample.app`, `trusted: false`, and `debug`; query XML, execute `android.status`, select `release`, and query again. The temporary workspace contains Gradle wrapper, PATH, and settings-evaluation sentinels. The client also checks the isolated Gradle home for daemon logs and compares the workspace to its starting snapshot.
- **T02:** change unsaved `A.kt` from String to Int and back while `B.kt` stays open and untouched; check completion and versioned pushed diagnostics at `value().length`. `--suite resources` skips this ordinary Kotlin semantics check, but still exercises Kotlin `R.string` resource projection.
- **T03:** check Kotlin and layout resource completion, definition, and diagnostic changes after renaming `welcome` in an unsaved values XML, restoring it on a different line, then closing a second unsaved rename. Generated/stale `R` artifacts are not part of this fixture.
- **T06 / A07:** send two edits back to back, verify the latest diagnostic version and explicit clearing, reopen from disk, and check versioned diagnostics again. The check detects late publications during bounded observation windows; it does not force server scheduling with private test hooks. Cancellation accepts either LSP `RequestCancelled` or a correct completion that won the race, then checks another request and normal `shutdown`/`exit`.
- **T07:** send sequential UTF-16 incremental ranges in a single change notification on a CRLF document with Chinese and emoji under a path with spaces. Apply the returned completion replacement to the middle of a token and verify that the rest of the document is unchanged and definition resolves.

`--latency-json PATH` writes raw single-run samples (monotonic milliseconds for request round trips and observed diagnostic transitions); use `-` for JSON on stdout with check output on stderr. These are smoke-run timings, not a performance benchmark or pass/fail budget.
