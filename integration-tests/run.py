#!/usr/bin/env python3
"""Black-box acceptance checks for the installed Android LSP server."""

import argparse
import json
import math
import os
from pathlib import Path
import sys
import tempfile
import time
from urllib.parse import unquote, urlsplit

from lsp_client import LspClient, ProtocolError


LAUNCHER = Path(__file__).resolve().parents[1] / "server/build/install/android-lsp/bin/android-lsp"
DIAGNOSTICS = "textDocument/publishDiagnostics"
NAMESPACE = "sample.app"
STRINGS = '''<resources>
    <string name="welcome">Welcome</string>
</resources>
'''
LAYOUT = '''<TextView xmlns:android="http://schemas.android.com/apk/res/android"
    android:layout_width="wrap_content" android:layout_height="wrap_content"
    android:text="@string/welcome" />
'''
KOTLIN_A = 'package sample.app\n\nfun value() = "ok"\n'
KOTLIN_B = 'package sample.app\n\nfun useValue() = value().length\n'
KOTLIN_R = 'package sample.app\n\nval labelId = R.string.welcome\n'
UTF16_LAYOUT = LAYOUT.replace('android:text=', 'android:contentDescription="😀中" android:text=').replace("\n", "\r\n")


def require(condition, message):
    if not condition:
        raise ProtocolError(message)


def position(text, index):
    """Translate a Python string index into the negotiated LSP UTF-16 position."""
    before = text[:index]
    return {"line": before.count("\n"), "character": len(before.rsplit("\n", 1)[-1].encode("utf-16-le")) // 2}


def point(text, needle, within=0):
    return position(text, text.index(needle) + within)


def index_at(text, pos):
    lines = text.split("\n")
    line, character = pos["line"], pos["character"]
    require(0 <= line < len(lines), f"LSP position outside document: {pos!r}")
    prefix = lines[line].removesuffix("\r").encode("utf-16-le")
    require(0 <= character * 2 <= len(prefix), f"LSP position outside line: {pos!r}")
    try:
        offset = len(prefix[:character * 2].decode("utf-16-le"))
    except UnicodeDecodeError as exc:
        raise ProtocolError(f"LSP position splits a surrogate pair: {pos!r}") from exc
    return sum(len(previous) + 1 for previous in lines[:line]) + offset


def file_uri_matches(uri, path):
    parsed = urlsplit(uri)
    return parsed.scheme == "file" and parsed.netloc in ("", "localhost") and Path(unquote(parsed.path)) == path


def open_doc(client, path, language, text, version=1):
    client.notify("textDocument/didOpen", {"textDocument": {
        "uri": path.as_uri(), "languageId": language, "version": version, "text": text,
    }})


def change_doc(client, path, version, *changes):
    client.notify("textDocument/didChange", {
        "textDocument": {"uri": path.as_uri(), "version": version}, "contentChanges": list(changes),
    })


def incremental_change(text, start, end, replacement):
    return {"range": {"start": position(text, start), "end": position(text, end)}, "text": replacement}


def close_doc(client, path):
    client.notify("textDocument/didClose", {"textDocument": {"uri": path.as_uri()}})


def at(path, pos):
    return {"textDocument": {"uri": path.as_uri()}, "position": pos}


def completions(result):
    if isinstance(result, dict):
        result = result["items"]
    require(result is None or isinstance(result, list), f"invalid completion result: {result!r}")
    return result or []


def locations(result):
    return result if isinstance(result, list) else [result] if result is not None else []


def hits(text, span, needle):
    start = index_at(text, span["start"])
    end = index_at(text, span["end"])
    target = text.index(needle)
    return start < target + len(needle) and (end > target or start == end == target)


def require_definition(client, source, pos, target, target_text, name):
    found = locations(client.request("textDocument/definition", at(source, pos)))
    require(any(file_uri_matches(item["uri"], target) and hits(target_text, item["range"], name) for item in found),
            f"{source.name}: expected definition at {target.name}:{point(target_text, name)}, got {found!r}")


def diagnostics_for(client, path, start, predicate, description):
    try:
        return client.wait_notification(
            DIAGNOSTICS, start,
            lambda params: file_uri_matches(params["uri"], path) and predicate(params),
            f"{path.name}: {description}",
        )
    except TimeoutError as exc:
        seen = [msg["params"] for msg in client.notifications[start:]
                if msg["method"] == DIAGNOSTICS and file_uri_matches(msg["params"]["uri"], path)]
        raise ProtocolError(f"{exc}; recent publications: {seen[-3:]!r}") from exc


def require_diagnostics(client, path, version, start, started, predicate, description):
    index, params = diagnostics_for(client, path, start, lambda p: predicate(p["diagnostics"]), description)
    require(params.get("version") == version,
            f"{path.name}: expected diagnostic version {version}, got {params!r}")
    client.record(f"diagnostics: {description}", started)
    return index


class Workspace:
    def __init__(self, temp, suite):
        self.root = temp / "sample workspace 中文"
        self.values = self.write("src/main/res/values/strings.xml", STRINGS)
        self.layout = self.write("src/main/res/layout/main.xml", LAYOUT)
        self.untrusted_layout = self.write("src/main/res/layout/untrusted.xml", LAYOUT)
        self.resource_kotlin = self.write("src/main/kotlin/Resources.kt", KOTLIN_R)
        self.utf16_layout = self.write("src/main/res/layout/unicode.xml", UTF16_LAYOUT)
        self.race_layout = self.write("src/main/res/layout/race.xml", LAYOUT)
        if suite == "all":
            self.a = self.write("src/main/kotlin/A.kt", KOTLIN_A)
            self.b = self.write("src/main/kotlin/B.kt", KOTLIN_B)
        self.gradle_marker = temp / "gradle-invocations"
        self.gradle_home = temp / "gradle-home"
        self.bin = temp / "bin"
        self.write("settings.gradle", "new File(System.getenv('ANDROID_LSP_TEST_GRADLE_MARKER'))"
                   ".append('settings.gradle\\n')\nrootProject.name = 'protocol-test'\n")
        trap = '#!/bin/sh\nprintf "%s\\n" "$0" >> "$ANDROID_LSP_TEST_GRADLE_MARKER"\nexit 93\n'
        self.write("gradlew", trap).chmod(0o755)
        self.bin.mkdir()
        executable = self.bin / "gradle"
        executable.write_text(trap, encoding="utf-8")
        executable.chmod(0o755)

    def write(self, relative_path, text):
        path = self.root / relative_path
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(text.encode("utf-8"))
        return path

    def snapshot(self):
        return {p.relative_to(self.root): None if p.is_dir() else p.read_bytes() for p in self.root.rglob("*")}

    def environment(self):
        return {
            **os.environ,
            "ANDROID_LSP_TEST_GRADLE_MARKER": str(self.gradle_marker),
            "GRADLE_USER_HOME": str(self.gradle_home),
            "PATH": str(self.bin) + os.pathsep + os.environ.get("PATH", os.defpath),
        }

    def verify(self, before):
        if self.gradle_marker.exists():
            raise ProtocolError(f"untrusted workspace invoked Gradle: {self.gradle_marker.read_text().strip()}")
        require(not any((self.gradle_home / "daemon").glob("**/daemon-*.out.log")),
                "untrusted workspace started a Gradle daemon")
        after = self.snapshot()
        changed = sorted(str(path) for path in before.keys() | after.keys()
                         if path not in before or path not in after or before[path] != after[path])
        require(not changed, f"server altered the workspace on disk: {changed!r}")


def initialize(client, workspace):
    root = workspace.root.as_uri()
    result = client.request("initialize", {
        "processId": os.getpid(),
        "rootUri": root,
        "workspaceFolders": [{"uri": root, "name": workspace.root.name}],
        "capabilities": {
            "general": {"positionEncodings": ["utf-16"]},
            "textDocument": {"publishDiagnostics": {"versionSupport": True}},
        },
        "initializationOptions": {"namespace": NAMESPACE, "trusted": False, "variant": "debug"},
    })
    encoding = result["capabilities"].get("positionEncoding", "utf-16")
    require(encoding == "utf-16", f"server chose unexpected position encoding: {encoding!r}")
    client.notify("initialized", {})
    client.record("launch to initialized", client.started)


def check_untrusted(client, workspace):
    layout = workspace.untrusted_layout
    open_doc(client, layout, "xml", LAYOUT)
    pos = point(LAYOUT, "welcome", 2)
    require_definition(client, layout, pos, workspace.values, STRINGS, "welcome")
    client.request("workspace/executeCommand", {"command": "android.status"})
    client.request("workspace/executeCommand", {"command": "android.selectVariant", "arguments": ["release"]})
    client.request("workspace/executeCommand", {"command": "android.status"})
    require_definition(client, layout, pos, workspace.values, STRINGS, "welcome")
    close_doc(client, layout)


def candidate_names(items):
    # The display label can differ from the inserted text.
    names = set()
    for item in items:
        names.add(item["label"])
        if "insertText" in item:
            names.add(item["insertText"])
        if item.get("textEdit"):
            names.add(item["textEdit"]["newText"])
    return names


def check_kotlin(client, workspace):
    a, b = workspace.a, workspace.b
    open_doc(client, a, "kotlin", KOTLIN_A)
    open_doc(client, b, "kotlin", KOTLIN_B)
    params = at(b, point(KOTLIN_B, "length"))

    def candidates(expect_length):
        names = candidate_names(completions(client.request("textDocument/completion", params)))
        expected = "present" if expect_length else "absent"
        require(("length" in names) == expect_length,
                f"B.kt: expected length {expected}, got {sorted(names)!r}")

    candidates(True)
    start, started = len(client.notifications), time.monotonic()
    change_doc(client, a, 2, {"text": KOTLIN_A.replace('"ok"', "42")})
    # B is never edited: its diagnostic document version is 1 even as A changes.
    require_diagnostics(client, b, 1, start, started, lambda items: any(
        d.get("severity", 1) == 1 and hits(KOTLIN_B, d["range"], "length") for d in items
    ), "Int receiver invalidates length")
    candidates(False)
    require(a.read_bytes() == KOTLIN_A.encode("utf-8"), "A.kt edit must remain unsaved")

    start, started = len(client.notifications), time.monotonic()
    change_doc(client, a, 3, {"text": KOTLIN_A})
    require_diagnostics(client, b, 1, start, started, lambda items: not items, "String receiver clears errors")
    candidates(True)
    close_doc(client, a)
    close_doc(client, b)


def resource_candidates(items, name):
    return candidate_names(items).intersection({name, f"@string/{name}", f"R.string.{name}"})


def check_resource_overlay(client, workspace):
    values = workspace.values
    references = [(workspace.layout, "xml", LAYOUT), (workspace.resource_kotlin, "kotlin", KOTLIN_R)]
    open_doc(client, values, "xml", STRINGS)
    for path, language, text in references:
        open_doc(client, path, language, text)

    def check_references(target_text, renamed=False):
        for path, _, text in references:
            pos = point(text, "welcome", 2)
            if renamed:
                found = locations(client.request("textDocument/definition", at(path, pos)))
                require(not found, f"{path.name}: deleted welcome still has definitions: {found!r}")
            else:
                require_definition(client, path, pos, values, target_text, "welcome")
            items = completions(client.request("textDocument/completion", at(path, point(text, "welcome"))))
            require(bool(resource_candidates(items, "welcome")) != renamed,
                    f"{path.name}: incorrect welcome candidates after resource update: {sorted(candidate_names(items))!r}")
            require(bool(resource_candidates(items, "greeting")) == renamed,
                    f"{path.name}: incorrect greeting candidates after resource update: {sorted(candidate_names(items))!r}")

    def await_resource_diagnostics(start, started, missing):
        for path, _, text in references:
            def expected(items):
                return any(hits(text, d["range"], "welcome") for d in items) if missing else not items

            require_diagnostics(client, path, 1, start, started, expected,
                                "welcome removed" if missing else "welcome restored")

    check_references(STRINGS)
    renamed = STRINGS.replace('name="welcome"', 'name="greeting"')
    start, started = len(client.notifications), time.monotonic()
    change_doc(client, values, 2, {"text": renamed})
    await_resource_diagnostics(start, started, missing=True)
    check_references(renamed, renamed=True)
    require(values.read_bytes() == STRINGS.encode("utf-8"), "values edit must remain unsaved")

    # Restore the name at a different line to distinguish the overlay from a stale disk result.
    moved = STRINGS.replace("<resources>\n", "<resources>\n\n")
    start, started = len(client.notifications), time.monotonic()
    change_doc(client, values, 3, {"text": moved})
    await_resource_diagnostics(start, started, missing=False)
    check_references(moved)

    start, started = len(client.notifications), time.monotonic()
    change_doc(client, values, 4, {"text": renamed})
    await_resource_diagnostics(start, started, missing=True)
    start, started = len(client.notifications), time.monotonic()
    close_doc(client, values)
    await_resource_diagnostics(start, started, missing=False)
    check_references(STRINGS)
    for path, _, _ in references:
        close_doc(client, path)


def check_utf16(client, workspace):
    path = workspace.utf16_layout
    original = UTF16_LAYOUT
    open_doc(client, path, "xml", original)
    description = original.index("😀中")
    intermediate = original.replace("😀中", "🔍中文")
    deleted = intermediate.index("welcome") + 3  # remove the 'c', retaining a suffix to replace
    typed = intermediate[:deleted] + intermediate[deleted + 1:]
    change_doc(client, path, 2,
               incremental_change(original, description, description + len("😀中"), "🔍中文"),
               incremental_change(intermediate, deleted, deleted + 1, ""))

    caret = typed.index("welome") + 3
    items = completions(client.request("textDocument/completion", at(path, position(typed, caret))))
    matches = [item for item in items if resource_candidates([item], "welcome")]
    require(matches, f"UTF-16 completion did not offer welcome: {items!r}")
    edit = matches[0].get("textEdit")
    require(edit, f"welcome completion must supply an explicit replacement: {matches[0]!r}")
    span = edit.get("range", edit.get("replace"))
    require(span is not None, f"welcome completion has no replacement range: {edit!r}")
    start = index_at(typed, span["start"])
    end = index_at(typed, span["end"])
    name_start = typed.index("welome")
    reference_start = typed.index("@string/welome")
    require(start in (name_start, reference_start) and end == name_start + len("welome"),
            f"replacement must cover exactly the name or the whole resource reference: {edit!r}")
    applied = typed[:start] + edit["newText"] + typed[end:]
    require(applied == intermediate, f"replacement changed more than the resource name: {edit!r}; result={applied!r}")

    change_doc(client, path, 3, {"range": span, "text": edit["newText"]})
    require_definition(client, path, point(applied, "welcome", 2), workspace.values, STRINGS, "welcome")
    close_doc(client, path)


def check_diagnostic_race(client, workspace):
    path = workspace.race_layout
    quiet = min(0.25, client.timeout)

    def publications(start, end=None):
        return [msg["params"] for msg in client.notifications[start:end]
                if msg["method"] == DIAGNOSTICS and file_uri_matches(msg["params"]["uri"], path)]

    def check_quiet_after(start, description):
        client.observe(quiet)
        errors = [p for p in publications(start) if p["diagnostics"]]
        require(not errors, f"{description}: obsolete diagnostics resurfaced: {errors!r}")

    open_doc(client, path, "xml", LAYOUT)
    obsolete = LAYOUT.replace("welcome", "old_missing")
    latest = LAYOUT.replace('android:text="@string/welcome"',
                            'android:contentDescription="move diagnostic range" android:text="@string/new_missing"')
    start, started = len(client.notifications), time.monotonic()
    # Queue consecutive edits without waiting for debounce or any private server hook.
    change_doc(client, path, 2, {"text": obsolete})
    change_doc(client, path, 3, {"text": latest})
    current = require_diagnostics(client, path, 3, start, started, lambda items: any(
        hits(latest, d["range"], "new_missing") for d in items
    ), "rapid edits publish newest diagnostics")
    client.observe(quiet)
    for params in publications(current + 1):
        require(params.get("version") == 3 and any(
            hits(latest, d["range"], "new_missing") for d in params["diagnostics"]
        ), f"latest diagnostics were overwritten: {params!r}")

    close_doc(client, path)
    cleared, _ = diagnostics_for(client, path, current + 1, lambda p: not p["diagnostics"], "clear on close")
    for params in publications(current + 1, cleared):
        require(params.get("version") == 3, f"obsolete version before close clear: {params!r}")
    check_quiet_after(cleared + 1, "closed document")

    # Keep versions increasing across close/open so an old publication is distinguishable.
    open_doc(client, path, "xml", LAYOUT, version=4)
    require_definition(client, path, point(LAYOUT, "welcome", 2), workspace.values, STRINGS, "welcome")
    check_quiet_after(cleared + 1, "reopened disk snapshot")

    start, started = len(client.notifications), time.monotonic()
    change_doc(client, path, 5, {"text": obsolete})
    fresh = require_diagnostics(client, path, 5, start, started, lambda items: any(
        hits(obsolete, d["range"], "old_missing") for d in items
    ), "reopened document produces fresh diagnostics")
    close_doc(client, path)
    cleared, _ = diagnostics_for(client, path, fresh + 1, lambda p: not p["diagnostics"], "clear on second close")
    for params in publications(fresh + 1, cleared):
        require(params.get("version") == 5, f"obsolete version from an earlier document lifetime: {params!r}")
    check_quiet_after(cleared + 1, "closed reopened document")


def check_cancel(client, workspace):
    path = workspace.untrusted_layout
    open_doc(client, path, "xml", LAYOUT, version=2)
    params = at(path, point(LAYOUT, "welcome"))
    response = client.cancel_request("textDocument/completion", params)
    if "error" in response:
        require(response["error"]["code"] == -32800, f"unexpected cancel reply: {response!r}")
    else:
        require(resource_candidates(completions(response["result"]), "welcome"),
                f"completion won the cancellation race but did not return welcome: {response!r}")
    followup = completions(client.request("textDocument/completion", params))
    require(resource_candidates(followup, "welcome"), "server did not complete a request after cancellation")
    close_doc(client, path)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--server", type=Path, default=LAUNCHER, help="override the installed server launcher")
    parser.add_argument("--suite", choices=["all", "resources"], default="all",
                        help="resources skips the ordinary Kotlin String/Int test")
    parser.add_argument("--timeout", type=float, default=60.0,
                        help="seconds per protocol wait, write, or shutdown (default: 60)")
    parser.add_argument("--latency-json", help="write timing samples to PATH, or use '-' for stdout", metavar="PATH")
    args = parser.parse_args()
    if not math.isfinite(args.timeout) or args.timeout <= 0:
        parser.error("--timeout must be a finite positive number")
    launcher = args.server.resolve()
    if not launcher.is_file() or not os.access(launcher, os.X_OK):
        parser.error(f"server launcher is missing or not executable: {launcher}; run ./gradlew :server:installDist")

    checks = [("T01 untrusted commands and XML", check_untrusted)]
    if args.suite == "all":
        checks.append(("T02 unsaved Kotlin type changes", check_kotlin))
    checks.extend([
        ("T03 Kotlin and XML resource overlays", check_resource_overlay),
        ("T06 diagnostic versions and close/reopen", check_diagnostic_race),
        ("T07 UTF-16 incremental edit and completion", check_utf16),
        ("A07 completion cancellation", check_cancel),
    ])
    samples = []
    stage = "A07 initialize"
    failure = None
    try:
        with tempfile.TemporaryDirectory(prefix="android-lsp-integration-") as directory:
            workspace = Workspace(Path(directory).resolve(), args.suite)
            before = workspace.snapshot()
            try:
                with LspClient(launcher, workspace.root, workspace.environment(), args.timeout, samples) as client:
                    initialize(client, workspace)
                    for stage, check in checks:
                        check(client, workspace)
                        print(f"PASS {stage}", file=sys.stderr)
                    stage = "A07 shutdown and exit"
                    client.shutdown()
                    print(f"PASS {stage}", file=sys.stderr)
            finally:
                workspace.verify(before)
        print("PASS no Gradle invocation observed; workspace unchanged on disk", file=sys.stderr)
    except (ProtocolError, OSError, KeyError, TypeError, ValueError) as exc:
        failure = f"{stage}: {exc}"
        print(f"FAIL {failure}", file=sys.stderr)

    if args.latency_json:
        report = json.dumps({"suite": args.suite, "ok": failure is None,
                             "failure": failure, "samples": samples}, indent=2) + "\n"
        try:
            if args.latency_json == "-":
                sys.stdout.write(report)
            else:
                Path(args.latency_json).write_text(report, encoding="utf-8")
        except OSError as exc:
            print(f"FAIL writing latency JSON: {exc}", file=sys.stderr)
            return 1
    return int(failure is not None)


if __name__ == "__main__":
    sys.exit(main())
