import base64
import copy
import struct
import json
import tempfile
from pathlib import Path
import unittest
from unittest.mock import patch
import zipfile
import run_probe as p

def environment(version='26.2.26'):
    providers = []
    for name, (machine_id, machine_class, registry_class) in p.PROVIDERS.items():
        recipes = []
        for recipe, (required, materials, virtual) in p.RECIPES.items():
            recipes.append({'name': recipe, 'required': required, 'virtual': virtual,
                            'input': [item(amount, material=materials[index]) for index, amount in enumerate(required)] + [''] * (9 - len(required)),
                            'output': [item(1, material='paper')]})
        providers.append({'name': name, 'id': machine_id,
            'registered_autocrafter_class': 'io.ncbpfluffybear.fluffymachines.machines.' + machine_class,
            'registered_ticker_synchronized': False,
            'recipe_registry_class': 'io.github.thebusybiscuit.slimefun4.implementation.items.multiblocks.' + registry_class,
            'recipe_storage_before': 100, 'recipe_storage_after': 112, 'constructed_recipes': recipes})
    return {'core_version': '4.1.83', 'fluffy_version': version, 'providers': providers,
            'public_recipe_registration': 'MultiBlockMachine.addRecipe',
            'public_virtual_registration': 'SlimefunItem.register/VirtualItemHandler'}

def reports(mode='baseline'):
    version='26.2.26' if mode=='baseline' else '26.2.27'
    seed={'pid':11,'phase':'run','passed':mode=='fixed','environment':environment(version),'cases':[]}
    restart={'pid':12,'phase':'read','passed':True,'environment':environment(version),'cases':[]}
    for name in sorted(p.SCENARIOS):
        failed=p.NEGATIVE_ASSERTIONS.get(name,set()) if mode=='baseline' else set()
        seed['cases'].append({'name':name,'passed':not failed,'assertions':[{'id':a,'passed':a not in failed} for a in sorted(p.SEED_ASSERTIONS)]})
        restart['cases'].append({'name':'restart-'+name,'passed':True,'assertions':[{'id':a,'passed':True} for a in sorted(p.RESTART_ASSERTIONS)]})
    return seed,restart

class ReaderContract(unittest.TestCase):
    def accepted(self,seed,restart,mode='baseline',errors=()):
        return p.validate_reports(seed,restart,mode,errors,addon_version='26.2.27' if mode=='fixed' else None)['accepted']
    def changed(self,change):
        seed,restart=reports();change(seed,restart);self.assertFalse(self.accepted(seed,restart))
    def test_baseline_expected_negative(self):self.assertTrue(self.accepted(*reports()))
    def test_fixed_requires_complete_positive(self):self.assertTrue(self.accepted(*reports('fixed'),mode='fixed'))
    def test_baseline_never_accepted_as_fixed(self):self.assertFalse(self.accepted(*reports(),mode='fixed'))
    def test_missing_case(self):self.changed(lambda s,r:s['cases'].pop())
    def test_duplicate_case(self):self.changed(lambda s,r:s['cases'].append(copy.deepcopy(s['cases'][0])))
    def test_missing_restart(self):self.changed(lambda s,r:r['cases'].pop())
    def test_duplicate_restart(self):self.changed(lambda s,r:r['cases'].append(copy.deepcopy(r['cases'][0])))
    def test_missing_assertion(self):self.changed(lambda s,r:s['cases'][0]['assertions'].pop())
    def test_duplicate_assertion(self):self.changed(lambda s,r:s['cases'][0]['assertions'].append(copy.deepcopy(s['cases'][0]['assertions'][0])))
    def test_numeric_boolean(self):self.changed(lambda s,r:s['cases'][0]['assertions'][0].update(passed=1))
    def test_inconsistent_aggregate(self):self.changed(lambda s,r:s.update(passed=True))
    def test_shared_process(self):self.changed(lambda s,r:r.update(pid=s['pid']))
    def test_boolean_process(self):self.changed(lambda s,r:s.update(pid=True))
    def test_missing_phase(self):self.changed(lambda s,r:s.pop('phase'))
    def test_plugin_error(self):self.assertFalse(self.accepted(*reports(),errors=['actual plugin failure']))
    def test_fatal(self):self.changed(lambda s,r:r.update(fatal='broken restart'))
    def test_changed_environment(self):self.changed(lambda s,r:r['environment'].update(core_version='other'))
    def test_unregistered_recipe(self):self.changed(lambda s,r:s['environment'].update(public_recipe_registration='private replacement'))
    def test_boolean_registry_size(self):self.changed(lambda s,r:s['environment']['providers'][0].update(recipe_storage_before=True,recipe_storage_after=13))
    def test_extra_failure(self):
        def f(s,r):
            row=next(x for x in s['cases'] if x['name']=='enhanced/one-control');row['passed']=False;row['assertions'][0]['passed']=False
        self.changed(f)

def item(count=2,owner_tag=4,material='light_blue_glazed_terracotta'):
    def text(v):
        b=v.encode();return struct.pack('>H',len(b))+b
    def tag(kind,name,value):return bytes([kind])+text(name)+value
    data=b'\x0a\x00\x00'+tag(8,'id',text('minecraft:' + material))+tag(3,'count',struct.pack('>i',count))
    data+=tag(10,'components',tag(owner_tag,'typed_owner',struct.pack('>q' if owner_tag==4 else '>i',37))+b'\x00')+b'\x00'
    return base64.b64encode(data).decode()

class TypedBoundary(unittest.TestCase):
    def test_complete_native_stream(self):
        before=[item()]+['']*80;p.compare_streams(before,before,'control',[])
    def test_missing_slot(self):
        with self.assertRaises(RuntimeError):p.compare_streams(['']*80,['']*81,'missing',[])
    def test_count_change(self):
        with self.assertRaises(RuntimeError):p.compare_streams([item()]+['']*80,[item(3)]+['']*80,'amount',[])
    def test_typed_mutation(self):
        with self.assertRaises(RuntimeError):p.compare_streams([item()]+['']*80,[item(owner_tag=3)]+['']*80,'typed',[])
    def test_encoded_count(self):self.assertEqual(p.raw_count(item(3)),3)
    def test_truncated_native_item(self):
        with self.assertRaises((ValueError,RuntimeError)):p.raw_count(base64.b64encode(b'\x0a\x00').decode())




def raw_evidence(work, mode='fixed'):
    seed, restart = reports(mode)
    fixtures, encodings = [], []
    for row in seed['cases']:
        name = row['name']; provider, case = name.split('/')
        recipe, initial, energy, actions, layout, enabled, valid = p.CASE_CONFIG[case]
        required, materials, virtual = p.RECIPES[recipe]
        registered = next(r for r in next(v for v in seed['environment']['providers'] if v['name'] == provider)['constructed_recipes'] if r['name'] == recipe)
        before = [''] * 81
        for index, amount in enumerate(initial): before[p.INPUTS[index]] = item(amount, material=materials[index] if valid else 'granite')
        if layout != 'empty': before[33] = item(64 if layout == 'full' else 63, material='dirt')
        before[34] = item(64 if layout == 'full' else 13, material='emerald')
        before[65] = item(37, material='diamond'); before[77] = item(5, material='emerald')
        def picture(trace):
            image = before.copy()
            for index, amount in enumerate(trace[0]): image[p.INPUTS[index]] = item(amount, material=materials[index] if valid else 'granite') if amount else ''
            if layout == 'empty': image[33] = item(trace[2], material='paper') if trace[2] else ''
            return image
        steps = []
        wanted = p.CONTRACT_TRACES[case]; one = p.BASELINE_OVERRIDES.get(case, wanted)
        actual = one if mode == 'baseline' else wanted
        for index, (w, b, a) in enumerate(zip(wanted, one, actual)):
            step = {'tick': index + 1, 'action': actions[index]}
            for prefix, trace, baseline in [('expected',w,False),('one_per_slot',b,True),('actual',a,mode=='baseline')]:
                step.update({prefix + '_energy': trace[1], prefix + '_input': trace[0] + [0] * (9-len(trace[0])),
                    prefix + '_output': trace[2], prefix + '_ready': str(trace[3]).lower() if prefix=='actual' else trace[3],
                    prefix + '_callbacks': p.expected_callbacks(case,baseline)})
            step.update(menu_expected=picture(w), one_per_slot_oracle=picture(b), menu_after=picture(a)); steps.append(step)
        state = {'id':p.PROVIDERS[provider][0], 'energy-charge':str(actual[-1][1]),'enabled':str(enabled).lower(),'single-craft-ready':str(actual[-1][3]).lower()}
        world = {str(index):'minecraft:air' for index in range(75)}
        row['observation'] = {'provider':provider,'machine_id':p.PROVIDERS[provider][0],'recipe':recipe,'required_amounts':required,'initial_amounts':initial,
            'ticks':len(actions),'actions':actions,'initial_energy':energy,'layout':layout,'enabled':enabled,'valid':valid,'virtual':virtual,
            'recipe_input':registered['input'],'recipe_output':registered['output'][0],'menu_before':before,'steps':steps,
            'menu_expected':steps[-1]['menu_expected'],'one_per_slot_oracle':steps[-1]['one_per_slot_oracle'],'menu_after':steps[-1]['menu_after'],
            'expected_energy_after':wanted[-1][1],'actual_energy_after':actual[-1][1],'expected_ready_after':wanted[-1][3],
            'expected_callbacks':p.expected_callbacks(case),'one_per_slot_callbacks':p.expected_callbacks(case,True),
            'actual_callbacks':p.expected_callbacks(case,mode=='baseline'),'actual_state_after':state,'world_before':world,'world_after':world}
        fixtures.append({'name':name,'menu':steps[-1]['menu_after'],'state':state,'world':world,'inventory_lengths':[54,27],'seed_pid':seed['pid']})
        encodings.append({'name':name,'seed':steps[-1]['menu_after'],'restart':steps[-1]['menu_after']})
    folder=work/'plugins/FluffyAutoCrafterProbe';folder.mkdir(parents=True)
    (work/'evidence').mkdir()
    (folder/'fixtures.json').write_text(json.dumps(fixtures))
    (folder/'restart-encodings.json').write_text(json.dumps(encodings))
    return seed,restart


class IndependentRawContract(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory();self.addCleanup(self.temp.cleanup)
        self.work = Path(self.temp.name);self.seed,self.restart = raw_evidence(self.work)
    def row(self, case):
        return next(row['observation'] for row in self.seed['cases'] if row['name']=='enhanced/'+case)
    def rejected(self):
        with self.assertRaises(RuntimeError):p.verify_native_receipts(self.work,self.seed,'fixed',addon_version='26.2.27')
    def test_complete_native_contract(self):
        result=p.verify_native_receipts(self.work,self.seed,'fixed',addon_version='26.2.27')
        self.assertTrue(result['native_operation_oracle_parity'])
        self.assertEqual(result,p.verify_native_receipts(self.work,self.seed,'fixed',write_derived=False,addon_version='26.2.27'))
    def test_independent_baseline(self):
        with tempfile.TemporaryDirectory() as work:
            seed,_=raw_evidence(Path(work),'baseline')
            result=p.verify_native_receipts(Path(work),seed,'baseline')
            self.assertEqual(len(result['baseline_underconsumption_observations']),27)
    def test_mixed_amount_forged_in_helper_and_actual(self):
        step=self.row('mixed-exact')['steps'][0]
        step['expected_input']=[1,0]+[0]*7;step['actual_input']=[1,0]+[0]*7;self.rejected()
    def test_second_single_attempt_cannot_rearm_itself(self):
        self.row('one-refill-blocked')['steps'][1]['actual_ready']='true';self.rejected()
    def test_empty_grid_must_rearm_without_charge(self):
        self.row('one-empty-rearm')['steps'][2]['actual_ready']='false';self.rejected()
    def test_wrong_refill_action(self):
        self.row('one-empty-rearm')['steps'][2]['action']='keep';self.rejected()
    def test_callback_count_is_recipe_quantity(self):
        self.row('virtual-two-exact')['steps'][0]['actual_callbacks'][0]['amount']=1;self.rejected()
    def test_callback_order_is_preserved(self):
        self.row('virtual-mixed-excess')['steps'][0]['actual_callbacks'].reverse();self.rejected()
    def test_callback_owner_boolean_is_strict(self):
        self.row('virtual-two-exact')['steps'][0]['actual_callbacks'][0]['owner_thread']=1;self.rejected()
    def test_ordinary_case_has_no_virtual_callback(self):
        self.row('two-exact')['steps'][0]['actual_callbacks']=[{'amount':2}];self.rejected()
    def test_same_wrong_typed_sentinel_in_helper_and_actual_is_rejected(self):
        step=self.row('two-exact')['steps'][0]
        step['menu_after'][65]=item(37,owner_tag=3,material='diamond')
        step['menu_expected'][65]=step['menu_after'][65];self.rejected()
    def test_wrong_provider_recipe_is_rejected(self):
        self.row('mixed-exact')['machine_id']='AUTO_ARMOR_FORGE';self.rejected()
    def test_missing_step_is_rejected(self):
        self.row('two-repeated')['steps'].pop();self.rejected()
    def test_derived_observer_is_read_only_and_strict(self):
        p.verify_native_receipts(self.work,self.seed,'fixed',addon_version='26.2.27')
        (self.work/'evidence/typed-native-operation-comparisons.json').write_text('[]\n')
        with self.assertRaises(RuntimeError):p.verify_native_receipts(self.work,self.seed,'fixed',write_derived=False,addon_version='26.2.27')

class EndingLogGate(unittest.TestCase):
    def test_known_owner_task_and_storage_failures_block(self):
        failures = [
            '[ERROR]: [ca.spottedleaf.moonrise.common.util.TickThread] Thread failed main thread check: Accessing poi chunk off-main',
            '[ERROR]: Error executing task on Server',
            '[ERROR]: Failed to save chunk [4, 8]',
            '[ERROR]: Could not flush world probe-world',
            '[ERROR]: Exception while writing database block-storage',
            '[ERROR]: Timed out waiting for chunk I/O to halt',
        ]
        with tempfile.TemporaryDirectory() as folder:
            log=Path(folder)/'ending.log'
            for line in failures:
                with self.subTest(line=line):
                    log.write_text('[INFO]: FLUFFY_AUTOCRAFTER_PHASE read true\n'+line+'\n')
                    self.assertTrue(p.inspect_log(log)['plugin_failures'])
    def test_known_host_network_diagnostic_remains_separate(self):
        with tempfile.TemporaryDirectory() as folder:
            log=Path(folder)/'ending.log';log.write_text('[ERROR]: Failed to request yggdrasil public key\n')
            result=p.inspect_log(log);self.assertEqual(result['plugin_failures'],[])
            self.assertTrue(result['other_diagnostics'])
    def test_normal_exit_retains_error_after_stop(self):
        with tempfile.TemporaryDirectory() as folder:
            work=Path(folder);(work/'evidence').mkdir();config=work/'plugins/bStats/config.yml'
            config.parent.mkdir(parents=True);config.write_text('enabled: false\n')
            class Child:
                pid=501
                def __init__(self,*args,**kwargs):
                    self.output=kwargs['stdout'];self.output.write('Done (1s)!\n');self.output.flush()
                    self.stopped=False;self.stdin=self
                def poll(self):return 0 if self.stopped else None
                def write(self,value):
                    if value=='stop\n':
                        self.output.write('[ERROR]: Error executing task on Server\n');self.output.flush();self.stopped=True
                def flush(self):pass
                def close(self):pass
                def wait(self,timeout):return 0
                def terminate(self):self.stopped=True
                def kill(self):self.stopped=True
            with patch.object(p.subprocess,'Popen',Child):
                phase=p.server_cycle(work,Path('/test/java'),'late',None,2)
            self.assertEqual(phase['exit_code'],0)
            self.assertIn('Error executing task on Server',(work/'evidence/late.log').read_text())
            self.assertEqual(phase['log_sha256'],p.digest(work/'evidence/late.log'))
            self.assertFalse(p.validate_reports(*reports('fixed'),'fixed',phase['log_checks']['plugin_failures'],addon_version='26.2.27')['accepted'])


class EmbeddedCoreSource(unittest.TestCase):
    def check(self,properties,source='a'*40):
        with tempfile.TemporaryDirectory() as folder:
            jar=Path(folder)/'core.jar'
            with zipfile.ZipFile(jar,'w') as archive:
                archive.writestr('git.properties',properties)
                archive.writestr('plugin.yml','name: Slimefun\nversion: 4.1.83\n')
            return p.core_identity(jar,source)
    def test_exact_embedded_source(self):
        source='a'*40
        self.assertEqual(self.check(f'git.commit.id={source}\ngit.source.commit={source}\ngit.build.version=4.1.83\n')['source_commit'],source)
    def test_declared_source_is_not_trusted(self):
        with self.assertRaises(RuntimeError):self.check('git.commit.id='+'b'*40+'\ngit.source.commit='+'b'*40+'\ngit.build.version=4.1.83\n')
    def test_duplicate_source_is_rejected(self):
        source='a'*40
        with self.assertRaises(RuntimeError):self.check(f'git.commit.id={source}\ngit.source.commit={source}\ngit.source.commit={source}\ngit.build.version=4.1.83\n')


if __name__ == '__main__': unittest.main()
