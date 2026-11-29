#!/usr/bin/env python3
"""Require actual identical, unique successful test sets across all four configurations and eight independent shards."""
from bisect import bisect_right
from collections import Counter
import json
import math
import re
import os
import sys
from pathlib import Path
from device_matrix import CONFIG, MODES, PROFILES, dimensions, INDEPENDENT_IDS, independent_device, minimum_tests, SHARDS, audit_theme, shard_classes

def read(path):
    return json.loads(path.read_text(encoding="utf-8"))

NAVIGATION_STAGES = ("drawer_open", "drawer_close_settings_entrance", "settings_back_chat_entrance")
REPLY_STAGES = ("reply_stream_initial", "reply_scroll_drag", "reply_stream_while_reading",
                "reply_scroll_return", "reply_stream_finish")
FULL_MOTION_STAGES = NAVIGATION_STAGES * 4 + REPLY_STAGES


def validate_motion(frames):
    values = frames["frame_ns"]
    deadlines = frames["deadline_ns"]
    vsyncs = frames["intended_vsync_ns"]
    markers = frames["stage_starts"]
    n = frames["frames"]
    if (frames["scenario"] != "drawer_settings_back_4_rounds"
        or frames["scenario_completed"] is not True
        or frames["long_reply_scroll_anchor_verified"] is not True
        or type(frames["completed_drawer_rounds"]) is not int
        or frames["completed_drawer_rounds"] != 4):
        raise ValueError("Full navigation and reading scenario did not complete")
    if (type(n) is not int or n < 12 or len(values) != n or len(deadlines) != n
        or len(vsyncs) != n or any(type(x) is not int or x <= 0 for x in vsyncs)
        or frames["listener_dropped"] != 0
        or "Pipeline=Skia (OpenGL)" not in frames["renderer_pipelines"]
        or any(type(x) is not int or x <= 0 for x in values)
        or any(type(x) is not int for x in deadlines)):
        raise ValueError("Invalid raw motion samples or actual renderer")
    p95 = sorted(values)[math.ceil(n * .95) - 1] / 1_000_000
    slow = sum(x > 100_000_000 for x in values)
    if (not math.isclose(frames["p95_ms"], p95, rel_tol=1e-9, abs_tol=1e-9)
        or frames["very_slow_frames"] != slow or p95 > 120 or slow / n > .15):
        raise ValueError("Raw motion samples exceed budget or disagree with reported metrics")
    refresh = frames["refresh_hz"]
    if type(refresh) not in (int, float) or not math.isfinite(refresh) or refresh <= 0:
        raise ValueError("Missing actual display refresh rate")
    missed = sum(value > (deadline if deadline > 0 else 1_000_000_000 / refresh)
                 for value, deadline in zip(values, deadlines))
    if frames["deadline_misses"] != missed:
        raise ValueError("Raw deadline misses disagree with reported metrics")
    starts = [item["time_ns"] for item in markers]
    names = [item["stage"] for item in markers]
    if (tuple(names) != FULL_MOTION_STAGES or any(type(x) is not int or x <= 0 for x in starts)
        or any(a >= b for a, b in zip(starts, starts[1:]))):
        raise ValueError("Missing or invalid four-round stage sequence")
    by_occurrence = [[] for _ in starts]
    counts = Counter()
    for vsync, value in zip(vsyncs, values):
        index = bisect_right(starts, vsync) - 1
        if index < 0:
            counts["startup"] += 1
        else:
            by_occurrence[index].append(value)
            counts[names[index]] += 1
    # Offscreen appends may draw no frame while the reader holds position.
    # Every visible navigation transition needs its own measured frame.
    for index, (name, samples) in enumerate(zip(names, by_occurrence)):
        if name != "reply_stream_while_reading" and not samples:
            raise ValueError(f"No rendered frame for stage {index + 1}: {name}")
    reported = frames["navigation_stage_metrics"]
    if set(reported) != set(counts) or any(reported[name]["frames"] != count for name, count in counts.items()):
        raise ValueError("Stage frame counts disagree with raw motion samples")
    rounds = frames["drawer_open_rounds"]
    if len(rounds) != 4:
        raise ValueError("Missing individual drawer opening evidence")
    for i, item in enumerate(rounds):
        samples = sorted(by_occurrence[i * len(NAVIGATION_STAGES)])
        actual_p95 = samples[math.ceil(len(samples) * .95) - 1] / 1_000_000
        if (item["round"] != i + 1 or item["kind"] != ("first_open" if i == 0 else "reopen")
            or item["frames"] != len(samples)
            or not math.isclose(item["p95_ms"], actual_p95, rel_tol=1e-9, abs_tol=1e-9)):
            raise ValueError("Drawer opening evidence disagrees with raw frame samples")

def design_review(observations):
    """Design readiness is distinct from the functional CI result.
    Missing/failed evidence cannot be mistaken for approval, even when CI is green.
    """
    issues = []
    for item in observations:
        device = f"{item['profile']}/{item['mode']}"
        if item.get("audit_theme") != audit_theme(item["mode"]):
            issues.append(f"{device}: 明暗主题证据缺失或错误")
        if not item["screens_complete"]:
            issues.append(f"{device}: 截图采集不完整或归属无效")
        visual = item["visual"]
        if (visual.get("status") not in ("compared", "baseline_pending")
                or visual.get("structural_errors") != []
                or visual.get("motion_comparison", {}).get("regression") is True):
            issues.append(f"{device}: 视觉证据不可用或存在结构/性能回归")
        if item["mode"] == "baseline" and item.get("motion", {}).get("status") != "passed":
            issues.append(f"{device}: 动效专项失败或缺失")
    return {"status": "blocked" if issues else "manual_review_required", "issues": issues}

# The current checkout is independent of the runner's reported successful IDs.
# Matrix classes use ordinary Kotlin JUnit4 methods; reject unsupported test
# declaration shapes instead of silently ignoring cases.
TEST_PACKAGE = "io.github.sy220284.codexandroid"
TEST_SOURCE = Path(__file__).resolve().parents[1] / "app/src/androidTest/java" / TEST_PACKAGE.replace(".", "/")
TEST_METHOD = re.compile(r"(?m)^\s*@Test(?:\([^\n]*\))?\s+fun\s+([A-Za-z_]\w*)\s*\(")

def declared_test_ids(source_dir, class_name):
    path = source_dir / (class_name + ".kt")
    text = path.read_text(encoding="utf-8")
    names = TEST_METHOD.findall(text)
    if (not names or len(names) != len(set(names))
        or len(names) != len(re.findall(r"(?m)^\s*@(?:org\.junit\.)?Test\b", text))
        or re.search(r"(?m)^\s*@(?:org\.junit\.)?Ignore\b", text)
        or not re.search(r"(?m)^package\s+" + re.escape(TEST_PACKAGE) + r"\s*$", text)
        or not re.search(r"(?m)^class\s+" + re.escape(class_name) + r"\b", text)):
        raise ValueError(f"Cannot establish complete JUnit inventory: {path}")
    return {f"{TEST_PACKAGE}.{class_name}#{name}" for name in names}

def expected_test_ids(source_dir, profile, mode):
    return set().union(*(declared_test_ids(source_dir, cls)
                         for shard in SHARDS for cls in shard_classes(profile, mode, shard)))

def validate(root, source, test_source_dir=TEST_SOURCE):
    expected = {(profile, mode) for profile in PROFILES for mode in MODES}
    expected_dirs = {f"ui-proof-{p}-{m}" for p,m in expected}
    present_dirs = {p.name for p in root.iterdir()} if root.is_dir() else set()
    failures = []
    observations = []
    if present_dirs != expected_dirs:
        failures.append(f"Missing or unexpected device proof: missing={sorted(expected_dirs-present_dirs)}, unexpected={sorted(present_dirs-expected_dirs)}")
    reference = None
    apk_reference = None
    run_ids = set()
    count = 0
    for profile, mode in sorted(expected):
        try:
            directory = root/f"ui-proof-{profile}-{mode}"
            report = read(directory/f"ui-{mode}-diagnosis.json")
            if (report.get("status") != "passed" or report.get("commit") != source
                or report.get("profile") != profile or report.get("mode") != mode
                or report.get("android_api") != CONFIG["api"]
                or report.get("page_size") != CONFIG["page_size"]
                or not report.get("build_fingerprint")):
                raise ValueError(f"{profile}/{mode}: wrong or failed device proof")
            if any(report.get(k) != v for k,v in dimensions(profile,mode).items()):
                raise ValueError(f"{profile}/{mode}: wrong display configuration")
            apk = report["tested_apk_sha256"]
            sources = report["shard_source_commits"]
            origins = report["shard_origins"]
            if (set(apk) != {"debug/app-debug.apk","androidTest/debug/app-debug-androidTest.apk"}
                or not all(re.fullmatch("[0-9a-f]{64}", x) for x in apk.values())
                or set(sources) != set(SHARDS) or set(origins) - set(SHARDS)
                or any(sources[s] != source for s in set(SHARDS)-set(origins))
                or any(origins[s]["source"] != sources[s] or origins[s]["input"]["apk"] != apk for s in origins)):
                raise ValueError("Invalid APK or shard origin proof")
            if apk_reference is None:
                apk_reference = apk
            if apk != apk_reference:
                raise ValueError("Device matrix tested different APK bytes")
            run_id = report.get("run_id")
            if not run_id or run_id in run_ids:
                raise ValueError("Duplicate UI execution ID")
            shard_ids = report["shard_run_ids"]
            if set(shard_ids) != set(SHARDS) or len(set(shard_ids.values())) != len(SHARDS) or any(not x or x in run_ids or x == run_id for x in shard_ids.values()):
                raise ValueError("Missing or duplicate shard execution ID")
            run_ids.update([run_id, *shard_ids.values()])
            ids = report["test_ids"]
            if len(ids) < minimum_tests(profile,mode) or len(ids) != report["tests"] or len(set(ids)) != len(ids):
                raise ValueError("Missing or duplicate test completions")
            actual=set(ids)
            declared = expected_test_ids(test_source_dir, profile, mode)
            if actual != declared:
                raise ValueError(f"Source test inventory mismatch: missing={sorted(declared-actual)}, unexpected={sorted(actual-declared)}")
            platform={i for i in actual if ".SelfUpdateInstallerIntentInstrumentedTest#" in i}
            if platform != (INDEPENDENT_IDS if independent_device(profile,mode) else set()):
                raise ValueError(f"{profile}/{mode}: missing or unexpected screen-independent installer cases")
            visual_ids=actual-platform
            if reference is None:
                reference=visual_ids
            if visual_ids != reference:
                raise ValueError(f"{profile}/{mode}: different visual test identities")
            observation = {"profile": profile, "mode": mode, "blocking": False, "audit_theme": report.get("audit_theme"),
                           "screenshot_collection": report.get("screenshot_observation", {"missing": report.get("missing_screens"), "exit": report.get("screenshot_collection_exit")})}
            observation["screens_complete"] = (
                report.get("missing_screens") == [] and report.get("screenshot_collection_exit") == 0
                and observation["screenshot_collection"].get("status", "recorded") == "recorded")
            try:
                visual = read(directory/"ui-visual-evidence/report.json")
                observation["visual"] = visual
            except (OSError, ValueError, KeyError, TypeError) as exc:
                observation["visual"] = {"status": "unavailable", "error": str(exc)}
            if mode == "baseline":
                try:
                    motion = read(directory/"ui-motion-diagnosis.json")
                    frames = read(directory/"ui-motion-performance.json")
                    observation["motion"] = {"status": motion.get("status"), "frames": frames.get("frames"),
                                             "p95_ms": frames.get("p95_ms"), "very_slow_frames": frames.get("very_slow_frames")}
                    validate_motion(frames)
                    exit_code = int((directory/"ui-motion-exit").read_text(encoding="utf-8").strip())
                    observation["motion"]["exit_code"] = exit_code
                    if exit_code != 0 or motion.get("status") != "passed" or motion.get("tests") != 1:
                        raise ValueError("Motion observation did not pass")
                except (OSError, ValueError, KeyError, TypeError) as exc:
                    observation.setdefault("motion", {})["status"] = "failed_or_unavailable"
                    observation["motion"]["error"] = str(exc)

                if PROFILES[profile]["self_update"]:
                    update = read(directory/"self-update-open.json")
                    if update.get("status") != "passed":
                        raise ValueError("System installer proof did not pass")
            observations.append(observation)
            count += len(ids)
        except (OSError, ValueError, KeyError, TypeError) as exc:
            failures.append(f"{profile}/{mode}: {exc}")
    if failures:
        raise ValueError("\n".join(failures))
    return {"commit": source, "device_configurations": len(expected),
            "unique_tests": len(reference)+len(INDEPENDENT_IDS), "executions": count,
            "functional_status": "passed", "design_review": design_review(observations),
            "observations": observations}

if __name__ == "__main__":
    result = validate(Path(sys.argv[1]), os.environ["TEST_SOURCE_SHA"])
    print(json.dumps(result, ensure_ascii=False))
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        review = result["design_review"]
        with Path(summary).open("a", encoding="utf-8") as output:
            output.write("\n## UI 审美专项验收\n")
            output.write(f"提交：`{result['commit']}`；功能矩阵：通过。\n\n")
            output.write("设计状态：证据未达标，禁止标记审美验收完成。\n" if review["status"] == "blocked"
                         else "设计状态：证据已收集，待七维审美与实际画面评审。\n")
            for issue in review["issues"]:
                output.write(f"- {issue}\n")
