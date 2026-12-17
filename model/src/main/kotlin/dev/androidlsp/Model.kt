package dev.androidlsp

import java.nio.file.Path

/** All offsets refer to UTF-16 code units in the exact input snapshot. End is exclusive. */
data class Span(val start: Int, val end: Int)
data class Target(val path: Path, val span: Span)
data class Issue(val span: Span, val code: String, val message: String)
data class Candidate(val label: String, val detail: String, val replace: Span)
data class Answer(val candidates: List<Candidate> = emptyList(), val definitions: List<Target> = emptyList(), val hover: String? = null)

data class Compilation(
    val variant: String,
    val namespace: String?,
    val applicationId: String?,
    val compileSdk: String?,
    val sources: List<Path>,
    /** Lowest priority first. */
    val resources: List<Path>,
    val classpath: List<Path>,
    val issues: List<String> = emptyList(),
    /** Current variant's generated source roots from the trusted build model; empty in static mode. */
    val generatedSources: List<Path> = emptyList(),
)

data class Snapshot(val model: Compilation, val files: Map<Path, String>)
