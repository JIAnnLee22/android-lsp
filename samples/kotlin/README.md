# A03/A04: headless Kotlin semantic replay

[A.kt](A.kt) defines `fun value() = "ok"`. [B.kt](B.kt) uses `value().length` and `sample.jar.Library.value().size()`. The Java class in [Library.java](java/sample/jar/Library.java) is compiled with `--release 17` into a separate JAR; only its binary is put on the analyzed classpath.

From the repository root (JDK 17+; no Android SDK):

```sh
./gradlew :kotlin-engine:validateSemantics  # also part of :kotlin-engine:check
./gradlew --max-workers=1 :kotlin-engine:benchmarkSemanticsFresh :kotlin-engine:benchmarkSemanticsReused
python3 samples/kotlin/summarize.py kotlin-engine/build/semantic-benchmarks
```

The validation fails on stale or incorrect results: `value()` jumps to the actual source identifier in `A.kt`; Java static method/return type and accessible member `size()` resolve, but private `sizeHidden()` is filtered. Changing only the in-memory `A.kt` from `String` to `Int` removes `length` and reports `UNRESOLVED_REFERENCE` at the old access; undo clears the error. The replay also checks a bare dot, removal of `A.kt`, same-named files from different packages, JAR removal/restoration, and UTF-16/CRLF navigation and replacement. The disk fixtures stay unchanged. This is an engine-level replay, not a stdio/protocol or Android SDK test.

## Recorded benchmark

[Raw fresh CSV](measurements/fresh.csv) · [Raw reused CSV](measurements/reused.csv). Baseline repository `882b0e5` plus this change; Linux x86-64 7.2.9-zen1, Intel i5-10400 (6 cores / 12 logical CPUs), 62 GiB RAM, OpenJDK 21.0.12.1 and Gradle wrapper 9.1.0. One independent `-Xmx768m` JVM per mode, warmed Gradle/dependency cache, fresh mode first. Each starts with one cold analysis, then 20 warmups, then 200 measured alternating unsaved edits. The measured `B.kt` keeps the valid `length` usage and adds `fun complete() = value().` for completion. Every row asserts the expected return type, candidate, diagnostic, definition and JAR type. Both runs passed all 200 measured edits with matching semantic fingerprints across all 221 rows. No cancellation/timeouts were exercised.

| Mode | Project hosts / FIR sessions (221 operations) | Cold edit → completion | Analyze P50 / P95 | Edit → completion P50 / P95 | Definition P50 / P95 | Peak RSS |
|---|---:|---:|---:|---:|---:|---:|
| Fresh engine each time | 221 / 221 | 1,982.96 ms | 48.54 / 71.93 ms | 53.38 / 84.75 ms | 0.064 / 0.137 ms | 658,684 KiB |
| Reused engine, same binary classpath | 1 / 221 | 1,996.17 ms | 39.00 / 53.29 ms | 43.48 / 61.28 ms | 0.066 / 0.128 ms | 769,728 KiB |

`analyze_ns` includes FIR diagnostics; `completion_ns` includes the first per-file FIR lookup index for that snapshot; the subsequent definition query uses the index. Edit → completion percentiles are taken from per-row sums. Cold means first in-process analysis plus the first completion, not JVM startup or Gradle configuration. `rss_kib`/`peak_rss_kib` read Linux `VmRSS`/`VmHWM` from the analysis JVM (not the Gradle daemon); these fields are blank on other platforms. Reports go to `kotlin-engine/build/semantic-benchmarks/`. Run `python3 samples/kotlin/summarize.py` without arguments to summarize the recorded files; `-PsemanticIterations=N` on Gradle adjusts new measured runs.

Reuse improved latency in this run but increased peak RSS, and the K2 semantic session still rebuilt on every changed snapshot. Neither the timings nor the memory profile establish a production incremental backend. See the [engine decision record](../../kotlin-engine/README.md) for the lifecycle and gaps.
