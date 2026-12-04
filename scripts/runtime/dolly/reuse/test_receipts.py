import base64
import copy
import json
from pathlib import Path
import struct
import tempfile
import unittest
import run_probe as gate


def nbt(value=9_007_199_254_741_111, tag=4):
    payload = struct.pack('>q', value) if tag == 4 else struct.pack('>i', value)
    return base64.b64encode(b'\x0a\x00\x00' + bytes([tag]) + b'\x00\x05owner' + payload + b'\x00').decode()


def valid(phase='seed', case='single'):
    checks = gate.case_checks(phase)
    row = {'phase': phase, 'case': case, 'checks': {key: True for key in checks}, 'passed': True, 'pid': 101,
            'player': gate.CASES[case], 'dolly_slot': 40 if case == 'offhand' else 3, 'registered_usable': True,
            'has_research': False, 'backpack_owner': 'fixture-owner', 'uuid': 'fixture-owner',
            'backpack_uuid': 'fixture-storage', 'profile_backpack_num': 1,
            'backpack_cached_before_' + phase: False,
            'event': {'event_item_class': 'org.bukkit.craftbukkit.inventory.CraftItemStack',
                      'event_native_is_original': True, 'event_native_is_current_hand': True,
                      'online': True, 'connected': True, 'hand': 'OFF_HAND' if case == 'offhand' else 'HAND',
                      'use_item': 'DENY', 'use_block': 'DENY', 'pending_at_monitor': True, 'operation_pending_at_monitor': True, 'native_hand_object_retained_after': True}}
    if phase in gate.ASYNC_PHASES:
        row.update(complete_tick=12, complete_nanos=500)
        row['event'].update(tick_before=10, nanos_before=200, read_barrier_held_at_monitor=True, backpack_cold_at_monitor=True)
        row['read_barrier'] = {'executor_class': 'com.xzavier0722.mc.plugin.slimefun4.storage.controller.TrackedReadExecutor',
                               'workers': 2, 'entered': 2, 'exited': 2, 'threads': ['reader-1', 'reader-2'],
                               'armed_tick': 9, 'monitor_tick': 10, 'release_tick': 11,
                               'armed_nanos': 100, 'monitor_nanos': 300, 'released_nanos': 400,
                               'queued_before': 0, 'queued_at_monitor': 1,
                               'released_normally': True, 'timed_out': False, 'interrupted': False}
    return row


class Receipts(unittest.TestCase):
    def test_all_phase_shapes(self):
        for phase in gate.PHASES:
            for case in gate.CASES:
                gate.validate_row(valid(phase, case), phase, case)

    def reject(self, mutation, phase='seed'):
        row = valid(phase); mutation(row)
        with self.assertRaises(RuntimeError):
            gate.validate_row(row, phase, 'single')

    def test_missing_check(self): self.reject(lambda r: r['checks'].pop('full_backpack'))
    def test_extra_check(self): self.reject(lambda r: r['checks'].update(extra=True))
    def test_numeric_true_rejected(self): self.reject(lambda r: r['checks'].update(full_player_inventory=1))
    def test_false_native_assertion(self): self.reject(lambda r: r['checks'].update(actual_event_path=False))
    def test_nonboolean_result(self): self.reject(lambda r: r.update(passed=1))
    def test_bool_pid_rejected(self): self.reject(lambda r: r.update(pid=True))
    def test_wrong_hand(self): self.reject(lambda r: r['event'].update(hand='OFF_HAND'))
    def test_detached_actor_rejected(self): self.reject(lambda r: r['event'].update(connected=False))
    def test_replaced_native_handle(self): self.reject(lambda r: r['event'].update(event_native_is_current_hand=False))
    def test_wrong_dispatch_result(self): self.reject(lambda r: r['event'].update(use_item='DEFAULT'))
    def test_fabricated_pending_number(self): self.reject(lambda r: r['event'].update(pending_at_monitor=1))
    def test_correct_replacement_object_is_not_semantic_failure(self):
        row = valid(); row['event']['native_hand_object_retained_after'] = False
        gate.validate_row(row, 'seed', 'single')
    def test_prefetched_backpack(self): self.reject(lambda r: r.update(backpack_cached_before_place=True), 'place')
    def test_cold_cache_alone_does_not_prove_async(self):
        self.reject(lambda r: r.pop('read_barrier'), 'place')
    def test_immediate_completion_cannot_qualify(self):
        self.reject(lambda r: r['event'].update(pending_at_monitor=False), 'place')
    def test_unrelated_delayed_observer_cannot_qualify(self):
        self.reject(lambda r: r['event'].update(operation_pending_at_monitor=False), 'place')
    def test_barrier_timeout_cannot_qualify(self):
        self.reject(lambda r: r['read_barrier'].update(timed_out=True), 'place')
    def test_barrier_interruption_cannot_qualify(self):
        self.reject(lambda r: r['read_barrier'].update(interrupted=True), 'place')
    def test_shutdown_cleanup_cannot_qualify(self):
        self.reject(lambda r: r['read_barrier'].update(released_normally=False), 'place')
    def test_not_all_workers_held(self):
        self.reject(lambda r: r['read_barrier'].update(entered=1), 'place')
    def test_leaked_worker_rejected(self):
        self.reject(lambda r: r['read_barrier'].update(exited=1), 'place')
    def test_duplicate_worker_rejected(self):
        self.reject(lambda r: r['read_barrier'].update(threads=['reader-1', 'reader-1']), 'place')
    def test_boolean_worker_count_rejected(self):
        self.reject(lambda r: r['read_barrier'].update(workers=True), 'place')
    def test_no_actual_read_queued(self):
        self.reject(lambda r: r['read_barrier'].update(queued_at_monitor=0), 'place')
    def test_preexisting_queued_work_cannot_prove_read(self):
        self.reject(lambda r: r['read_barrier'].update(queued_before=1), 'place')
    def test_release_before_monitor_rejected(self):
        self.reject(lambda r: r['read_barrier'].update(released_nanos=299), 'place')
    def test_release_on_event_tick_rejected(self):
        self.reject(lambda r: r['read_barrier'].update(release_tick=10), 'place')
    def test_completion_before_release_rejected(self):
        self.reject(lambda r: r.update(complete_nanos=399), 'place')
    def test_warmed_cache_at_monitor_rejected(self):
        self.reject(lambda r: r['event'].update(backpack_cold_at_monitor=False), 'place')
    def test_numeric_held_flag_rejected(self):
        self.reject(lambda r: r['event'].update(read_barrier_held_at_monitor=1), 'place')
    def test_other_executor_rejected(self):
        self.reject(lambda r: r['read_barrier'].update(executor_class='synthetic.executor'), 'place')
    def test_barrier_not_applied_to_ordinary_seed(self):
        self.reject(lambda r: r.update(read_barrier=valid('place')['read_barrier']))
    def test_extra_storage_allocation(self): self.reject(lambda r: r.update(profile_backpack_num=2))
    def test_owner_change(self): self.reject(lambda r: r.update(backpack_owner='other'))
    def test_full_layout_required(self):
        with self.assertRaises(RuntimeError): gate.compare_items([''], [], 'short', [], 43)
    def test_unselected_typed_owner_change(self):
        a = [''] * 43; b = [''] * 43; a[35] = nbt(); b[35] = nbt(9_007_199_254_741_112)
        with self.assertRaises(RuntimeError): gate.compare_items(a, b, 'unselected', [], 43)
    def test_native_type_not_normalized(self):
        with self.assertRaises(RuntimeError): gate.compare_items([nbt(7)], [nbt(7, 3)], 'typed', [], 1)
    def test_item_disappearance(self):
        with self.assertRaises(RuntimeError): gate.compare_items([nbt()], [''], 'lost', [], 1)
    def test_whole_typed_item_positive(self):
        out = []; gate.compare_items([nbt()], [nbt()], 'same', out, 1); self.assertEqual(len(out), 1)
    def test_client_update_must_follow_click(self):
        row = {'ordinal': 1, 'kind': 'inventory', 'name': 'DollySingle', 'packet': 'window_items', 'slot': 39, 'item_id': 855, 'amount': 1}
        self.assertFalse(gate.client_item_seen([row, {'ordinal': 2, 'kind': 'click', 'name': 'DollySingle'}], 'DollySingle', 3, 855, True))
    def test_actual_client_window_slot_mapping(self):
        rows = [{'ordinal': 1, 'kind': 'click', 'name': 'DollyOffhand'}, {'ordinal': 2, 'kind': 'inventory', 'name': 'DollyOffhand', 'packet': 'set_slot_0', 'slot': 45, 'item_id': 855, 'amount': 1}]
        self.assertTrue(gate.client_item_seen(rows, 'DollyOffhand', 40, 855, True))
        rows[-1]['slot'] = 39
        self.assertFalse(gate.client_item_seen(rows, 'DollyOffhand', 40, 855, True))
    def test_secondary_half_name_change(self):
        a = {'material': 'CHEST', 'block_data': 'fixture', 'lock': 'lock', 'custom_name': 'a', 'items': [''] * 27, 'full_state_item': nbt()}
        b = copy.deepcopy(a); b['custom_name'] = 'b'
        with self.assertRaises(RuntimeError): gate.compare_halves([a, a], [a, b], 'secondary', [], 2)

    def phase_files(self, entries, pid=101):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for filename_case, value in entries.items():
                (root / ('seed-' + filename_case + '.json')).write_text(json.dumps(value))
            return gate.read_phase_rows(root, 'seed', list(entries), pid)

    def test_phase_filename_case_identity(self):
        rows = self.phase_files({case: valid('seed', case) for case in gate.CASES})
        self.assertEqual([case for case, row in rows], list(gate.CASES))

    def test_duplicate_single_receipt_under_double_filename(self):
        with self.assertRaises(RuntimeError): self.phase_files({'single': valid(), 'double': valid()})

    def test_swapped_case_files(self):
        with self.assertRaises(RuntimeError): self.phase_files({'single': valid('seed', 'double'), 'double': valid()})

    def test_receipt_pid_must_match_launched_process(self):
        with self.assertRaises(RuntimeError): self.phase_files({'single': valid()}, 900)

    def manifest(self):
        return {'phases': [{'phase': phase, 'server_pid': 100 + i, 'server_exit': 0, 'client_exit': 0} for i, phase in enumerate(gate.PHASES)]}

    def test_process_manifest_positive(self):
        self.assertEqual(gate.phase_processes(self.manifest()), {p: 100 + i for i, p in enumerate(gate.PHASES)})

    def test_duplicate_process_phase(self):
        m = self.manifest(); m['phases'][1]['phase'] = 'seed'
        with self.assertRaises(RuntimeError): gate.phase_processes(m)

    def test_reused_native_pid(self):
        m = self.manifest(); m['phases'][1]['server_pid'] = 100
        with self.assertRaises(RuntimeError): gate.phase_processes(m)

    def test_failed_client_exit(self):
        m = self.manifest(); m['phases'][1]['client_exit'] = 1
        with self.assertRaises(RuntimeError): gate.phase_processes(m)

    def terrain(self):
        return [{'kind': 'position_ack', 'name': 'DollySingle', 'ordinal': 1, 'x': -0.5, 'z': 16.5},
                {'kind': 'chunk_received', 'name': 'DollySingle', 'ordinal': 2, 'x': -1, 'z': 1},
                {'kind': 'terrain_loaded', 'name': 'DollySingle', 'ordinal': 3, 'chunks_received': 1, 'initial_position_chunk': [-1, 1]}]

    def test_paper_unbatched_chunk_readiness(self): gate.validate_terrain(self.terrain(), 'DollySingle')
    def test_chunk_must_arrive_before_player_loaded(self):
        rows = self.terrain(); rows[1]['ordinal'] = 4
        with self.assertRaises(RuntimeError): gate.validate_terrain(rows, 'DollySingle')
    def test_other_chunk_cannot_establish_readiness(self):
        rows = self.terrain(); rows[1]['x'] = 0
        with self.assertRaises(RuntimeError): gate.validate_terrain(rows, 'DollySingle')
    def test_fabricated_initial_chunk(self):
        rows = self.terrain(); rows[2]['initial_position_chunk'] = [0, 0]
        with self.assertRaises(RuntimeError): gate.validate_terrain(rows, 'DollySingle')

    def refusal(self):
        return [{'ordinal': 1, 'kind': 'click', 'name': 'DollySingle'},
                {'ordinal': 2, 'kind': 'system_chat', 'name': 'DollySingle', 'content': 'This Dolly is not carrying a chest!'}]
    def test_actual_empty_refusal(self): self.assertTrue(gate.empty_refusal_seen(self.refusal(), 'DollySingle'))
    def test_old_chat_is_not_refusal(self):
        rows = self.refusal(); rows[1]['ordinal'] = 0
        self.assertFalse(gate.empty_refusal_seen(rows, 'DollySingle'))
    def test_other_players_refusal_does_not_count(self):
        rows = self.refusal(); rows[1]['name'] = 'DollyDouble'
        self.assertFalse(gate.empty_refusal_seen(rows, 'DollySingle'))
    def test_bound_reuse_checks_same_storage(self):
        row = valid('reuse'); row['checks']['same_storage_identity'] = False
        with self.assertRaises(RuntimeError): gate.validate_row(row, 'reuse', 'single')
    def test_empty_refusal_cannot_skip_exact_state(self):
        row = valid('empty'); row['checks'].pop('empty_refusal_completed_without_mutation')
        with self.assertRaises(RuntimeError): gate.validate_row(row, 'empty', 'single')

    def persisted(self, root):
        phase = {'phase': 'seed', 'persisted_files': {}}
        for rel in ['data-storage/Slimefun/block-storage.db', 'data-storage/Slimefun/profile.db', 'dolly-world/playerdata/native-uuid.dat']:
            p = root / 'evidence/persisted-images/seed' / rel; p.parent.mkdir(parents=True, exist_ok=True); p.write_bytes(b'exact native image')
            phase['persisted_files'][rel] = {'size': p.stat().st_size, 'sha256': gate.digest(p), 'snapshot_path': str(p.relative_to(root))}
        return phase
    def test_quiescent_images_are_complete_and_bound(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory); phase = self.persisted(root)
            self.assertEqual(gate.validate_persisted_images(root, phase, ['native-uuid']), 3)
    def test_changed_prior_database_image_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory); phase = self.persisted(root)
            (root / 'evidence/persisted-images/seed/data-storage/Slimefun/profile.db').write_bytes(b'changed native row')
            with self.assertRaises(RuntimeError): gate.validate_persisted_images(root, phase, ['native-uuid'])
    def test_missing_prior_player_image_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory); phase = self.persisted(root)
            phase['persisted_files'].pop('dolly-world/playerdata/native-uuid.dat')
            with self.assertRaises(RuntimeError): gate.validate_persisted_images(root, phase, ['native-uuid'])


if __name__ == '__main__': unittest.main()
