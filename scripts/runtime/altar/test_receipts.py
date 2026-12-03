"""Negative controls for the native receipt gate; valid baselines differ only at the documented loss."""
import copy
import hashlib
from pathlib import Path
import tempfile
import unittest

from run_probe import (NEGATIVE_ASSERTIONS, RESTART_ASSERTIONS, SCENARIOS,
                       SEED_ASSERTIONS, finalize_evidence, validate_reports)


def report_pair(mode):
    env = {
        "load_at_probe_enable": {"SoulJars": True, "FluffyMachines": False, "Slimefun": True},
        "FluffyMachines_enable_seen_after_probe": True,
        "production_souljars_flag": True,
        "registered_altar_class": "io.ncbpfluffybear.fluffymachines.machines.AutoAncientAltar",
        "registered_ticker_synchronized": False,
        "filled_jar_id": "FILLED_ZOMBIE_SOUL_JAR",
        "spawner_recipe_id": "ZOMBIE_BROKEN_SPAWNER",
        "ordinary_recipe_id": "SOUL_JAR",
        "souljars_version": "1.0.5", "fluffy_version": "26.2.26", "core_version": "4.1.83",
    }
    seed = {"phase": "run", "pid": 101, "passed": mode == "fixed", "environment": env, "cases": []}
    restart = {"phase": "read", "pid": 102, "passed": True, "environment": copy.deepcopy(env), "cases": []}
    for name in sorted(SCENARIOS):
        failed = NEGATIVE_ASSERTIONS if mode == "baseline" and name == "jar-incompatible-partial" else set()
        seed["cases"].append({"name": name, "passed": not failed,
                              "assertions": [{"id": key, "passed": key not in failed} for key in sorted(SEED_ASSERTIONS)]})
        restart["cases"].append({"name": "restart-" + name, "passed": True,
                                 "assertions": [{"id": key, "passed": True} for key in sorted(RESTART_ASSERTIONS)]})
    return seed, restart


class ReceiptGateTest(unittest.TestCase):
    def test_exact_baseline(self):
        self.assertTrue(validate_reports(*report_pair("baseline"), "baseline", [])["accepted"])

    def test_exact_fixed(self):
        self.assertTrue(validate_reports(*report_pair("fixed"), "fixed", [])["accepted"])

    def test_baseline_cannot_count_as_fixed(self):
        self.assertFalse(validate_reports(*report_pair("baseline"), "fixed", [])["accepted"])

    def test_fixed_is_not_reproduced_baseline(self):
        self.assertFalse(validate_reports(*report_pair("fixed"), "baseline", [])["accepted"])

    def test_missing_case(self):
        seed, restart = report_pair("baseline")
        seed["cases"].pop()
        self.assertFalse(validate_reports(seed, restart, "baseline", [])["accepted"])

    def test_duplicate_case(self):
        seed, restart = report_pair("fixed")
        seed["cases"].append(copy.deepcopy(seed["cases"][0]))
        self.assertFalse(validate_reports(seed, restart, "fixed", [])["accepted"])

    def test_missing_safety_assertion(self):
        seed, restart = report_pair("fixed")
        seed["cases"][0]["assertions"].pop()
        self.assertFalse(validate_reports(seed, restart, "fixed", [])["accepted"])

    def test_duplicate_safety_assertion(self):
        seed, restart = report_pair("fixed")
        seed["cases"][0]["assertions"].append(copy.deepcopy(seed["cases"][0]["assertions"][0]))
        self.assertFalse(validate_reports(seed, restart, "fixed", [])["accepted"])

    def test_boolean_types_are_strict(self):
        seed, restart = report_pair("fixed")
        seed["cases"][0]["assertions"][0]["passed"] = 1
        self.assertFalse(validate_reports(seed, restart, "fixed", [])["accepted"])

    def test_false_row_summary_is_rejected(self):
        seed, restart = report_pair("baseline")
        next(row for row in seed["cases"] if row["name"] == "jar-incompatible-partial")["passed"] = True
        self.assertFalse(validate_reports(seed, restart, "baseline", [])["accepted"])

    def test_unexpected_baseline_failure(self):
        seed, restart = report_pair("baseline")
        row = next(row for row in seed["cases"] if row["name"] == "jar-full")
        row["assertions"][0]["passed"] = False
        row["passed"] = False
        self.assertFalse(validate_reports(seed, restart, "baseline", [])["accepted"])

    def test_additional_unsafe_mutation_in_known_negative(self):
        seed, restart = report_pair("baseline")
        row = next(row for row in seed["cases"] if row["name"] == "jar-incompatible-partial")
        next(a for a in row["assertions"] if a["id"] == "world_state")["passed"] = False
        self.assertFalse(validate_reports(seed, restart, "baseline", [])["accepted"])

    def test_same_process_is_not_restart(self):
        seed, restart = report_pair("fixed")
        restart["pid"] = seed["pid"]
        self.assertFalse(validate_reports(seed, restart, "fixed", [])["accepted"])

    def test_plugin_failure_is_blocking(self):
        self.assertFalse(validate_reports(*report_pair("fixed"), "fixed", [{"kind": "storage"}])["accepted"])

    def test_fatal_is_blocking(self):
        seed, restart = report_pair("baseline")
        restart["fatal"] = "incomplete"
        self.assertFalse(validate_reports(seed, restart, "baseline", [])["accepted"])

    def test_incomplete_restart_is_blocking(self):
        seed, restart = report_pair("baseline")
        restart["cases"].pop()
        self.assertFalse(validate_reports(seed, restart, "baseline", [])["accepted"])

    def test_inactive_soul_branch_is_not_a_witness(self):
        seed, restart = report_pair("baseline")
        for report in (seed, restart):
            report["environment"]["production_souljars_flag"] = False
        self.assertFalse(validate_reports(seed, restart, "baseline", [])["accepted"])

    def test_unproven_load_order_is_blocking(self):
        seed, restart = report_pair("baseline")
        for report in (seed, restart):
            report["environment"]["load_at_probe_enable"]["FluffyMachines"] = True
        self.assertFalse(validate_reports(seed, restart, "baseline", [])["accepted"])

    def test_wrong_registered_recipe_is_blocking(self):
        seed, restart = report_pair("baseline")
        for report in (seed, restart):
            report["environment"]["filled_jar_id"] = "FAKE_SOUL_JAR"
        self.assertFalse(validate_reports(seed, restart, "baseline", [])["accepted"])

    def test_numeric_load_flags_are_not_booleans(self):
        seed, restart = report_pair("baseline")
        for report in (seed, restart):
            report["environment"]["load_at_probe_enable"]["SoulJars"] = 1
        self.assertFalse(validate_reports(seed, restart, "baseline", [])["accepted"])


class FinalEvidenceTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.work = Path(self.temporary.name)
        self.manifest = {"result": "INCOMPLETE"}
        self.supplied = {}
        installed = {"paper": "server.jar", "core": "plugins/Slimefun-Legacy.jar",
                     "addon": "plugins/FluffyMachines.jar", "souljars": "plugins/SoulJars.jar"}
        for name, relative in installed.items():
            source = self.work / "inputs" / (name + ".jar")
            target = self.work / relative
            source.parent.mkdir(parents=True, exist_ok=True)
            target.parent.mkdir(parents=True, exist_ok=True)
            data = (name + " exact test binary").encode()
            source.write_bytes(data)
            target.write_bytes(data)
            self.supplied[name] = {"path": str(source), "sha256": hashlib.sha256(data).hexdigest()}
        for relative in ["plugins/FluffyAltarProbe/fixtures.json",
                         "plugins/FluffyAltarProbe/restart-encodings.json",
                         "plugins/FluffyAltarProbe/run-result.json",
                         "plugins/FluffyAltarProbe/read-result.json",
                         "evidence/typed-native-restart-comparisons.json",
                         "evidence/typed-native-operation-comparisons.json"]:
            path = self.work / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text("[]\n")

    def test_pass_requires_all_final_evidence(self):
        finalize_evidence(self.manifest, self.work, self.supplied, True)
        self.assertEqual(self.manifest["result"], "PASS")
        self.assertEqual(len(self.manifest["proof_files"]), 6)

    def test_missing_last_proof_never_leaves_pass(self):
        (self.work / "evidence/typed-native-operation-comparisons.json").unlink()
        with self.assertRaises(FileNotFoundError):
            finalize_evidence(self.manifest, self.work, self.supplied, True)
        self.assertEqual(self.manifest["result"], "INCOMPLETE")

    def test_missing_installed_binary_never_leaves_pass(self):
        (self.work / "plugins/SoulJars.jar").unlink()
        with self.assertRaises(FileNotFoundError):
            finalize_evidence(self.manifest, self.work, self.supplied, True)
        self.assertEqual(self.manifest["result"], "INCOMPLETE")

    def test_changed_binary_cannot_pass(self):
        (self.work / "plugins/FluffyMachines.jar").write_bytes(b"changed")
        finalize_evidence(self.manifest, self.work, self.supplied, True)
        self.assertEqual(self.manifest["result"], "FAIL")

    def test_rejected_behavior_cannot_pass(self):
        finalize_evidence(self.manifest, self.work, self.supplied, False)
        self.assertEqual(self.manifest["result"], "FAIL")


if __name__ == "__main__":
    unittest.main()

