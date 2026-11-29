import json
import tempfile
import unittest
from pathlib import Path
from device_matrix import CONFIG, MODES, PROFILES, dimensions, INDEPENDENT_IDS, independent_device, SHARDS, audit_theme
from verify_ui_matrix_evidence import validate, FULL_MOTION_STAGES, NAVIGATION_STAGES
from collections import Counter

class MatrixEvidenceTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.test_source = Path(directory.name)
        self.package = "io.github.sy220284.codexandroid"
        self.visual_ids = []
        for classes in SHARDS.values():
            for cls in classes:
                names = [f"test{i}" for i in range(28)]
                self.visual_ids.extend(f"{self.package}.{cls}#{name}" for name in names)
                self.write_class(cls, names)
        cls = "SelfUpdateInstallerIntentInstrumentedTest"
        self.write_class(cls, sorted(i.split("#", 1)[1] for i in INDEPENDENT_IDS))

    def write_class(self, cls, names):
        body = "\n".join(f"    @Test fun {name}() {{}}" for name in names)
        (self.test_source / (cls + ".kt")).write_text(
            f"package {self.package}\nclass {cls} {{\n{body}\n}}\n", encoding="utf-8")

    def validate(self, root, source):
        return validate(root, source, test_source_dir=self.test_source)

    def build(self, root):
        for profile in PROFILES:
            for mode in MODES:
                folder = root/f"ui-proof-{profile}-{mode}"
                folder.mkdir()
                (folder/"ui-visual-evidence").mkdir()
                ids = self.visual_ids.copy()
                if independent_device(profile,mode): ids+=sorted(INDEPENDENT_IDS)
                self.write(folder/f"ui-{mode}-diagnosis.json", dict(dimensions(profile,mode),
                    status="passed", commit="head", profile=profile, mode=mode, audit_theme=audit_theme(mode),
                    android_api=CONFIG["api"], page_size=CONFIG["page_size"], build_fingerprint="android",
                    missing_screens=[], screenshot_collection_exit=0, run_id=profile+mode, shard_run_ids={s:profile+mode+s for s in SHARDS},
                    tested_apk_sha256={"debug/app-debug.apk":"a"*64,"androidTest/debug/app-debug-androidTest.apk":"b"*64},
                    shard_source_commits={s:"head" for s in SHARDS},shard_origins={}, tests=len(ids), test_ids=ids))
                self.write(folder/"ui-visual-evidence/report.json", {"status":"baseline_pending","structural_errors":[]})
                if mode=="baseline":
                    (folder/"ui-motion-exit").write_text("0\n")
                    self.write(folder/"ui-motion-diagnosis.json",{"status":"passed","tests":1})
                    self.write(folder/"ui-motion-performance.json", self.motion_record())
                    if PROFILES[profile]["self_update"]:
                        self.write(folder/"self-update-open.json",{"status":"passed"})
    def motion_record(self):
        markers = [{"time_ns": (i + 1) * 100_000_000, "stage": name}
                   for i, name in enumerate(FULL_MOTION_STAGES)]
        n = len(markers)
        counts = Counter(item["stage"] for item in markers)
        return {"scenario": "drawer_settings_back_4_rounds", "scenario_completed": True,
                "long_reply_scroll_anchor_verified": True, "completed_drawer_rounds": 4,
                "frames": n, "frame_ns": [20_000_000] * n,
                "deadline_ns": [16_666_667] * n,
                "intended_vsync_ns": [item["time_ns"] + 1 for item in markers],
                "stage_starts": markers,
                "listener_dropped": 0, "renderer_pipelines": ["Pipeline=Skia (OpenGL)"],
                "p95_ms": 20.0, "very_slow_frames": 0, "refresh_hz": 60.0,
                "deadline_misses": n,
                "navigation_stage_metrics": {name: {"frames": count} for name, count in counts.items()},
                "drawer_open_rounds": [{"round": i + 1, "kind": "first_open" if i == 0 else "reopen",
                                        "frames": 1, "p95_ms": 20.0} for i in range(4)]}

    def write(self,path,obj):
        path.write_text(json.dumps(obj))
    def test_complete_four_mode_matrix(self):
        with tempfile.TemporaryDirectory() as d:
            root=Path(d); self.build(root)
            result = self.validate(root,"head")
            self.assertEqual(len(self.visual_ids)*4+len(INDEPENDENT_IDS),result["executions"])
            self.assertEqual("passed", result["functional_status"])
            self.assertEqual("manual_review_required", result["design_review"]["status"])
    def test_wrong_theme_blocks_design_approval_only(self):
        with tempfile.TemporaryDirectory() as d:
            root=Path(d); self.build(root)
            path=root/"ui-proof-mainstream-adaptive/ui-adaptive-diagnosis.json"
            data=json.loads(path.read_text()); data["audit_theme"]="light"; self.write(path,data)
            result=self.validate(root,"head")
            self.assertEqual("passed",result["functional_status"])
            self.assertEqual("blocked",result["design_review"]["status"])

    def test_wrong_test_set_same_count_is_rejected(self):
        with tempfile.TemporaryDirectory() as d:
            root=Path(d); self.build(root)
            path=root/"ui-proof-mainstream-adaptive/ui-adaptive-diagnosis.json"
            data=json.loads(path.read_text()); data["test_ids"][-1]="Different#test"; self.write(path,data)
            with self.assertRaises(ValueError): self.validate(root,"head")
    def test_all_devices_omitting_same_case_above_floor_is_rejected(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d); self.build(root)
            missing = self.visual_ids[0]
            for profile in PROFILES:
                for mode in MODES:
                    path = root / f"ui-proof-{profile}-{mode}/ui-{mode}-diagnosis.json"
                    data = json.loads(path.read_text())
                    data["test_ids"].remove(missing)
                    data["tests"] = len(data["test_ids"])
                    self.assertGreater(data["tests"], CONFIG["minimum_ui_tests"])
                    self.write(path, data)
            with self.assertRaisesRegex(ValueError, "Source test inventory mismatch.*missing="):
                self.validate(root, "head")

    def test_all_devices_substituting_same_case_is_rejected(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d); self.build(root)
            for profile in PROFILES:
                for mode in MODES:
                    path = root / f"ui-proof-{profile}-{mode}/ui-{mode}-diagnosis.json"
                    data = json.loads(path.read_text())
                    data["test_ids"][0] = self.visual_ids[0] + "Unexpected"
                    self.write(path, data)
            with self.assertRaisesRegex(ValueError, "Source test inventory mismatch.*unexpected="):
                self.validate(root, "head")

    def test_unsupported_or_ignored_source_declaration_fails_closed(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d); self.build(root)
            path = self.test_source / (SHARDS["navigation"][0] + ".kt")
            original = path.read_text()
            for changed in (original.replace("@Test fun", "@Ignore\n    @Test fun", 1),
                            original.replace("@Test fun", "@org.junit.Test fun", 1)):
                path.write_text(changed)
                with self.assertRaisesRegex(ValueError, "Cannot establish complete JUnit inventory"):
                    self.validate(root, "head")

    def test_missing_and_stale_proof_are_rejected(self):
        with tempfile.TemporaryDirectory() as d:
            root=Path(d); self.build(root)
            with self.assertRaises(ValueError): self.validate(root,"different")
            (root/"ui-proof-mainstream-adaptive").rename(root/"unexpected")
            with self.assertRaises(ValueError): self.validate(root,"head")
    def test_visual_and_motion_failures_block_design_approval_only(self):
        with tempfile.TemporaryDirectory() as d:
            root=Path(d); self.build(root)
            folder=root/"ui-proof-mainstream-baseline"
            self.write(folder/"ui-motion-performance.json",{"frames":0})
            (folder/"ui-visual-evidence/report.json").unlink()
            result=self.validate(root,"head")
            self.assertEqual("passed",result["functional_status"])
            self.assertEqual("blocked",result["design_review"]["status"])
            self.assertEqual(2,len(result["design_review"]["issues"]))

    def test_failed_motion_exit_and_missing_screenshot_block_design_approval(self):
        with tempfile.TemporaryDirectory() as d:
            root=Path(d); self.build(root)
            (root/"ui-proof-mainstream-baseline/ui-motion-exit").write_text("124\n")
            path=root/"ui-proof-ultra-adaptive/ui-adaptive-diagnosis.json"
            report=json.loads(path.read_text()); report["missing_screens"]=["diff-reader"]
            self.write(path,report)
            result=self.validate(root,"head")
            self.assertEqual("blocked",result["design_review"]["status"])
            self.assertEqual(2,len(result["design_review"]["issues"]))

    def test_reports_failed_functional_device_without_accepting_it(self):
        with tempfile.TemporaryDirectory() as d:
            root=Path(d); self.build(root)
            self.write(root/"ui-proof-mainstream-baseline/ui-motion-diagnosis.json",{"status":"failed"})
            (root/"ui-proof-ultra-adaptive/ui-adaptive-diagnosis.json").unlink()
            with self.assertRaises(ValueError) as caught:
                self.validate(root,"head")
            self.assertIn("ultra/adaptive",str(caught.exception))

    def test_installer_contract_must_run_once_on_designated_device(self):
        with tempfile.TemporaryDirectory() as d:
            root=Path(d); self.build(root)
            path=root/"ui-proof-mainstream-baseline/ui-baseline-diagnosis.json"
            data=json.loads(path.read_text()); data["test_ids"][-1]="Example#fake"; self.write(path,data)
            with self.assertRaises(ValueError): self.validate(root,"head")

    def test_shard_ids_cannot_be_reused_across_configurations(self):
        with tempfile.TemporaryDirectory() as d:
            root=Path(d); self.build(root)
            path=root/"ui-proof-ultra-baseline/ui-baseline-diagnosis.json"
            data=json.loads(path.read_text()); data["shard_run_ids"]["navigation"]="mainstreamadaptivenavigation"; self.write(path,data)
            with self.assertRaises(ValueError): self.validate(root,"head")

    def test_removed_compact_profile_cannot_supply_evidence(self):
        with tempfile.TemporaryDirectory() as d:
            root=Path(d); self.build(root)
            (root/"ui-proof-compact-baseline").mkdir()
            with self.assertRaisesRegex(ValueError, "unexpected"):
                self.validate(root,"head")

    def test_raw_motion_evidence_rejects_wrong_renderer_drops_and_false_summary(self):
        with tempfile.TemporaryDirectory() as d:
            root=Path(d); self.build(root)
            path=root/"ui-proof-mainstream-baseline/ui-motion-performance.json"
            valid=json.loads(path.read_text())
            for changes in ({"renderer_pipelines":["Pipeline=Skia (Vulkan)"]},
                            {"listener_dropped":1},
                            {"frame_ns":[200_000_000]*valid["frames"]},
                            {"p95_ms":121.0},
                            {"very_slow_frames":3}):
                with self.subTest(changes=changes):
                    self.write(path,dict(valid,**changes))
                    result=self.validate(root,"head")
                    self.assertEqual("blocked",result["design_review"]["status"])
                    self.assertEqual("passed",result["functional_status"])
            self.write(path,valid)
            self.assertEqual(4,self.validate(root,"head")["device_configurations"])

    def test_complete_frame_count_cannot_hide_missing_navigation_or_reading_evidence(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d); self.build(root)
            path = root/"ui-proof-mainstream-baseline/ui-motion-performance.json"
            valid = self.motion_record()
            moved = valid["intended_vsync_ns"].copy()
            moved[len(NAVIGATION_STAGES)] = moved[len(NAVIGATION_STAGES) + 1]
            for changes, reason in (
                ({"scenario_completed": False}, "scenario did not complete"),
                ({"long_reply_scroll_anchor_verified": False}, "scenario did not complete"),
                ({"completed_drawer_rounds": 3}, "scenario did not complete"),
                ({"scenario": "isolated_transcript"}, "scenario did not complete"),
                ({"intended_vsync_ns": moved}, "No rendered frame"),
                ({"stage_starts": valid["stage_starts"][:-1]}, "stage sequence"),
                ({"deadline_misses": 0}, "deadline misses"),
                ({"drawer_open_rounds": valid["drawer_open_rounds"][:-1]}, "drawer opening evidence"),
                ({"navigation_stage_metrics": {}}, "Stage frame counts"),
            ):
                with self.subTest(changes=changes):
                    self.write(path, dict(valid, **changes))
                    result = self.validate(root, "head")
                    self.assertEqual("passed", result["functional_status"])
                    self.assertEqual("blocked", result["design_review"]["status"])
                    motion = next(x["motion"] for x in result["observations"]
                                  if x["profile"] == "mainstream" and x["mode"] == "baseline")
                    self.assertIn(reason, motion["error"])
            self.write(path, valid)
            self.assertEqual("manual_review_required", self.validate(root, "head")["design_review"]["status"])

    def test_offscreen_stream_without_new_frames_remains_a_valid_workload(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d); self.build(root)
            path = root/"ui-proof-mainstream-baseline/ui-motion-performance.json"
            valid = self.motion_record()
            index = FULL_MOTION_STAGES.index("reply_stream_while_reading")
            for name in ("frame_ns", "deadline_ns", "intended_vsync_ns"):
                valid[name].pop(index)
            valid["frames"] -= 1
            valid["deadline_misses"] -= 1
            del valid["navigation_stage_metrics"]["reply_stream_while_reading"]
            self.write(path, valid)
            self.assertEqual("manual_review_required", self.validate(root, "head")["design_review"]["status"])

    def test_matrix_rejects_different_apk_bytes(self):
        with tempfile.TemporaryDirectory() as d:
            root=Path(d); self.build(root)
            path=root/"ui-proof-ultra-baseline/ui-baseline-diagnosis.json"
            data=json.loads(path.read_text())
            data["tested_apk_sha256"]["debug/app-debug.apk"]="c"*64
            self.write(path,data)
            with self.assertRaises(ValueError): self.validate(root,"head")
