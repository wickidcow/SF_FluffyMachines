#!/usr/bin/env python3
"""Require source-bound, same-job native AutoCrafter quantity and restart proof."""
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
import zipfile

ROOT = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT))
spec = importlib.util.spec_from_file_location('autocrafter_probe', ROOT / 'run_probe.py')
probe = importlib.util.module_from_spec(spec)
spec.loader.exec_module(probe)
PROBE_SOURCES = ('run_probe.py', 'compare_native_nbt.py', 'plugin.yml', 'src/audit/AutoCrafterQuantityProbe.java')
CI_SOURCES = ('verify_ci.py', 'test_receipts.py', 'test_ci.py', 'test_versions.py', 'README.md')
CORE_SOURCE = '07999236e2a66a55fb4fb510c869afc3f19194b4'
PROOF_FILES = {
    'plugins/FluffyAutoCrafterProbe/fixtures.json', 'plugins/FluffyAutoCrafterProbe/restart-encodings.json',
    'plugins/FluffyAutoCrafterProbe/run-result.json', 'plugins/FluffyAutoCrafterProbe/read-result.json',
    'evidence/typed-native-restart-comparisons.json', 'evidence/typed-native-operation-comparisons.json',
    'evidence/addon-source-pom.xml',
}


def git(*args):
    return subprocess.check_output(['git', *args], text=True).strip()


def hashes(names):
    return {name: probe.digest(ROOT / name) for name in names}


def validate_binding(result, binaries, sources, head, tree, core_identity, addon_contract):
    probe.require(result.get('result') == 'PASS' and result.get('expected_mode') == 'fixed'
        and result.get('inputs') == binaries and result.get('probe_sources') == sources
        and result.get('addon_source_commit') == head and result.get('addon_source_tree') == tree
        and result.get('runtime_core_source_commit') == core_identity['source_commit']
        and result.get('runtime_core_identity') == core_identity
        and probe.exact(result.get('addon_version_contract'), addon_contract) and addon_contract.get('mode') == 'fixed'
        and result.get('helper', {}).get('source_sha256') == sources['src/audit/AutoCrafterQuantityProbe.java']
        and all(result.get(key) is True for key in ('binary_identity_retained', 'native_restart_typed_item_parity',
            'native_operation_oracle_parity', 'expected_case_set_present', 'plugin_log_gate_passed'))
        and probe.exact(result.get('independent_contract'), probe.frozen_contract()),
        'Native proof must bind exact fixed source/tree, source/raw addon version, raw binaries, embedded core identity, helper and independent expectations')


def verify_lane(work, result, binaries, sources, head, tree, core_identity, addon_contract):
    validate_binding(result, binaries, sources, head, tree, core_identity, addon_contract)
    addon_version = addon_contract['expected_version']
    probe.require(probe.addon_version_contract(Path(binaries['addon']['path']), 'fixed', addon_version,
        work / 'evidence/addon-source-pom.xml') == addon_contract, 'Retained source POM/raw addon version identity differs')
    phases = result.get('phases', [])
    probe.require([phase.get('label') for phase in phases] == ['bootstrap', 'transfers', 'restart'], 'Three complete native process phases required')
    probe.require(all(type(phase.get('pid')) is int and phase['pid'] > 0 and type(phase.get('exit_code')) is int and phase['exit_code'] == 0 for phase in phases)
        and len({phase['pid'] for phase in phases}) == 3 and phases[1]['result']['pid'] == phases[1]['pid']
        and phases[2]['result']['pid'] == phases[2]['pid'], 'Native reports must bind distinct normally exited processes')
    failures = []
    for phase in phases:
        log = work / 'evidence' / (phase['label'] + '.log')
        probe.require(probe.digest(log) == phase['log_sha256'], 'Ending native log bytes changed')
        checks = probe.inspect_log(log)
        probe.require(checks == phase['log_checks'], 'Independent ending log scan differs')
        failures.extend(checks['plugin_failures'])
    validation = probe.validate_reports(phases[1]['result'], phases[2]['result'], 'fixed', failures, addon_version=addon_version)
    probe.require(validation['accepted'] and validation == result['validation'], 'All 63 operations and 63 fresh-JVM restarts must pass')
    for phase, filename in ((phases[1], 'run-result.json'), (phases[2], 'read-result.json')):
        raw = json.loads((work / 'plugins/FluffyAutoCrafterProbe' / filename).read_text())
        probe.require(probe.exact(raw, phase['result']) and probe.exact(raw, json.loads((work / 'evidence' / (phase['label'] + '.json')).read_text())),
            'Manifest and copied report must equal raw native helper output')
    probe.require(set(result.get('proof_files', {})) == PROOF_FILES, 'Complete raw native proof files required')
    for relative, entry in result['proof_files'].items():
        path = work / relative
        probe.require(path.stat().st_size == entry['size'] and probe.digest(path) == entry['sha256'], 'Raw proof bytes changed: ' + relative)
    parity = probe.verify_native_receipts(work, phases[1]['result'], 'fixed', write_derived=False, addon_version=addon_version)
    probe.require(all(probe.exact(result.get(key), value) for key, value in parity.items()), 'Independent raw quantity/state/callback/typed-image check differs')
    saved = result.get('cycle_1_saved_files')
    probe.require(isinstance(saved, dict) and any(name.endswith('block-storage.db') for name in saved), 'Normal-stop database and world evidence required')
    for relative, entry in saved.items():
        path = work / 'cycle-1-data' / relative
        probe.require(path.resolve().is_relative_to((work / 'cycle-1-data').resolve()) and path.stat().st_size == entry['size']
            and probe.digest(path) == entry['sha256'], 'Saved pre-restart bytes changed')
    for name, relative in (('paper', 'server.jar'), ('core', 'plugins/Slimefun-Legacy.jar'), ('addon', 'plugins/FluffyMachines.jar')):
        probe.require(probe.digest(work / relative) == binaries[name]['sha256'] and probe.digest(Path(binaries[name]['path'])) == binaries[name]['sha256'],
            'Installed or supplied production bytes changed')
    probe.require(probe.core_identity(work / 'plugins/Slimefun-Legacy.jar', core_identity['source_commit']) == core_identity,
        'Installed core embedded identity differs')
    for relative, sha256 in sources.items():
        probe.require(probe.digest(work / 'evidence/probe-sources' / relative) == sha256, 'Compiled helper/reader source snapshot differs')
    helper = work / 'plugins/FluffyAutoCrafterProbe.jar'
    probe.require(helper.stat().st_size == result['helper']['size'] and probe.digest(helper) == result['helper']['sha256'], 'Compiled helper identity differs')
    with zipfile.ZipFile(helper) as jar:
        probe.require(jar.testzip() is None, 'Helper failed ZIP CRC')
        classes = [name for name in jar.namelist() if name.endswith('.class')]
        probe.require(classes and all(name.startswith('audit/AutoCrafterQuantityProbe') for name in classes)
            and all(int.from_bytes(jar.read(name)[6:8], 'big') == 65 for name in classes)
            and jar.read('plugin.yml') == (ROOT / 'plugin.yml').read_bytes(), 'Only reviewed Java21 helper classes and descriptor may be packaged')


def main():
    head, tree = git('rev-parse', 'HEAD'), git('rev-parse', 'HEAD^{tree}')
    probe.require(head == os.environ.get('GITHUB_SHA') and not git('status', '--porcelain', '--untracked-files=no'),
        'AutoCrafter CI requires the clean exact workflow checkout')
    sources, observers = hashes(PROBE_SOURCES), hashes(CI_SOURCES)
    inputs = json.loads(Path('.native-inputs/inputs.json').read_text())
    probe.require(inputs.get('result') == 'PASS' and '1.21.11' in inputs.get('paper', {}), 'Verified native Paper132 input required')
    paper = Path(inputs['paper']['1.21.11']['path']).resolve()
    core = Path('.native-inputs/Slimefun-Legacy4.1.83.jar').resolve()
    addon = (Path('target') / os.environ['OUTPUT_NAME']).resolve()
    source_pom = Path('pom.xml').resolve()
    addon_version = os.environ.get('LEGACY_ARTIFACT_VERSION')
    actual_addon = probe.addon_version_contract(addon, 'fixed', addon_version, source_pom)
    binaries = {name: probe.jar_input(path) for name, path in (('paper', paper), ('core', core), ('addon', addon))}
    probe.require(binaries['paper']['sha256'] == probe.PAPER_SHA
        and all(binaries['paper'][key] == inputs['paper']['1.21.11'][key] for key in ('size', 'sha256'))
        and binaries['core']['size'] == 8930873 and binaries['core']['sha256'] == probe.CORE_SHA, 'Exact Paper132 and immutable core v83 required')
    actual_core = probe.core_identity(core, CORE_SOURCE)
    receipt = {'schema': 1, 'result': 'INCOMPLETE', 'source_commit': head, 'source_tree': tree,
        'build_api_core_commit': git('-C', '.deps/Slimefun-Legacy', 'rev-parse', 'HEAD'), 'runtime_core_identity': actual_core,
        'inputs': binaries, 'addon_version_contract': actual_addon,
        'probe_sources': sources, 'ci_sources': observers, 'lanes': [], 'independent_contract': probe.frozen_contract(),
        'scope': 'Three actual tickers, synthetic public recipes, exact quantity/SINGLE/cooperative callback and normal-restart conservation; no connected-player, concurrency/reentrancy/exception atomicity, natural async or Folia claim'}
    destination = Path('.native-autocrafter/source.json'); destination.parent.mkdir(exist_ok=True)
    probe.require(not destination.exists(), 'Refusing stale AutoCrafter source evidence')
    destination.write_text(json.dumps(receipt, indent=2) + '\n')
    work = destination.parent / 'v83'
    subprocess.run([sys.executable, str(ROOT / 'run_probe.py'), '--paper', str(paper), '--core', str(core), '--addon', str(addon),
        '--expected-addon-sha256', binaries['addon']['sha256'], '--expected-core-sha256', binaries['core']['sha256'],
        '--expected-addon-version', addon_version, '--addon-source-pom', str(source_pom),
        '--core-source-commit', CORE_SOURCE, '--addon-source-commit', head, '--addon-source-tree', tree, '--work-dir', str(work),
        '--runtime-template', '.native-backpacks/1.21.11', '--java', str(Path(os.environ['JAVA_HOME']) / 'bin/java'), '--expect', 'fixed'], check=True)
    manifest = work / 'evidence/manifest.json'; result = json.loads(manifest.read_text())
    verify_lane(work, result, binaries, sources, head, tree, actual_core, actual_addon)
    probe.require(git('rev-parse', 'HEAD') == head and git('rev-parse', 'HEAD^{tree}') == tree
        and not git('status', '--porcelain', '--untracked-files=no') and sources == hashes(PROBE_SOURCES) and observers == hashes(CI_SOURCES),
        'Source, fixture or observer changed during qualification')
    probe.require(probe.addon_version_contract(addon, 'fixed', addon_version, source_pom) == actual_addon,
        'Source POM/raw addon version identity changed during qualification')
    receipt['lanes'].append({'name': 'v83', 'manifest_sha256': probe.digest(manifest), 'proof_files': result['proof_files'],
        'helper': result['helper'], 'cycle_1_saved_files': result['cycle_1_saved_files']})
    receipt['result'] = 'PASS'; destination.write_text(json.dumps(receipt, indent=2) + '\n')


if __name__ == '__main__': main()
