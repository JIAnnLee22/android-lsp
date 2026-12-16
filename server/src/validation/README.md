# A06: R.string projection validation

Run directly or as part of `:server:check`:

```sh
./gradlew :server:validateProjection
```

The runner compiles the checked-in Java fixtures using JDK 17+; no Android SDK
or Gradle Android project is needed. It runs the server's projection against
K2 with fresh immutable snapshots, both without build outputs and with a stale
R in a JAR or an exploded classpath. It checks that the live field resolves
through the virtual definition to the exact XML name span, obsolete fields
and nested types disappear, and other classes from the same JAR still resolve.
It also checks path reuse on unsaved edits, archive invalidation after a rebuild,
unchanged original inputs, and cleanup when the projection closes. This runner
does not exercise stdio, session wiring, or latency.

K2 source shadowing alone is insufficient: direct `R.string` queries see the
source object, but stale nested classes can still resolve through imports and
Java return types. Filter the classes that the resource index owns, not whole
classpath entries. Directory outputs with stale R are watched after copying;
archives use file metadata to invalidate the cached copy. Replaced copies are
kept until close so already mounted snapshots retain valid classpath paths.
