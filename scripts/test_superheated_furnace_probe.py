"""Synthetic rejection controls for the native furnace receipt validator; no JVM proof."""
from __future__ import annotations

import copy
import importlib.util
import hashlib
import json
from pathlib import Path
import tempfile
import unittest
import zipfile

SOURCE = Path(__file__).parent / "runtime/superheated_furnace/run_probe.py"
SPEC = importlib.util.spec_from_file_location("furnace_native_probe", SOURCE)
PROBE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(PROBE)
TOKEN = "00000000-0000-0000-0000-000000000001"


def synthetic_receipts(baseline=False):
    rows = []
    for name, (stored, consume) in PROBE.EXPECTED.items():
        negative = baseline and name in PROBE.NEGATIVE_CONTROLS
        rows.append({"name": name, "stored_before": "synthetic-fixture",
                     "stored_after": PROBE.BASELINE_COUNTERS[name] if negative else stored,
                     "expected_stored": stored, "expected_consumed": consume,
                     "input_before": "c3ludGhldGljLWl0ZW0=",
                     "input_after": None if consume or negative else "c3ludGhldGljLWl0ZW0=",
                     "output_a_before": "c3ludGhldGljLW91dHB1dC1h", "output_a_after": "c3ludGhldGljLW91dHB1dC1h",
                     "output_b_before": "c3ludGhldGljLW91dHB1dC1i", "output_b_after": "c3ludGhldGljLW91dHB1dC1i",
                     "counter_correct": not negative, "input_correct": not negative,
                     "type_retained": True, "outputs_retained": True, "passed": not negative})
    header = {"schema": 1, "run_token": TOKEN, "server": "SYNTHETIC-UNIT-FIXTURE",
              "core_version": "synthetic", "addon_version": "synthetic", "fatal": None,
              "registered_ticker_present": True, "ticker_is_synchronized": False}
    header["loaded_binaries"] = {name: {"path": "/synthetic/" + name + ".jar", "size": 123,
                                      "class_name": "synthetic." + name,
                                      "sha256": "a" * 64, "class_sha256": "b" * 64}
                                 for name in ("core", "addon")}
    run = {**header, "phase": "run", "pid": 100, "cases": rows, "passed": not baseline}
    restart = {**copy.deepcopy(header), "phase": "read", "pid": 101, "passed": True,
               "cases": [{"name": "restart-" + name, "before_tick_retained": True,
                          "after_tick_retained": True, "passed": True} for name in PROBE.EXPECTED]}
    return run, restart


class FurnaceReceiptTest(unittest.TestCase):
    def test_complete_fixed_receipt(self):
        self.assertEqual(set(), PROBE.validate_receipts(*synthetic_receipts(), "fixed", TOKEN))

    def test_exact_baseline_mutations(self):
        self.assertEqual(PROBE.NEGATIVE_CONTROLS,
                         PROBE.validate_receipts(*synthetic_receipts(True), "baseline", TOKEN))

    def test_reject_missing_or_mistyped_header(self):
        for field, value in (("schema", True), ("registered_ticker_present", 1),
                             ("ticker_is_synchronized", "false"), ("passed", 1),
                             ("pid", True), ("fatal", "setup failed"), ("phase", "read"),
                             ("run_token", "stale"), ("server", ""), ("loaded_binaries", {})):
            with self.subTest(field=field):
                run, restart = synthetic_receipts()
                run[field] = value
                with self.assertRaises(ValueError): PROBE.validate_receipts(run, restart, "fixed", TOKEN)
        for field in synthetic_receipts()[0]:
            with self.subTest(omitted=field):
                run, restart = synthetic_receipts()
                del run[field]
                with self.assertRaises(ValueError): PROBE.validate_receipts(run, restart, "fixed", TOKEN)

    def test_reject_missing_duplicate_and_extra_cases(self):
        for phase in (0, 1):
            for kind in ("missing", "duplicate", "extra"):
                with self.subTest(phase=phase, kind=kind):
                    reports = synthetic_receipts()
                    rows = reports[phase]["cases"]
                    if kind == "missing": rows.pop()
                    elif kind == "duplicate": rows[-1] = copy.deepcopy(rows[0])
                    else: rows.append(copy.deepcopy(rows[0]))
                    with self.assertRaises(ValueError): PROBE.validate_receipts(*reports, "fixed", TOKEN)

    def test_reject_false_missing_and_mistyped_case_facts(self):
        fields = ("counter_correct", "input_correct", "type_retained", "outputs_retained", "passed")
        for field in fields:
            for value in (None, 1, "true", False):
                with self.subTest(field=field, value=value):
                    run, restart = synthetic_receipts()
                    if value is None: del run["cases"][0][field]
                    else: run["cases"][0][field] = value
                    with self.assertRaises(ValueError): PROBE.validate_receipts(run, restart, "fixed", TOKEN)

    def test_reject_forged_counter_and_input_facts(self):
        for field, value in (("stored_after", "wrong"), ("expected_stored", "wrong"),
                             ("expected_consumed", 1), ("input_before", "bad base64"),
                             ("input_after", "c3ludGhldGljLWl0ZW0="),
                             ("output_a_before", ""), ("output_a_after", None),
                             ("output_b_before", "bad base64"), ("output_b_after", "Y2hhbmdlZA==")):
            with self.subTest(field=field):
                run, restart = synthetic_receipts()
                run["cases"][0][field] = value
                with self.assertRaises(ValueError): PROBE.validate_receipts(run, restart, "fixed", TOKEN)

    def test_reject_failed_restart_and_same_process(self):
        for field, value in (("pid", 100), ("server", "different-server"),
                             ("core_version", "different-core"), ("addon_version", "different-addon")):
            with self.subTest(field=field):
                run, restart = synthetic_receipts()
                restart[field] = value
                with self.assertRaises(ValueError): PROBE.validate_receipts(run, restart, "fixed", TOKEN)
        run, restart = synthetic_receipts()
        restart["cases"][0].update(before_tick_retained=False, passed=False)
        restart["passed"] = False
        with self.assertRaises(ValueError): PROBE.validate_receipts(run, restart, "fixed", TOKEN)

    def test_baseline_cannot_be_fixed_or_accept_arbitrary_mutation(self):
        with self.assertRaises(ValueError): PROBE.validate_receipts(*synthetic_receipts(True), "fixed", TOKEN)
        with self.assertRaises(ValueError): PROBE.validate_receipts(*synthetic_receipts(), "baseline", TOKEN)
        run, restart = synthetic_receipts(True)
        next(row for row in run["cases"] if row["name"] in PROBE.NEGATIVE_CONTROLS)["stored_after"] = "nonsense"
        with self.assertRaises(ValueError): PROBE.validate_receipts(run, restart, "baseline", TOKEN)
        for corruption in ("type", "output"):
            with self.subTest(additional_baseline_corruption=corruption):
                run, restart = synthetic_receipts(True)
                row = next(row for row in run["cases"] if row["name"] in PROBE.NEGATIVE_CONTROLS)
                if corruption == "type": row["type_retained"] = False
                else: row.update(output_a_after="Y29ycnVwdGVk", outputs_retained=False)
                with self.assertRaises(ValueError): PROBE.validate_receipts(run, restart, "baseline", TOKEN)

    def test_loaded_binary_binding_rejects_wrong_bytes_resource_and_path(self):
        # Tiny synthetic ZIPs exercise file binding only, never JVM execution.
        with tempfile.TemporaryDirectory() as temporary:
            work = Path(temporary)
            (work / "plugins").mkdir()
            report = {"loaded_binaries": {}}
            supplied = {}
            for name, cls in (("core", "io.github.thebusybiscuit.slimefun4.implementation.Slimefun"),
                              ("addon", "io.ncbpfluffybear.fluffymachines.multiblocks.components.SuperheatedFurnace")):
                path = work / "plugins" / ("Slimefun-Legacy.jar" if name == "core" else "FluffyMachines.jar")
                content = ("synthetic-class-" + name).encode()
                with zipfile.ZipFile(path, "w") as archive:
                    archive.writestr(cls.replace(".", "/") + ".class", content)
                supplied[name] = PROBE.jar_input(path)
                report["loaded_binaries"][name] = {**supplied[name], "class_name": cls,
                                                   "class_sha256": hashlib.sha256(content).hexdigest()}
            PROBE.verify_loaded_binaries(report, supplied, work)
            for field, value in (("sha256", "0" * 64), ("class_sha256", "0" * 64),
                                 ("class_name", "wrong.Class"), ("size", 1)):
                with self.subTest(field=field):
                    broken = copy.deepcopy(report)
                    broken["loaded_binaries"]["addon"][field] = value
                    with self.assertRaises(ValueError): PROBE.verify_loaded_binaries(broken, supplied, work)
            outside = work / "outside.jar"
            outside.write_bytes(Path(supplied["addon"]["path"]).read_bytes())
            broken = copy.deepcopy(report)
            broken["loaded_binaries"]["addon"]["path"] = str(outside)
            with self.assertRaises(ValueError): PROBE.verify_loaded_binaries(broken, supplied, work)

            # Paper's fresh source-hash index binds different remapped class/JAR bytes.
            remap = work / "plugins/.paper-remapped"
            remap.mkdir()
            mapped = remap / "FluffyMachines.jar"
            cls = report["loaded_binaries"]["addon"]["class_name"]
            transformed = b"synthetic-remapped-class"
            with zipfile.ZipFile(mapped, "w") as archive:
                archive.writestr(cls.replace(".", "/") + ".class", transformed)
            remapped_report = copy.deepcopy(report)
            remapped_report["loaded_binaries"]["addon"] = {**PROBE.jar_input(mapped), "class_name": cls,
                "class_sha256": hashlib.sha256(transformed).hexdigest()}
            index = {"hashes": {supplied["addon"]["sha256"].upper(): "FluffyMachines.jar"},
                     "mappingsHash": "C" * 64, "skippedHashes": []}
            index_file = remap / "index.json"
            index_file.write_text(json.dumps(index))
            self.assertEqual("paper-remapped", PROBE.verify_loaded_binaries(remapped_report, supplied, work)["addon"]["mode"])
            for bad in ({**index, "hashes": {}}, {**index, "mappingsHash": "bad"},
                        {**index, "hashes": {supplied["addon"]["sha256"].upper(): "../FluffyMachines.jar"}}):
                index_file.write_text(json.dumps(bad))
                with self.assertRaises(ValueError): PROBE.verify_loaded_binaries(remapped_report, supplied, work)


if __name__ == "__main__": unittest.main()
