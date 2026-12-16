"""Compare two A04 runs and print nearest-rank percentiles (stdlib Python 3)."""
import csv
import math
import sys
from pathlib import Path


def percentile(rows, field, p):
    values = sorted(int(row[field]) for row in rows)
    return values[math.ceil(len(values) * p) - 1] / 1_000_000


def data(directory, mode):
    with (directory / f"{mode}.csv").open(newline="") as csv_file:
        rows = list(csv.DictReader(csv_file))
    assert rows and all(row["mode"] == mode for row in rows)
    measured = [row for row in rows if row["phase"] == "measure"]
    assert measured and all(
        (row["has_length"], row["unresolved"])
        == (("true", "false") if row["return_type"] == "String" else ("false", "true"))
        for row in measured
    )
    return rows, measured


def main(directory):
    baseline = None
    for mode in ("fresh", "reused"):
        rows, measured = data(directory, mode)
        semantics = [(row["iteration"], row["return_type"], row["semantic_hash"]) for row in rows]
        if baseline is None:
            baseline = semantics
        else:
            assert semantics == baseline, "Fresh and reused outcomes differ"
        peak = max((int(row["peak_rss_kib"]) for row in rows if row["peak_rss_kib"]), default=None)
        for row in rows:
            row["edit_to_completion_ns"] = int(row["analyze_ns"]) + int(row["completion_ns"])
        cold = rows[0]["edit_to_completion_ns"] / 1_000_000
        print(f"{mode}: {len(measured)} measured edits; cold analysis + completion {cold:.2f} ms; peak RSS {peak} KiB")
        for field in ("analyze_ns", "completion_ns", "edit_to_completion_ns", "definition_ns", "close_ns"):
            print(f"  {field[:-3]} P50/P95: {percentile(measured, field, .50):.3f}/{percentile(measured, field, .95):.3f} ms")
    print("Semantic fingerprints match on all rows (including warmups).")


if __name__ == "__main__":
    main(Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).parent / "measurements")
