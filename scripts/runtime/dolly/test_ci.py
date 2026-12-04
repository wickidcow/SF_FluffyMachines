"""Reject incomplete connected proof even when a runner process exits zero."""
import copy
import importlib.util
from pathlib import Path
import tempfile
import unittest

SPEC = importlib.util.spec_from_file_location("dolly_ci", Path(__file__).with_name("verify_ci.py"))
gate = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(gate)


def valid(name="reuse"):
    qualification = {"case_count": 3, "typed_items_compared": 737,
                     "quiescent_persisted_byte_images_verified": 133,
                     "crash_or_failure_atomicity_claim": False,
                     "supplemental_fixture_persistence_calls": False}
    if name == "reuse":
        qualification.update(asynchronous_placement_gate_pass=True)
        qualification["causal_read_barrier_cases"] = [phase + "-" + case for phase in ("place", "reuse", "replace") for case in gate.CASES[name]]
        for key in ("observed_async_placement_cases", "observed_async_bound_reuse_cases",
                    "observed_async_replacement_cases", "empty_refusal_cases"):
            qualification[key] = list(gate.CASES[name])
    else:
        qualification.update(connected_refusal_gate_pass=True, phase_case_count=6,
                             genuine_name_refusal_messages=6, profile_storage_rows_unchanged=True,
                             no_backpack_rows=True)
    return {"result": "PASS", "cases": list(gate.CASES[name]),
            "phases": [{"phase": phase, "server_pid": 100 + i, "server_exit": 0, "client_exit": 0}
                       for i, phase in enumerate(gate.PHASES[name])],
            "inputs": {n: {"sha256": sha} for n, sha in {**gate.PINS, "addon": "a" * 64}.items()},
            "source_files": {"runner": "exact"}, "client_lock": {"lock": "exact"},
            "immutable_input_bytes_retained": True, "qualification": qualification}


class ConnectedAdmissionTest(unittest.TestCase):
    def accept(self, row, name="reuse"):
        gate.validate_contract(name, row, "a" * 64, {"runner": "exact"}, {"lock": "exact"})

    def reject(self, mutate, name="reuse"):
        row = copy.deepcopy(valid(name))
        mutate(row)
        with self.assertRaises(RuntimeError):
            self.accept(row, name)

    def test_complete_contracts(self):
        self.accept(valid())
        self.accept(valid("names"), "names")

    def test_exit_zero_with_unproved_async(self):
        self.reject(lambda r: r.update(result="PASS_NORMAL_ASYNC_PENDING"))

    def test_case_subset(self):
        self.reject(lambda r: r["cases"].pop())

    def test_missing_restart(self):
        self.reject(lambda r: r["phases"].pop())

    def test_reused_jvm(self):
        self.reject(lambda r: r["phases"][1].update(server_pid=r["phases"][0]["server_pid"]))

    def test_boolean_pid(self):
        self.reject(lambda r: r["phases"][0].update(server_pid=True))

    def test_failed_client(self):
        self.reject(lambda r: r["phases"][0].update(client_exit=1))

    def test_false_is_not_exit_zero(self):
        self.reject(lambda r: r["phases"][0].update(server_exit=False))

    def test_wrong_addon_bytes(self):
        self.reject(lambda r: r["inputs"]["addon"].update(sha256="b" * 64))

    def test_wrong_runtime_core(self):
        self.reject(lambda r: r["inputs"]["core"].update(sha256="b" * 64))

    def test_changed_helper_source(self):
        self.reject(lambda r: r["source_files"].update(runner="changed"))

    def test_changed_client_lock(self):
        self.reject(lambda r: r["client_lock"].update(lock="changed"))

    def test_missing_binary_retention(self):
        self.reject(lambda r: r.pop("immutable_input_bytes_retained"))

    def test_supplemental_save(self):
        self.reject(lambda r: r["qualification"].update(supplemental_fixture_persistence_calls=True))

    def test_missing_raw_images(self):
        self.reject(lambda r: r["qualification"].update(quiescent_persisted_byte_images_verified=0))

    def test_missing_async_reuse(self):
        self.reject(lambda r: r["qualification"]["observed_async_bound_reuse_cases"].pop())

    def test_missing_causal_barrier(self):
        self.reject(lambda r: r["qualification"].pop("causal_read_barrier_cases"))

    def test_incomplete_causal_barriers(self):
        self.reject(lambda r: r["qualification"]["causal_read_barrier_cases"].pop())

    def test_no_refusal_message(self):
        self.reject(lambda r: r["qualification"].update(genuine_name_refusal_messages=5), "names")

    def test_unexpected_backpack_row(self):
        self.reject(lambda r: r["qualification"].update(no_backpack_rows=False), "names")

    def test_changed_profile_rows(self):
        self.reject(lambda r: r["qualification"].update(profile_storage_rows_unchanged=False), "names")

    def test_unsafe_artifact_path(self):
        with tempfile.TemporaryDirectory() as directory:
            for relative in ("../outside", "/absolute", "missing"):
                with self.assertRaises(RuntimeError):
                    gate.safe_file(Path(directory), relative)

    def test_symlinked_parent_cannot_escape_root(self):
        with tempfile.TemporaryDirectory() as directory, tempfile.TemporaryDirectory() as outside:
            root = Path(directory)
            (Path(outside) / "proof.json").write_text("{}")
            (root / "nested").symlink_to(outside, target_is_directory=True)
            with self.assertRaises(RuntimeError):
                gate.safe_file(root, "nested/proof.json")


if __name__ == "__main__":
    unittest.main()
