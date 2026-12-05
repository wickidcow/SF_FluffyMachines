"""A version bump needs a declared source/raw identity; historical evidence stays pinned."""
import copy
import hashlib
from pathlib import Path
import tempfile
import unittest
import zipfile

import run_probe as p
from test_receipts import raw_evidence, reports


class SourceAndRawVersion(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.pom = self.root / 'pom.xml'
        self.jar = self.root / 'addon.jar'
        self.source('26.2.27')
        self.binary('26.2.27')

    def source(self, version):
        self.pom.write_text('<project xmlns="http://maven.apache.org/POM/4.0.0">'
            '<groupId>io.ncbpfluffybear</groupId><artifactId>FluffyMachines</artifactId>'
            '<version>' + version + '</version></project>')

    def binary(self, version, extra=''):
        with zipfile.ZipFile(self.jar, 'w') as jar:
            jar.writestr('plugin.yml', 'name: FluffyMachines\nversion: ' + version + '\n' + extra)

    def check(self, version='26.2.27'):
        return p.addon_version_contract(self.jar, 'fixed', version, self.pom)

    def reject(self, version='26.2.27'):
        with self.assertRaises(RuntimeError):
            self.check(version)

    def test_exact_declared_source_and_raw_version(self):
        result = self.check()
        self.assertEqual(result['expected_version'], '26.2.27')
        self.assertEqual(result['raw_descriptor_version'], '26.2.27')
        self.assertEqual(result['source_pom']['sha256'], hashlib.sha256(self.pom.read_bytes()).hexdigest())

    def test_quoted_raw_version(self):
        self.binary('"26.2.27"')
        self.assertEqual(self.check()['raw_descriptor_version'], '26.2.27')

    def test_fixed_version_cannot_be_inferred(self):
        self.reject(None)

    def test_declared_version_must_be_literal(self):
        for value in ('${project.version}', '26.2.27-SNAPSHOT', ' 26.2.27', True):
            with self.subTest(value=value):
                self.reject(value)

    def test_old_raw_jar_does_not_qualify_new_source(self):
        self.binary('26.2.26')
        self.reject()

    def test_old_source_does_not_qualify_new_raw_jar(self):
        self.source('26.2.26')
        self.reject()

    def test_changed_declaration_does_not_relabel_source(self):
        self.reject('26.2.26')

    def test_missing_source_pom(self):
        with self.assertRaises(RuntimeError):
            p.addon_version_contract(self.jar, 'fixed', '26.2.27')

    def test_other_project_identity(self):
        self.pom.write_text(self.pom.read_text().replace('FluffyMachines', 'OtherAddon'))
        self.reject()

    def test_parent_or_property_version_cannot_replace_project_version(self):
        self.pom.write_text(self.pom.read_text().replace('<version>26.2.27</version>',
            '<properties><version>26.2.27</version></properties>'))
        self.reject()

    def test_duplicate_project_version(self):
        self.pom.write_text(self.pom.read_text().replace('</project>', '<version>26.2.27</version></project>'))
        self.reject()

    def test_duplicate_raw_version(self):
        self.binary('26.2.27', 'version: 26.2.26\n')
        self.reject()

    def test_mismatched_raw_quotes(self):
        self.binary("'26.2.27\"")
        self.reject()

    def test_baseline_version_is_immutable(self):
        self.binary('26.2.26')
        result = p.addon_version_contract(self.jar, 'baseline')
        self.assertEqual(result['expected_version'], '26.2.26')
        self.assertIsNone(result['source_pom'])
        with self.assertRaises(RuntimeError):
            p.addon_version_contract(self.jar, 'baseline', '26.2.27')
        with self.assertRaises(RuntimeError):
            p.addon_version_contract(self.jar, 'baseline', source_pom=self.pom)

    def test_new_raw_jar_is_not_historical_baseline(self):
        with self.assertRaises(RuntimeError):
            p.addon_version_contract(self.jar, 'baseline')

    def finalization_inputs(self):
        # Minimal inputs isolate the final evidence fence, not native acceptance.
        work = self.root / 'native'
        supplied = {}
        for name, relative in (('core', 'plugins/Slimefun-Legacy.jar'),
                ('addon', 'plugins/FluffyMachines.jar'), ('paper', 'server.jar')):
            path = work / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(name.encode())
            supplied[name] = {'path': str(path), 'sha256': p.digest(path)}
        for relative in ('plugins/FluffyAutoCrafterProbe/fixtures.json',
                'plugins/FluffyAutoCrafterProbe/restart-encodings.json',
                'plugins/FluffyAutoCrafterProbe/run-result.json',
                'plugins/FluffyAutoCrafterProbe/read-result.json',
                'evidence/typed-native-restart-comparisons.json',
                'evidence/typed-native-operation-comparisons.json'):
            path = work / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text('{}\n')
        (work / 'evidence/addon-source-pom.xml').write_bytes(self.pom.read_bytes())
        manifest = {'expected_mode': 'fixed', 'addon_version_contract': self.check()}
        return work, supplied, manifest

    def test_finalization_retains_source_pom_identity(self):
        work, supplied, manifest = self.finalization_inputs()
        p.finalize_evidence(manifest, work, supplied, True)
        self.assertEqual(manifest['result'], 'PASS')
        self.assertEqual(manifest['proof_files']['evidence/addon-source-pom.xml'],
                         manifest['addon_version_contract']['source_pom'])

    def test_late_source_snapshot_change_cannot_publish_pass(self):
        work, supplied, manifest = self.finalization_inputs()
        snapshot = work / 'evidence/addon-source-pom.xml'
        snapshot.write_bytes(snapshot.read_bytes().replace(b'26.2.27', b'26.2.28'))
        with self.assertRaisesRegex(RuntimeError, 'Retained source POM changed'):
            p.finalize_evidence(manifest, work, supplied, True)
        self.assertEqual(manifest['result'], 'INCOMPLETE')


class NativeVersionBoundary(unittest.TestCase):
    def test_fixed_report_requires_explicit_independent_version(self):
        seed, restart = reports('fixed')
        self.assertFalse(p.validate_reports(seed, restart, 'fixed', [])['accepted'])
        self.assertTrue(p.validate_reports(seed, restart, 'fixed', [], addon_version='26.2.27')['accepted'])

    def test_old_runtime_cannot_qualify_new_version(self):
        seed, restart = reports('fixed')
        for row in (seed, restart):
            row['environment']['fluffy_version'] = '26.2.26'
        self.assertFalse(p.validate_reports(seed, restart, 'fixed', [], addon_version='26.2.27')['accepted'])

    def test_restart_version_must_match(self):
        seed, restart = reports('fixed')
        restart['environment']['fluffy_version'] = '26.2.26'
        self.assertFalse(p.validate_reports(seed, restart, 'fixed', [], addon_version='26.2.27')['accepted'])

    def test_baseline_reports_cannot_override_their_version(self):
        seed, restart = reports('baseline')
        self.assertTrue(p.validate_reports(seed, restart, 'baseline', [])['accepted'])
        for row in (seed, restart):
            row['environment']['fluffy_version'] = '26.2.27'
        self.assertFalse(p.validate_reports(seed, restart, 'baseline', [], addon_version='26.2.27')['accepted'])

    def test_raw_native_reader_uses_declared_version(self):
        with tempfile.TemporaryDirectory() as folder:
            work = Path(folder)
            seed, _ = raw_evidence(work)
            self.assertTrue(p.verify_native_receipts(work, seed, 'fixed', addon_version='26.2.27')['native_operation_oracle_parity'])
            old = copy.deepcopy(seed)
            old['environment']['fluffy_version'] = '26.2.26'
            with self.assertRaises(RuntimeError):
                p.verify_native_receipts(work, old, 'fixed', addon_version='26.2.27')
            with self.assertRaises(RuntimeError):
                p.verify_native_receipts(work, seed, 'fixed')


if __name__ == '__main__':
    unittest.main()
