#!/usr/bin/env python3
"""Negative tests for native energy receipt acceptance; no server is started."""

from copy import deepcopy
import importlib.util
from pathlib import Path
import unittest


MODULE = Path(__file__).parent / "runtime/energy/run_probe.py"
SPEC = importlib.util.spec_from_file_location("energy_probe", MODULE)
probe = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(probe)


def receipts(mode="fixed", local_admission=False):
    cases = probe.expected_cases(mode)
    failed = (probe.NEGATIVE_CONTROLS if mode == "baseline" else
              probe.CRAFTING_NEGATIVE_CONTROLS if mode == "crafting-baseline" else set())
    seed = {
        "phase": "run" if mode == "baseline" else "run-fixed",
        "pid": 120,
        "passed": not failed,
        "registered_synchronized_tickers": dict(probe.REGISTERED_TICKER_FLAGS),
        "cases": [
            {"name": name, "passed": name not in failed,
             "assertions": [{"detail": "Native behavior assertion", "passed": name not in failed}]}
            for name in sorted(cases)],
    }
    if mode == "crafting-baseline":
        for row in seed["cases"]:
            if row["name"] not in failed:
                continue
            kind, case = row["name"].split("-", 1)
            initial = 256 if case == "repeat-two-budgets" else 128
            ticks = {"exact": 1, "repeat-one-budget": 2, "repeat-two-budgets": 3}[case]
            row["observation"] = {
                "machine": "AUTO_TABLE_SAW" if kind == "saw" else "AUTO_CRAFTING_TABLE",
                "mode": case, "initial_energy": initial, "energy_after": initial,
                "steps": [{"tick": index, "energy": initial, "input_amount": 6 - index,
                           "planks": index * (8 if kind == "saw" else 4)}
                          for index in range(1, ticks + 1)]}
    restarted = {
        "phase": "read", "pid": 220, "passed": True,
        "cases": [{"name": name, "passed": True,
                   "assertions": [{"detail": "Native persistence assertion", "passed": True}]}
                  for name in sorted(probe.expected_restart_cases(mode))],
    }
    if mode != "baseline":
        readable = 0 if local_admission else 2000
        for row in seed["cases"]:
            if row["name"] in probe.REFUSAL_CONTROLS:
                row["observation"] = {"location_aware_admission": local_admission,
                                      "readable_energy_before": readable, "energy_after": readable,
                                      "raw_energy_before": "2000", "raw_energy_after": "2000"}
        for row in restarted["cases"]:
            if row["name"] in {"restart-" + name for name in probe.REFUSAL_CONTROLS}:
                row["observation"] = {"energy": readable, "raw_energy": "2000"}
    return seed, restarted


class NativeEnergyReceiptTests(unittest.TestCase):
    def accepted(self, seed, restarted, mode="fixed", failures=None):
        return probe.validate_reports(seed, restarted, mode, failures or [])["accepted"]

    def test_complete_candidate_and_exact_old_behavior_have_distinct_acceptance(self):
        self.assertTrue(self.accepted(*receipts()))
        self.assertTrue(self.accepted(*receipts("baseline"), mode="baseline"))
        self.assertFalse(self.accepted(*receipts("baseline")))
        self.assertFalse(self.accepted(*receipts(), mode="baseline"))
        self.assertTrue(self.accepted(*receipts("crafting-baseline"), mode="crafting-baseline"))
        self.assertFalse(self.accepted(*receipts("crafting-baseline")))
        self.assertFalse(self.accepted(*receipts(), mode="crafting-baseline"))
        self.assertEqual((32, 34), (len(receipts()[0]["cases"]), len(receipts()[1]["cases"])))

    def test_missing_or_duplicate_seed_and_restart_cases_are_rejected(self):
        for phase in (0, 1):
            for change in ("missing", "duplicate", "unknown"):
                with self.subTest(phase=phase, change=change):
                    reports = receipts()
                    rows = reports[phase]["cases"]
                    if change == "missing":
                        rows.pop()
                    elif change == "duplicate":
                        rows.append(deepcopy(rows[0]))
                    else:
                        rows[-1]["name"] = "unexpected-case"
                    self.assertFalse(self.accepted(*reports))

    def test_candidate_requires_all_four_invalid_tier_controls(self):
        for name in probe.REFUSAL_CONTROLS:
            with self.subTest(name=name):
                seed, restarted = receipts()
                seed["cases"] = [row for row in seed["cases"] if row["name"] != name]
                restarted["cases"] = [row for row in restarted["cases"] if row["name"] != "restart-" + name]
                self.assertFalse(self.accepted(seed, restarted))

    def test_invalid_tiers_preserve_raw_charge_under_both_core_read_contracts(self):
        for local in (False, True):
            for mode in ("fixed", "crafting-baseline"):
                self.assertTrue(self.accepted(*receipts(mode, local), mode=mode))

    def test_lost_raw_energy_cannot_hide_behind_a_disabled_read(self):
        for local in (False, True):
            for phase, key in ((0, "raw_energy_before"), (0, "raw_energy_after"), (1, "raw_energy")):
                for value in (None, "0", "02000", 2000):
                    reports = receipts(local_admission=local)
                    name = "bench-tier-missing" if phase == 0 else "restart-bench-tier-missing"
                    row = next(row for row in reports[phase]["cases"] if row["name"] == name)
                    row["observation"][key] = value
                    self.assertFalse(self.accepted(*reports))

    def test_wrong_or_inconsistent_core_read_admission_is_rejected(self):
        for local in (False, True):
            for phase, key in ((0, "readable_energy_before"), (0, "energy_after"), (1, "energy")):
                reports = receipts(local_admission=local)
                name = "bench-tier-missing" if phase == 0 else "restart-bench-tier-missing"
                row = next(row for row in reports[phase]["cases"] if row["name"] == name)
                row["observation"][key] = 2000 if local else 0
                self.assertFalse(self.accepted(*reports))
            for value in (None, 1, "true", not local):
                reports = receipts(local_admission=local)
                row = next(row for row in reports[0]["cases"] if row["name"] == "bench-tier-missing")
                row["observation"]["location_aware_admission"] = value
                self.assertFalse(self.accepted(*reports))

    def test_empty_nonboolean_or_inconsistent_assertions_are_rejected(self):
        for phase in (0, 1):
            for change in ("empty", "nonboolean", "inconsistent"):
                with self.subTest(phase=phase, change=change):
                    reports = receipts()
                    row = reports[phase]["cases"][0]
                    if change == "empty":
                        row["assertions"] = []
                    else:
                        row["assertions"][0]["passed"] = 1 if change == "nonboolean" else False
                    self.assertFalse(self.accepted(*reports))

    def test_candidate_requires_high_tier_startup_and_active_restart_controls(self):
        for name in probe.STARTUP_CONTROLS:
            with self.subTest(seed=name):
                seed, restarted = receipts()
                seed["cases"] = [row for row in seed["cases"] if row["name"] != name]
                self.assertFalse(self.accepted(seed, restarted))
        for name in probe.RESTART_REFILL_CONTROLS:
            with self.subTest(restart=name):
                seed, restarted = receipts()
                restarted["cases"] = [row for row in restarted["cases"] if row["name"] != name]
                self.assertFalse(self.accepted(seed, restarted))

    def test_restart_needs_an_independent_positive_pid(self):
        for value in (120, 0, -1, True, "220", None):
            with self.subTest(value=value):
                seed, restarted = receipts()
                restarted["pid"] = value
                self.assertFalse(self.accepted(seed, restarted))

    def test_wrong_phase_or_registered_ticker_scope_is_rejected(self):
        for change in ("seed_phase", "restart_phase", "sprinkler_ticker", "bench_ticker", "missing_ticker"):
            with self.subTest(change=change):
                seed, restarted = receipts()
                if change == "seed_phase": seed["phase"] = "run"
                elif change == "restart_phase": restarted["phase"] = "run-fixed"
                elif change == "sprinkler_ticker": seed["registered_synchronized_tickers"]["WATER_SPRINKLER"] = False
                elif change == "bench_ticker": seed["registered_synchronized_tickers"]["ADVANCED_CHARGING_BENCH"] = True
                else: seed["registered_synchronized_tickers"].pop("WATER_SPRINKLER")
                self.assertFalse(self.accepted(seed, restarted))

    def test_fatal_and_plugin_failures_are_never_baseline_allowances(self):
        for mode in ("baseline", "crafting-baseline", "fixed"):
            for phase in (0, 1):
                with self.subTest(mode=mode, phase=phase):
                    reports = receipts(mode)
                    reports[phase]["fatal"] = "incomplete native fixture"
                    self.assertFalse(self.accepted(*reports, mode=mode))
            self.assertFalse(self.accepted(*receipts(mode), mode=mode, failures=[{"kind": "scheduled-task"}]))

    def test_any_failing_candidate_or_restart_assertion_rejects_run(self):
        for phase in (0, 1):
            reports = receipts()
            reports[phase]["cases"][0]["passed"] = False
            reports[phase]["cases"][0]["assertions"][0]["passed"] = False
            reports[phase]["passed"] = False
            self.assertFalse(self.accepted(*reports))

    def test_baseline_requires_exact_failures_and_all_positive_controls(self):
        for target in (next(iter(probe.NEGATIVE_CONTROLS)), next(iter(probe.ORDINARY_CONTROLS))):
            seed, restarted = receipts("baseline")
            row = next(row for row in seed["cases"] if row["name"] == target)
            row["passed"] = not row["passed"]
            row["assertions"][0]["passed"] = row["passed"]
            self.assertFalse(self.accepted(seed, restarted, mode="baseline"))


    def test_all_crafting_controls_and_their_restarts_are_required(self):
        for phase in (0, 1):
            for name in probe.CRAFTING_CONTROLS:
                with self.subTest(phase=phase, name=name):
                    reports = receipts()
                    target = name if phase == 0 else "restart-" + name
                    reports[phase]["cases"] = [row for row in reports[phase]["cases"] if row["name"] != target]
                    self.assertFalse(self.accepted(*reports))

    def test_all_four_ticker_flags_require_exact_booleans(self):
        for name in probe.REGISTERED_TICKER_FLAGS:
            for change in ("missing", "wrong", "integer"):
                with self.subTest(name=name, change=change):
                    seed, restarted = receipts()
                    flags = seed["registered_synchronized_tickers"]
                    if change == "missing":
                        flags.pop(name)
                    elif change == "wrong":
                        flags[name] = not flags[name]
                    else:
                        flags[name] = int(flags[name])
                    self.assertFalse(self.accepted(seed, restarted))

    def test_crafting_baseline_requires_real_output_and_exact_unpaid_trajectory(self):
        for name in probe.CRAFTING_NEGATIVE_CONTROLS:
            for change in ("steps", "tick", "energy", "input_amount", "planks", "machine", "mode"):
                with self.subTest(name=name, change=change):
                    seed, restarted = receipts("crafting-baseline")
                    observed = next(row for row in seed["cases"] if row["name"] == name)["observation"]
                    if change == "steps":
                        observed["steps"].pop()
                    elif change in ("machine", "mode"):
                        observed[change] = "unrelated"
                    else:
                        observed["steps"][0][change] += 1
                    self.assertFalse(self.accepted(seed, restarted, mode="crafting-baseline"))

    def test_unknown_mode_is_rejected(self):
        with self.assertRaises(ValueError):
            probe.validate_reports(*receipts(), "boot-only", [])


if __name__ == "__main__":
    unittest.main()
