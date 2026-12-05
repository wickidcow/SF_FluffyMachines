"""Wrong source, raw binaries, helper or expectations cannot qualify a run."""
import copy
import unittest
import verify_ci as ci

class SourceBinding(unittest.TestCase):
    def setUp(self):
        self.binaries = {name: {'sha256': name, 'size': 1, 'path': '/' + name} for name in ('addon', 'core', 'paper')}
        self.sources = {'src/audit/AutoCrafterQuantityProbe.java': 'helper', 'run_probe.py': 'reader'}
        self.head, self.tree = 'a' * 40, 'b' * 40
        self.core = {'source_commit': ci.CORE_SOURCE, 'version': '4.1.83', 'properties': {}}
        self.addon = {'mode': 'fixed', 'expected_version': '26.2.27', 'source_pom': {'size': 100, 'sha256': 'c' * 64},
            'raw_descriptor_version': '26.2.27', 'raw_descriptor_sha256': 'd' * 64}
        self.result = {'result': 'PASS', 'expected_mode': 'fixed', 'inputs': copy.deepcopy(self.binaries),
            'probe_sources': copy.deepcopy(self.sources), 'addon_source_commit': self.head, 'addon_source_tree': self.tree,
            'runtime_core_source_commit': ci.CORE_SOURCE, 'runtime_core_identity': copy.deepcopy(self.core),
            'addon_version_contract': copy.deepcopy(self.addon),
            'helper': {'source_sha256': 'helper'}, 'binary_identity_retained': True, 'native_restart_typed_item_parity': True,
            'native_operation_oracle_parity': True, 'expected_case_set_present': True, 'plugin_log_gate_passed': True,
            'independent_contract': copy.deepcopy(ci.probe.frozen_contract())}
    def check(self): ci.validate_binding(self.result, self.binaries, self.sources, self.head, self.tree, self.core, self.addon)
    def reject(self):
        with self.assertRaises(RuntimeError): self.check()
    def test_exact_binding(self): self.check()
    def test_previous_source(self): self.result['addon_source_commit'] = 'c' * 40; self.reject()
    def test_wrong_tree(self): self.result['addon_source_tree'] = 'c' * 40; self.reject()
    def test_wrong_runtime_source(self): self.result['runtime_core_source_commit'] = 'c' * 40; self.reject()
    def test_wrong_embedded_source(self): self.result['runtime_core_identity']['source_commit'] = 'c' * 40; self.reject()
    def test_other_raw_addon(self): self.result['inputs']['addon']['sha256'] = 'other'; self.reject()
    def test_changed_reader(self): self.result['probe_sources']['run_probe.py'] = 'other'; self.reject()
    def test_wrong_helper(self): self.result['helper']['source_sha256'] = 'other'; self.reject()
    def test_baseline(self): self.result['expected_mode'] = 'baseline'; self.reject()
    def test_failure(self): self.result['result'] = 'FAIL'; self.reject()
    def test_boolean_proofs(self): self.result['native_operation_oracle_parity'] = 1; self.reject()
    def test_changed_expectations(self):
        self.result['independent_contract']['contract_traces']['two-exact'] = [([1], 0, 1, False)]; self.reject()
    def test_old_version_receipt(self): self.result['addon_version_contract']['expected_version'] = '26.2.26'; self.reject()
    def test_changed_source_pom(self): self.result['addon_version_contract']['source_pom']['sha256'] = 'other'; self.reject()
    def test_source_pom_size_type(self): self.result['addon_version_contract']['source_pom']['size'] = 100.0; self.reject()
    def test_changed_raw_descriptor(self): self.result['addon_version_contract']['raw_descriptor_sha256'] = 'other'; self.reject()
    def test_missing_version_contract(self): self.result.pop('addon_version_contract'); self.reject()

if __name__ == '__main__': unittest.main()
