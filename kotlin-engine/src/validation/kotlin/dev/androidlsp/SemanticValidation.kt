package dev.androidlsp

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText

fun main(args: Array<String>) {
    val sample = Sample(Path.of(args[0]), Path.of(args[1]))
    when (val mode = args[2]) {
        "validate" -> validate(sample)
        "fresh", "reused" -> benchmark(sample, mode, args[3].toInt(), Path.of(args[4]))
        else -> error("Unknown validation mode: $mode")
    }
}

private class Sample(root: Path, jar: Path) {
    val a = root.resolve("A.kt")
    val b = root.resolve("B.kt")
    val aText = a.readText()
    val bText = b.readText()
    val intText = aText.replace("\"ok\"", "42")
    val model = Compilation("jvm", null, null, null, listOf(root), emptyList(), listOf(jar))
    val callOffset = bText.indexOf("value()")
    val lengthOffset = bText.indexOf(".length") + 1
    val useTarget = Target(a, Span(4, 9))

    fun snapshot(aText: String = this.aText, bText: String = this.bText): Snapshot = Snapshot(model, mapOf(a to aText, b to bText))

    fun checkEdit(analysis: KotlinAnalysis, isInt: Boolean) {
        val member = analysis.query(b, lengthOffset + 2)
        val call = analysis.query(b, callOffset + 2)
        val issues = analysis.diagnostics.getValue(b)
        check(call.definitions == listOf(useTarget)) { "Wrong definition: $call" }
        val type = if (isInt) "kotlin.Int" else "kotlin.String"
        check(call.hover?.endsWith(": $type") == true) { "Wrong hover after edit: $call" }
        if (isInt) {
            check(issues.any { it.code == "UNRESOLVED_REFERENCE" && it.span == Span(lengthOffset, lengthOffset + 6) }) { "Missing error: $issues" }
            check(member.candidates.none { it.label == "length" } && member.hover == null) { "Stale String result: $member" }
        } else {
            check(analysis.diagnostics.values.flatten().isEmpty()) { "Unexpected diagnostics: ${analysis.diagnostics}" }
            check(member.candidates.any { it.label == "length" && it.replace == Span(lengthOffset, lengthOffset + 6) }) { "Missing length: $member" }
        }
    }
}

private fun validate(sample: Sample) = with(sample) {
    KotlinEngine().use { engine ->
        val initial = engine.analyze(snapshot())
        checkEdit(initial, isInt = false)
        val member = initial.query(b, bText.indexOf(".size()") + 3)
        check(member.candidates.map { it.label } == listOf("size")) { "Java scope or visibility: $member" }
        check(member.hover?.endsWith(": kotlin.Int") == true && member.definitions.isEmpty()) { "Java member hover: $member" }
        val javaCall = initial.query(b, bText.lastIndexOf("value()") + 2)
        check(javaCall.hover?.contains("sample.jar.Library.Box") == true && javaCall.candidates.any { it.label == "value" }) {
            "JAR static method/type not resolved: $javaCall"
        }
        val xml = a.resolveSibling("ignored.xml")
        check(engine.analyze(snapshot().let { it.copy(files = it.files + (xml to "<broken")) }) === initial)
        check(initial.query(xml, 0) == Answer() && xml !in initial.diagnostics)

        val changed = engine.analyze(snapshot(aText = intText))
        checkEdit(changed, isInt = true)
        check(initial.query(b, callOffset) == Answer() && initial.diagnostics.getValue(b).isEmpty())
        check(a.readText() == aText && b.readText() == bText) { "Analysis wrote to sample files" }
        val restored = engine.analyze(snapshot())
        checkEdit(restored, isInt = false)

        val base = snapshot()
        val withoutA = engine.analyze(base.copy(files = base.files.filterKeys { it != a }))
        val missing = withoutA.query(b, callOffset + 2)
        check(missing.definitions.isEmpty()) { "Definition after deleting A.kt: $missing; ${withoutA.diagnostics}" }
        check(withoutA.diagnostics.getValue(b).any { it.code == "UNRESOLVED_REFERENCE" && it.span == Span(callOffset, callOffset + 5) }) {
            "Deleting A.kt did not invalidate value(): ${withoutA.diagnostics}"
        }
        val shadow = a.resolveSibling("other package").resolve("A.kt")
        checkEdit(engine.analyze(base.copy(files = base.files + (shadow to "package other\n$aText"))), isInt = false)

        val incomplete = "fun use() = value()."
        val open = engine.analyze(snapshot(bText = incomplete))
        check(open.query(b, incomplete.length).candidates.any { it.label == "length" && it.replace == Span(incomplete.length, incomplete.length) }) {
            "No completion at a bare dot: ${open.query(b, incomplete.length)}"
        }
        check(open.diagnostics.getValue(b).any { it.code == "SYNTAX" })
        check(engine.analyze(snapshot(intText, incomplete)).query(b, incomplete.length).candidates.none { it.label == "length" })

        val extraA = "class Box\n$aText"
        val extraB = "fun typed(x: Box) = (value()).length"
        val extra = engine.analyze(snapshot(extraA, extraB))
        check(extra.query(b, extraB.indexOf("Box") + 1).definitions == listOf(Target(a, Span(6, 9))))
        check(extra.query(b, extraB.indexOf("length") + 2).candidates.any { it.label == "length" })

        val crlf = "// 汉字 😀\r\n"
        val unicodeB = crlf + bText.replace("\n", "\r\n")
        val unicodeAnalysis = engine.analyze(snapshot(crlf + aText, unicodeB))
        check(unicodeAnalysis.query(b, crlf.length + callOffset + 2).definitions.single().span == Span(crlf.length + 4, crlf.length + 9))
        val unicodeMember = unicodeAnalysis.query(b, crlf.length + lengthOffset + 2).candidates.single { it.label == "length" }
        check(unicodeB.substring(unicodeMember.replace.start, unicodeMember.replace.end) == "length")

        val withoutJar = engine.analyze(base.copy(model = model.copy(classpath = emptyList())))
        check(withoutJar.diagnostics.getValue(b).any { it.code == "UNRESOLVED_REFERENCE" })
        checkEdit(engine.analyze(base), isInt = false)
    }
    println("Validated FIR: source definitions, JAR types/members, unsaved edit/undo/delete, bare-dot recovery and UTF-16 ranges")
}

private fun benchmark(sample: Sample, mode: String, iterations: Int, report: Path) = with(sample) {
    require(iterations > 0)
    Files.createDirectories(report.parent)
    val incomplete = bText + "\nfun complete() = value()."
    val good = snapshot(bText = incomplete)
    val bad = snapshot(intText, incomplete)
    val warmups = 20
    val reused = if (mode == "reused") KotlinEngine() else null
    val dependencyQuery = bText.lastIndexOf("value()") + 2
    try {
        Files.newBufferedWriter(report).use { csv ->
            csv.appendLine("mode,phase,iteration,return_type,analyze_ns,completion_ns,definition_ns,close_ns,rss_kib,peak_rss_kib,candidates,has_length,unresolved,semantic_hash")
            repeat(1 + warmups + iterations) { index ->
                val phase = when {
                    index == 0 -> "cold"
                    index <= warmups -> "warmup"
                    else -> "measure"
                }
                val isInt = index % 2 == 1
                val started = System.nanoTime()
                val engine = reused ?: KotlinEngine()
                val analysis = engine.analyze(if (isInt) bad else good)
                val analyzed = System.nanoTime()
                val candidates = analysis.query(b, incomplete.length).candidates
                val completed = System.nanoTime()
                val definition = analysis.query(b, callOffset + 2)
                val defined = System.nanoTime()
                val dependency = analysis.query(b, dependencyQuery)
                val closing = System.nanoTime()
                if (reused == null) engine.close()
                val closed = System.nanoTime()

                val length = candidates.any { it.label == "length" }
                val unresolved = analysis.diagnostics.getValue(b).any { it.code == "UNRESOLVED_REFERENCE" && it.span.start == lengthOffset }
                val type = if (isInt) "Int" else "String"
                check(length != isInt && unresolved == isInt && definition.definitions == listOf(useTarget) &&
                    definition.hover?.endsWith(": kotlin.$type") == true && dependency.hover?.contains("sample.jar.Library.Box") == true) {
                    "Wrong benchmark result: $mode/$index $definition ${analysis.diagnostics}"
                }
                val status = processMemory()
                val hash = listOf(candidates, definition, dependency, analysis.diagnostics).hashCode()
                csv.appendLine(listOf(mode, phase, index, type, analyzed - started, completed - analyzed, defined - completed,
                    closed - closing, status["VmRSS:"].orEmpty(), status["VmHWM:"].orEmpty(), candidates.size, length, unresolved, hash).joinToString(","))
            }
        }
    } finally {
        reused?.close()
    }
    println("$mode: $iterations measured edits passed; raw timings: $report")
}

private fun processMemory(): Map<String, String> {
    val status = Path.of("/proc/self/status")
    return if (!Files.isReadable(status)) emptyMap() else Files.readAllLines(status).mapNotNull { line ->
        val fields = line.split(' ', '\t').filter(String::isNotEmpty)
        if (fields.firstOrNull() in setOf("VmRSS:", "VmHWM:")) fields[0] to fields[1] else null
    }.toMap()
}
