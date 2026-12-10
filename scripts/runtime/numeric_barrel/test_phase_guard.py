import json
import unittest

from phase_guard import FLAT_SETTINGS, verify_phase


class PhaseGuardTest(unittest.TestCase):
    def test_settings_and_clean_phases(self):
        settings = json.loads(FLAT_SETTINGS)
        self.assertEqual([1, 2, 1], [layer['height'] for layer in settings['layers']])
        self.assertEqual(['minecraft:bedrock', 'minecraft:dirt', 'minecraft:grass_block'],
                         [layer['block'] for layer in settings['layers']])
        self.assertFalse(settings['features'])
        self.assertFalse(settings['lakes'])
        self.assertEqual([], settings['structure_overrides'])
        for phase in ('seed', 'apply', 'verify'):
            verify_phase(phase, self.report(phase), 'Done (12.3s)!\nStopping server\n')

    def test_rejects_dirty_or_ambiguous_phases(self):
        report = self.report('seed')
        clean = 'Done (12.3s)!\nStopping server\n'
        for bad in ('', report + report, self.report('apply'), report.replace('failures: 0', 'failures: 01'), report + 'FAIL seed\n'):
            with self.subTest(report=bad), self.assertRaises(AssertionError):
                verify_phase('seed', bad, clean)
        for bad in ('', 'Stopping server\nDone (12.3s)!', 'Done (12.3s)!',
                    clean + '[00:00:00 ERROR]: No key layers in MapLike[{}]',
                    '[00:00:00 ERROR]: unrelated error\n' + clean,
                    clean + 'Watchdog thread', clean + 'java.lang.NoSuchMethodError'):
            with self.subTest(console=bad), self.assertRaises(AssertionError):
                verify_phase('seed', report, bad)
        with self.assertRaises(AssertionError):
            verify_phase('unknown', report, clean)

    @staticmethod
    def report(phase):
        return (f'PASS {phase}: native Barrel/MiniBarrel private group, occupied outputs, '
                'zero reserve, full reserve, custom metadata, display and restart\nfailures: 0\n')


if __name__ == '__main__':
    unittest.main()
