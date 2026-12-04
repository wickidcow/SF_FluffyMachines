import base64
import json
from pathlib import Path
import sqlite3
import struct
import tempfile
import unittest
import run_probe as gate


def nbt(value=9_007_199_254_741_111, tag=4):
    raw = struct.pack('>q', value) if tag == 4 else struct.pack('>i', value)
    return base64.b64encode(b'\x0a\x00\x00' + bytes([tag]) + b'\x00\x05owner' + raw + b'\x00').decode()


def valid(phase='seed', case='primary'):
    return {'phase': phase, 'case': case, 'checks': {k: True for k in gate.CHECKS}, 'passed': True, 'pid': 101,
            'player': gate.CASES[case], 'dolly_slot': 40 if case == 'rich' else 3, 'registered_usable': True,
            'has_research': False, 'profile_backpack_num': 0, 'initial_profile_backpack_num': 0,
            'backpack_uuid': None, 'backpack_owner': None, 'clicked_offset': 1 if case == 'secondary' else 0,
            'event': {'event_item_class': 'org.bukkit.craftbukkit.inventory.CraftItemStack',
                      'event_native_is_original': True, 'event_native_is_current_hand': True,
                      'online': True, 'connected': True, 'hand': 'OFF_HAND' if case == 'rich' else 'HAND',
                      'use_item': 'DENY', 'use_block': 'DENY', 'operation_pending_at_monitor': False,
                      'native_hand_object_retained_after': True,
                      'clicked': {'primary': [64, 4, 64], 'secondary': [81, 4, 64], 'rich': [96, 4, 64]}[case]}}


class RefusalReceipts(unittest.TestCase):
    def reject(self, mutation):
        row = valid(); mutation(row)
        with self.assertRaises(RuntimeError): gate.validate_row(row, 'seed', 'primary')
    def test_all_phases_cases(self):
        for phase in gate.PHASES:
            for case in gate.CASES: gate.validate_row(valid(phase, case), phase, case)
    def test_missing_check(self): self.reject(lambda r: r['checks'].pop('operation_completed'))
    def test_extra_check(self): self.reject(lambda r: r['checks'].update(extra=True))
    def test_numeric_true(self): self.reject(lambda r: r['checks'].update(no_backpack_identity=1))
    def test_false_source_preservation(self): self.reject(lambda r: r['checks'].update(full_source_metadata=False))
    def test_false_result(self): self.reject(lambda r: r.update(passed=False))
    def test_bool_pid(self): self.reject(lambda r: r.update(pid=True))
    def test_new_backpack_binding(self): self.reject(lambda r: r.update(backpack_uuid='new'))
    def test_new_owner_binding(self): self.reject(lambda r: r.update(backpack_owner='new'))
    def test_new_backpack_allocation(self): self.reject(lambda r: r.update(profile_backpack_num=1))
    def test_nonzero_initial_allocation(self): self.reject(lambda r: r.update(initial_profile_backpack_num=1))
    def test_original_counter_must_be_explicit_integer(self): self.reject(lambda r: r.update(initial_profile_backpack_num=0.0))
    def test_case_slot_must_be_explicit_integer(self): self.reject(lambda r: r.update(dolly_slot=3.0))
    def test_case_offset_must_not_be_boolean(self): self.reject(lambda r: r.update(clicked_offset=False))
    def test_wrong_actual_half(self): self.reject(lambda r: r['event'].update(clicked=[65, 4, 64]))
    def test_wrong_hand(self): self.reject(lambda r: r['event'].update(hand='OFF_HAND'))
    def test_detached_player(self): self.reject(lambda r: r['event'].update(connected=False))
    def test_wrong_native_entry_reference(self): self.reject(lambda r: r['event'].update(event_native_is_current_hand=False))
    def test_reference_replacement_diagnostic_only(self):
        row = valid(); row['event']['native_hand_object_retained_after'] = False; gate.validate_row(row, 'seed', 'primary')
    def test_wrong_event_result(self): self.reject(lambda r: r['event'].update(use_item='DEFAULT'))
    def test_unselected_long_pdc_change(self):
        a = [''] * 43; b = [''] * 43; a[35] = nbt(); b[35] = nbt(9_007_199_254_741_112)
        with self.assertRaises(RuntimeError): gate.compare_items(a, b, 'all43', [], 43)
    def test_numeric_type_change(self):
        with self.assertRaises(RuntimeError): gate.compare_items([nbt(7)], [nbt(7, 3)], 'type', [], 1)
    def test_item_disappearance(self):
        with self.assertRaises(RuntimeError): gate.compare_items([nbt()], [''], 'lost', [], 1)
    def test_full_layout_required(self):
        with self.assertRaises(RuntimeError): gate.compare_items([''], [''], 'short', [], 43)
    def messages(self):
        return [{'ordinal': 1, 'kind': 'click', 'name': 'DollyPrimary'},
                {'ordinal': 2, 'kind': 'system_chat', 'name': 'DollyPrimary', 'content': 'This Dolly cannot preserve that chest name. The chest was left untouched.'},
                {'ordinal': 3, 'kind': 'system_chat', 'name': 'DollyPrimary', 'content': 'You cannot pick up this chest.'}]
    def test_both_actual_messages_required(self):
        self.assertTrue(gate.refusal_seen(self.messages(), 'DollyPrimary'))
        self.assertFalse(gate.refusal_seen(self.messages()[:2], 'DollyPrimary'))
    def test_old_message_does_not_prove_refusal(self):
        r = self.messages(); r[1]['ordinal'] = 0; self.assertFalse(gate.refusal_seen(r, 'DollyPrimary'))
    def test_other_actor_message(self):
        r = self.messages(); r[2]['name'] = 'DollySecondary'; self.assertFalse(gate.refusal_seen(r, 'DollyPrimary'))
    def test_duplicate_click_rejected(self):
        r = self.messages(); r.append({'ordinal': 4, 'kind': 'click', 'name': 'DollyPrimary'}); self.assertFalse(gate.refusal_seen(r, 'DollyPrimary'))
    def files(self, rows, pid=101):
        with tempfile.TemporaryDirectory() as d:
            p = Path(d)
            for case, row in rows.items(): (p / ('seed-' + case + '.json')).write_text(json.dumps(row))
            return gate.read_phase_rows(p, 'seed', list(rows), pid)
    def test_duplicate_receipt_under_other_case_filename(self):
        with self.assertRaises(RuntimeError): self.files({'primary': valid(), 'secondary': valid()})
    def test_wrong_launched_pid(self):
        with self.assertRaises(RuntimeError): self.files({'primary': valid()}, 102)
    def test_actual_phase_processes(self):
        m = {'phases': [{'phase': p, 'server_pid': 10 + i, 'server_exit': 0, 'client_exit': 0} for i, p in enumerate(gate.PHASES)]}
        self.assertEqual(gate.phase_processes(m), {'seed': 10, 'verify': 11})
        m['phases'][1]['server_pid'] = 10
        with self.assertRaises(RuntimeError): gate.phase_processes(m)
    def test_failed_native_exit(self):
        m = {'phases': [{'phase': p, 'server_pid': 10 + i, 'server_exit': 0, 'client_exit': 0} for i, p in enumerate(gate.PHASES)]}
        m['phases'][1]['server_exit'] = 1
        with self.assertRaises(RuntimeError): gate.phase_processes(m)
    def terrain(self):
        return [{'kind': 'position_ack', 'name': 'DollyPrimary', 'ordinal': 1, 'x': -.5, 'z': 16.5},
                {'kind': 'chunk_received', 'name': 'DollyPrimary', 'ordinal': 2, 'x': -1, 'z': 1},
                {'kind': 'terrain_loaded', 'name': 'DollyPrimary', 'ordinal': 3, 'chunks_received': 1, 'initial_position_chunk': [-1, 1]}]
    def test_received_initial_chunk(self): gate.validate_terrain(self.terrain(), 'DollyPrimary')
    def test_future_chunk_not_ready(self):
        r = self.terrain(); r[1]['ordinal'] = 4
        with self.assertRaises(RuntimeError): gate.validate_terrain(r, 'DollyPrimary')
    def test_other_chunk_not_ready(self):
        r = self.terrain(); r[1]['x'] = 0
        with self.assertRaises(RuntimeError): gate.validate_terrain(r, 'DollyPrimary')
    def database(self, root, backpack=False, inventory=False, allocation=0):
        path = root / 'evidence/persisted-images/seed/data-storage/Slimefun/profile.db'; path.parent.mkdir(parents=True)
        db = sqlite3.connect(path)
        db.executescript('CREATE TABLE player_profile(p_uuid TEXT,p_name TEXT,b_num INTEGER); CREATE TABLE player_backpack(b_id TEXT); CREATE TABLE backpack_inventory(b_id TEXT,i_slot INTEGER,i_item BLOB);')
        db.execute('INSERT INTO player_profile VALUES(?,?,?)', ('native-uuid', 'DollyPrimary', allocation))
        if backpack: db.execute('INSERT INTO player_backpack VALUES(?)', ('unexpected',))
        if inventory: db.execute('INSERT INTO backpack_inventory VALUES(?,?,?)', ('unexpected', 0, b'exact blob'))
        db.commit(); db.close()
        return {'phase': 'seed', 'persisted_files': {'data-storage/Slimefun/profile.db': {'snapshot_path': str(path.relative_to(root)), 'size': path.stat().st_size, 'sha256': gate.digest(path)}}}
    def test_read_only_complete_database_positive(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d); phase = self.database(root)
            data = gate.profile_database(root, phase, {'native-uuid': 'DollyPrimary'}); self.assertEqual(data['player_backpack']['rows'], [])
    def test_any_backpack_row_rejected(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d); phase = self.database(root, backpack=True)
            with self.assertRaises(RuntimeError): gate.profile_database(root, phase, {'native-uuid': 'DollyPrimary'})
    def test_orphan_inventory_row_rejected(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d); phase = self.database(root, inventory=True)
            with self.assertRaises(RuntimeError): gate.profile_database(root, phase, {'native-uuid': 'DollyPrimary'})
    def test_saved_nonzero_allocation_rejected(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d); phase = self.database(root, allocation=1)
            with self.assertRaises(RuntimeError): gate.profile_database(root, phase, {'native-uuid': 'DollyPrimary'})
    def test_changed_retained_database_bytes_rejected(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d); phase = self.database(root); phase['persisted_files']['data-storage/Slimefun/profile.db']['sha256'] = '0' * 64
            with self.assertRaises(RuntimeError): gate.profile_database(root, phase, {'native-uuid': 'DollyPrimary'})


if __name__ == '__main__': unittest.main()
