#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Validate forest_gles3 render evidence and its draw/instance/swap accounting.

Reads a preset config and the exported render CSV (header documented in SCHEMA.md).
With --ledger, also reconciles measured render sequences against the mode CSV.
--self-test exercises positive and negative fixtures without device evidence.
"""
import argparse
import csv
import io
import json
import pathlib
import sys

RENDER_HEADER = (
    "sequence,phase,measured,payload,producer_tid,surface_generation,render_start_ns,"
    "geometry_end_ns,draw_end_ns,swap_start_ns,swap_end_ns,draw_calls,passes,"
    "completed_instances,checksum,success,error"
)


def fail(message):
    raise ValueError(message)


def expected_draws(render_passes, leaf_count=0):
    return 5 * render_passes - 1 + (render_passes - 1 if leaf_count else 0)


def whole_number(config, key, default=0):
    value = config.get(key, default)
    if type(value) is int:
        return value
    if type(value) is float and value.is_integer():
        return int(value)
    fail(f"{key} must be a whole JSON number")


def leaf_count_from_config(config):
    version = whole_number(config, "forest_leaf_physics_version")
    count = whole_number(config, "forest_leaf_count")
    substeps = whole_number(config, "forest_leaf_substeps")
    if version not in (0, 1):
        fail(f"unknown forest leaf physics version {version}")
    if version == 0:
        if count != 0 or substeps != 0:
            fail("disabled forest leaf physics requires zero count and substeps")
        return 0
    if count <= 0 or count > 16384 or substeps <= 0 or substeps > 8:
        fail(f"invalid forest leaf configuration count={count} substeps={substeps}")
    return count


def validate_rows(config, rows, ledger_sequences=None):
    if config.get("payload", "forest_gles3") != "forest_gles3":
        fail("forest render verification requires forest_gles3")
    render_passes = int(config["render_passes"])
    instance_count = int(config["instance_count"])
    leaf_count = leaf_count_from_config(config)
    exp_draws = expected_draws(render_passes, leaf_count)
    exp_instances = instance_count * render_passes + leaf_count * (render_passes - 1)
    measured = []
    seen = set()
    for row in rows:
        if str(row.get("measured", "")) != "1":
            continue
        seq = int(row["sequence"])
        if seq in seen:
            fail(f"duplicate measured sequence {seq}")
        seen.add(seq)
        if row.get("payload") != "forest_gles3":
            fail(f"sequence {seq}: payload {row.get('payload')!r}")
        if int(row["passes"]) != render_passes:
            fail(f"sequence {seq}: passes {row['passes']} != {render_passes}")
        if int(row["draw_calls"]) != exp_draws:
            fail(f"sequence {seq}: draw_calls {row['draw_calls']} != {exp_draws}")
        if int(row["completed_instances"]) != exp_instances:
            fail(f"sequence {seq}: completed_instances {row['completed_instances']}"
                 f" != {exp_instances}")
        if int(row["success"]) != 1:
            fail(f"sequence {seq}: success != 1")
        if row.get("error", ""):
            fail(f"sequence {seq}: error {row['error']!r}")
        geometry_end = int(row["geometry_end_ns"])
        render_start = int(row["render_start_ns"])
        draw_end = int(row["draw_end_ns"])
        swap_start = int(row["swap_start_ns"])
        swap_end = int(row["swap_end_ns"])
        if not (0 < geometry_end <= render_start <= draw_end
                <= swap_start <= swap_end):
            fail(f"sequence {seq}: invalid timestamp order "
                 f"geometry_end={geometry_end} render_start={render_start} "
                 f"draw_end={draw_end} swap_start={swap_start} swap_end={swap_end}")
        measured.append(row)
    if not measured:
        fail("no measured render rows")
    if ledger_sequences is not None:
        ledger_set = {int(seq) for seq in ledger_sequences}
        if seen != ledger_set:
            missing = sorted(ledger_set - seen)
            extra = sorted(seen - ledger_set)
            fail(f"measured render/ledger sequences differ: missing={missing} extra={extra}")
    return {"measured_rows": len(measured), "draw_calls": exp_draws,
            "completed_instances": exp_instances, "render_passes": render_passes}


def read_csv(path, expected_header):
    with pathlib.Path(path).open(newline="") as handle:
        reader = csv.DictReader(handle)
        if reader.fieldnames is None:
            fail(f"{path}: missing header")
        if ",".join(reader.fieldnames) != expected_header:
            fail(f"{path}: header mismatch: {reader.fieldnames}")
        return list(reader)


def ledger_sequences(rows):
    return [int(row["sequence"]) for row in rows
            if row["row_type"] == "frame" and str(row.get("measured", "")) == "1"]


def read_ledger_sequences(path):
    rows = read_csv(path, "row_type,sequence,frame_index,phase,measured,mode,"
                    "callback_ns,uptime_ns,frame_time_ns,vsync_id,deadline_ns,expected_ns,late,"
                    "invalidation_ns,draw_start_ns,draw_end_ns,rendered_sequence,"
                    "rendered_checksum,work_units,target_ns,actual_work_ns,"
                    "session_report_sequence,session_report_ok,session_report_error,"
                    "worker_tids,completed_work_units,result_checksum,metric_delivery_ns,"
                    "metric_drop_count,metric_total_duration_ns,metric_layout_ns,"
                    "metric_draw_ns,metric_sync_ns,metric_command_issue_ns,metric_swap_ns,"
                    "metric_gpu_ns,metric_intended_vsync_ns,metric_vsync_ns,metric_deadline_ns,"
                    "metric_first_draw,metric_association,error")
    return ledger_sequences(rows)


def fixture_row(sequence, render_passes, instance_count, leaf_count=0, **overrides):
    row = {
        "sequence": str(sequence),
        "phase": "measure",
        "measured": "1",
        "payload": "forest_gles3",
        "producer_tid": "100",
        "surface_generation": "1",
        "render_start_ns": "5000",
        "geometry_end_ns": "4000",
        "draw_end_ns": "6000",
        "swap_start_ns": "7000",
        "swap_end_ns": "8000",
        "draw_calls": str(expected_draws(render_passes, leaf_count)),
        "passes": str(render_passes),
        "completed_instances": str(instance_count * render_passes
                                   + leaf_count * (render_passes - 1)),
        "checksum": "123",
        "success": "1",
        "error": "",
    }
    row.update({key: str(value) for key, value in overrides.items()})
    return row


def expect_fail(label, config, rows, ledger_sequences=None):
    try:
        validate_rows(config, rows, ledger_sequences)
    except ValueError:
        return
    fail(f"self-test fixture did not fail: {label}")


def self_test():
    base = {"render_passes": 2, "instance_count": 32}
    positive = [fixture_row(1, 2, 32), fixture_row(2, 2, 32)]
    validate_rows(base, positive)
    validate_rows(base, [fixture_row(1, 2, 32, swap_start_ns=7000, swap_end_ns=7000)])
    ledger_rows = [
        {"row_type": "frame", "sequence": "1", "measured": "1"},
        {"row_type": "frame_metrics", "sequence": "99", "measured": "1"},
    ]
    if ledger_sequences(ledger_rows) != [1]:
        fail("self-test ledger reconciliation included non-frame rows")
    validate_rows(base, [fixture_row(1, 2, 32)], ledger_sequences=[1])
    validate_rows({"render_passes": 3, "instance_count": 32},
                  [fixture_row(1, 3, 32)])
    validate_rows({"render_passes": 4, "instance_count": 32},
                  [fixture_row(1, 4, 32)])
    leaf_base = {"render_passes": 2, "instance_count": 32,
                 "forest_leaf_physics_version": 1,
                 "forest_leaf_count": 8192, "forest_leaf_substeps": 4}
    validate_rows(leaf_base, [fixture_row(1, 2, 32, 8192)])
    validate_rows({"render_passes": 3, "instance_count": 32,
                   "forest_leaf_physics_version": 1,
                   "forest_leaf_count": 8192, "forest_leaf_substeps": 4},
                  [fixture_row(1, 3, 32, 8192)])
    validate_rows({"render_passes": 4, "instance_count": 32,
                   "forest_leaf_physics_version": 1,
                   "forest_leaf_count": 8192, "forest_leaf_substeps": 4},
                  [fixture_row(1, 4, 32, 8192)])
    expect_fail("omitted leaf draws", leaf_base, [fixture_row(1, 2, 32)])
    expect_fail("shadow pass overcount", leaf_base,
                [fixture_row(1, 2, 32, 8192, completed_instances=64 + 8192 * 2)])
    expect_fail("partial population", leaf_base,
                [fixture_row(1, 2, 32, 8192, completed_instances=64 + 4096)])
    expect_fail("unknown leaf version",
                dict(leaf_base, forest_leaf_physics_version=2),
                [fixture_row(1, 2, 32, 8192)])
    expect_fail("boolean leaf version",
                dict(leaf_base, forest_leaf_physics_version=True),
                [fixture_row(1, 2, 32, 8192)])
    expect_fail("string leaf count",
                dict(leaf_base, forest_leaf_count="8192"),
                [fixture_row(1, 2, 32, 8192)])
    expect_fail("fractional leaf substeps",
                dict(leaf_base, forest_leaf_substeps=4.5),
                [fixture_row(1, 2, 32, 8192)])
    expect_fail("incompatible payload",
                dict(leaf_base, payload="engine_gles3"),
                [fixture_row(1, 2, 32, 8192)])
    expect_fail("disabled with particles", {
        "render_passes": 2, "instance_count": 32,
        "forest_leaf_physics_version": 0, "forest_leaf_count": 8192,
        "forest_leaf_substeps": 4}, [fixture_row(1, 2, 32)])
    expect_fail("enabled zero substeps", dict(leaf_base, forest_leaf_substeps=0),
                [fixture_row(1, 2, 32, 8192)])
    expect_fail("8 draws", base, [fixture_row(1, 2, 32, draw_calls=8)])
    expect_fail("10 draws", base, [fixture_row(1, 2, 32, draw_calls=10)])
    expect_fail("draws wrong for passes", {"render_passes": 3, "instance_count": 32},
                [fixture_row(1, 3, 32, draw_calls=9)])
    expect_fail("63 instances", base, [fixture_row(1, 2, 32, completed_instances=63)])
    expect_fail("65 instances", base, [fixture_row(1, 2, 32, completed_instances=65)])
    expect_fail("96 instances", base, [fixture_row(1, 2, 32, completed_instances=96)])
    expect_fail("wrong pass count", base, [fixture_row(1, 2, 32, passes=3, draw_calls=14)])
    expect_fail("failed render", base, [fixture_row(1, 2, 32, success=0)])
    expect_fail("nonempty error", base, [fixture_row(1, 2, 32, error="boom")])
    expect_fail("missing swap", base, [fixture_row(1, 2, 32, swap_end_ns=0)])
    expect_fail("reversed swap", base,
                [fixture_row(1, 2, 32, swap_start_ns=8000, swap_end_ns=7000)])
    expect_fail("duplicate sequence", base,
                [fixture_row(1, 2, 32), fixture_row(1, 2, 32)])
    expect_fail("empty measured", base, [fixture_row(1, 2, 32, measured=0)])
    expect_fail("missing ledger sequence", base, [fixture_row(1, 2, 32)],
                ledger_sequences=[1, 2])
    validate_rows(base, positive, ledger_sequences=[1, 2])
    sample = io.StringIO()
    writer = csv.DictWriter(sample, fieldnames=RENDER_HEADER.split(","))
    writer.writeheader()
    writer.writerow(positive[0])
    sample.seek(0)
    reader = csv.DictReader(sample)
    if ",".join(reader.fieldnames) != RENDER_HEADER:
        fail("self-test render header mismatch")
    rows = list(reader)
    validate_rows(base, rows)
    print("OK: forest render verifier self-test (positives and negatives)")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--self-test", action="store_true")
    parser.add_argument("--config")
    parser.add_argument("--render")
    parser.add_argument("--ledger")
    args = parser.parse_args(argv)
    if args.self_test:
        self_test()
        return 0
    if not args.config or not args.render:
        parser.error("--config and --render are required unless --self-test is used")
    config = json.loads(pathlib.Path(args.config).read_text())
    rows = read_csv(args.render, RENDER_HEADER)
    ledger = read_ledger_sequences(args.ledger) if args.ledger else None
    result = validate_rows(config, rows, ledger)
    print(json.dumps({"ok": True, **result}, sort_keys=True))
    return 0


if __name__ == "__main__":
    sys.exit(main())
