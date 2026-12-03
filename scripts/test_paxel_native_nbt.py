#!/usr/bin/env python3
"""Reject corrupt Paxel native receipts under normal and optimized Python."""

import base64
from copy import deepcopy
import gzip
import hashlib
import importlib.util
import json
from pathlib import Path
import struct
import sys
import tempfile
import unittest
from unittest.mock import patch
import uuid

RUNTIME = Path(__file__).resolve().parent / 'runtime'
SPEC = importlib.util.spec_from_file_location('paxel_native_nbt', RUNTIME / 'paxel_native_nbt.py')
reader = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(reader)
sys.modules['paxel_native_nbt'] = reader
RUNNER_SPEC = importlib.util.spec_from_file_location('paxel_runner', RUNTIME / 'run_backpack_transfer_probe.py')
runner = importlib.util.module_from_spec(RUNNER_SPEC)
RUNNER_SPEC.loader.exec_module(runner)


def native_item(count=3, pdc_kind=3, foreign_value='original'):
    def string(value):
        value = value.encode('utf-8')
        return struct.pack('>H', len(value)) + value

    def tag(kind, name, value):
        return bytes([kind]) + string(name) + value

    payload = (
        b'\x0a\x00\x00'
        + tag(3, 'DataVersion', struct.pack('>i', 4927))
        + tag(3, 'count', struct.pack('>i', count))
        + tag(8, 'id', string('minecraft:diamond_pickaxe'))
        + tag(10, 'components',
            tag(10, 'minecraft:custom_data',
                tag(10, 'PublicBukkitValues',
                    tag(pdc_kind, 'fixture:owner', struct.pack('>i' if pdc_kind == 3 else '>q', 731))
                    + tag(4, 'fixture:wide', struct.pack('>q', 9_007_199_254_741_111))
                    + b'\x00')
                + b'\x00')
            + tag(8, 'fixture:unknown_component', string(foreign_value))
            + b'\x00')
        + b'\x00'
    )
    return base64.b64encode(gzip.compress(payload, mtime=0)).decode()


def receipts():
    modes = ('mine_shovel', 'mine_axe', 'mine_pickaxe', 'combat', 'cancelled_mine', 'cancelled_hit',
             'other_item_mine', 'other_item_hit', 'replaced_before_mine')
    seed, reloaded = [], []
    for tier in ('diamond', 'netherite'):
        for amount in (1, 3):
            for mode in modes:
                label = f'{tier}-{amount}-{mode}'
                slots = [''] * 43
                slots[5] = native_item()
                identity = str(uuid.uuid5(uuid.NAMESPACE_URL, label))
                common = {'label': label, 'group': f'{tier}-{amount}', 'native_slots': 43,
                          'inventory_class': 'org.bukkit.craftbukkit.inventory.CraftInventoryPlayer',
                          'player_id': identity}
                seed.append({**common, 'expected': slots.copy(), 'after': slots.copy()})
                reloaded.append({**common, 'before': slots.copy(), 'after': slots.copy(), 'online': False})
    return seed, reloaded


class PaxelNativeReceiptTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.folder = Path(self.temp.name)

    def write(self, reports):
        for name, data in zip(('paxel-registered-restart-fixtures.json', 'paxel-registered-native-reload.json'), reports):
            (self.folder / name).write_text(json.dumps(data))

    def rejected(self, reports):
        self.write(reports)
        with self.assertRaises((ValueError, KeyError, TypeError)):
            reader.verify_paxel_receipts(self.folder)

    def test_complete_receipts_and_typed_controls_pass(self):
        self.write(receipts())
        result = reader.verify_paxel_receipts(self.folder)
        self.assertEqual(36, result['scenarios'])
        self.assertEqual(1548, result['native_inventory_slots_verified'])
        self.assertEqual(10, result['typed_mutations_rejected'])
        self.assertEqual(7, result['malformed_inputs_rejected'])

    def test_missing_duplicate_replaced_and_unknown_scenarios_are_rejected(self):
        for phase in (0, 1):
            for change in ('missing', 'duplicate', 'replace_with_duplicate', 'unknown'):
                with self.subTest(phase=phase, change=change):
                    reports = receipts()
                    rows = reports[phase]
                    if change == 'missing': rows.pop()
                    elif change == 'duplicate': rows.append(deepcopy(rows[0]))
                    elif change == 'replace_with_duplicate': rows[-1] = deepcopy(rows[0])
                    else: rows[-1]['label'] = 'unexpected'
                    self.rejected(reports)

    def test_missing_slots_rejected_even_when_all_afterimages_agree(self):
        reports = receipts()
        for field in ('expected', 'after'): reports[0][0][field].pop()
        for field in ('before', 'after'): reports[1][0][field].pop()
        self.rejected(reports)

    def test_typed_pdc_mutation_is_rejected(self):
        reports = receipts()
        reports[1][0]['after'][5] = native_item(pdc_kind=4)
        self.rejected(reports)

    def test_quantity_mutation_is_rejected(self):
        reports = receipts()
        reports[1][0]['after'][5] = native_item(count=2)
        self.rejected(reports)

    def test_unknown_component_mutation_is_rejected(self):
        reports = receipts()
        reports[1][0]['after'][5] = native_item(foreign_value='changed')
        self.rejected(reports)

    def test_online_identity_class_group_and_slot_layout_mismatch_are_rejected(self):
        changes = {'online': True, 'player_id': 'different-owner', 'inventory_class': 'ChestInventory',
                   'group': 'other-group', 'native_slots': 42}
        for key, value in changes.items():
            with self.subTest(key=key):
                reports = receipts()
                reports[1][0][key] = value
                self.rejected(reports)
        for value in (0, None):
            reports = receipts()
            reports[1][0]['online'] = value
            self.rejected(reports)
        for phase in (0, 1):
            reports = receipts()
            reports[phase][0]['native_slots'] = 43.0
            self.rejected(reports)

    def test_reused_saved_player_identity_is_rejected(self):
        reports = receipts()
        for phase in (0, 1): reports[phase][1]['player_id'] = reports[phase][0]['player_id']
        self.rejected(reports)

    def test_original_afterimage_and_reload_input_must_match_byte_for_byte(self):
        for phase, field in ((0, 'expected'), (0, 'after'), (1, 'before')):
            with self.subTest(phase=phase, field=field):
                reports = receipts()
                reports[phase][0][field][5] = native_item(count=2)
                self.rejected(reports)

    def test_duplicate_json_fields_are_rejected(self):
        self.write(receipts())
        path = self.folder / 'paxel-registered-native-reload.json'
        path.write_text(path.read_text().replace('"online": false', '"online": false, "online": false', 1))
        with self.assertRaisesRegex(ValueError, 'Duplicate'):
            reader.verify_paxel_receipts(self.folder)

    def test_primitive_mutation_control_itself_remains_active_under_optimization(self):
        # A broken decoder that collapses every typed tree must be rejected by
        # the first mutation control, including when this suite runs with -O.
        with patch.object(reader.StrictNBT, 'read', return_value='collapsed'):
            with self.assertRaisesRegex(ValueError, 'Typed native mutation was ignored'):
                reader.negative_controls()

    def test_runner_records_and_checks_the_reader_source_hash(self):
        self.write(receipts())
        expected = runner.paxel_reader_evidence()
        source = RUNTIME / 'paxel_native_nbt.py'
        self.assertEqual(str(source), expected['path'])
        self.assertEqual(hashlib.sha256(source.read_bytes()).hexdigest(), expected['sha256'])
        result = runner.verify_paxel_receipts_pinned(self.folder, expected)
        self.assertEqual(expected['sha256'], result['reader_source_sha256'])
        bad = {**expected, 'sha256': '0' * 64}
        with self.assertRaisesRegex(ValueError, 'changed during the run'):
            runner.verify_paxel_receipts_pinned(self.folder, bad)

    def retention_fixture(self):
        source = self.folder / 'plugins' / 'FluffyBackpackProbe'
        source.mkdir(parents=True)
        (self.folder / 'evidence').mkdir()
        for name, data in zip(('paxel-registered-restart-fixtures.json', 'paxel-registered-native-reload.json'), receipts()):
            (source / name).write_text(json.dumps(data))
        return source

    def test_raw_native_streams_are_retained_and_the_uploaded_copy_is_validated(self):
        source = self.retention_fixture()
        retained = runner.retain_paxel_receipts(self.folder)
        self.assertEqual(2, len(retained))
        for name, identity in retained.items():
            original = (source / name).read_bytes()
            self.assertEqual(original, (self.folder / 'evidence' / name).read_bytes())
            self.assertEqual({'size': len(original), 'sha256': hashlib.sha256(original).hexdigest()}, identity)
        result = runner.verify_paxel_receipts_pinned(self.folder / 'evidence', runner.paxel_reader_evidence())
        self.assertEqual(1548, result['native_inventory_slots_verified'])
        with self.assertRaisesRegex(ValueError, 'stale retained'):
            runner.retain_paxel_receipts(self.folder)

    def test_changed_raw_native_evidence_copy_is_rejected(self):
        self.retention_fixture()
        with patch.object(runner.shutil, 'copy2', side_effect=lambda source, destination: destination.write_bytes(b'truncated')):
            with self.assertRaisesRegex(ValueError, 'changed while retaining'):
                runner.retain_paxel_receipts(self.folder)


if __name__ == '__main__':
    unittest.main()
