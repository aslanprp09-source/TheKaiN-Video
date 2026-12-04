from copy import deepcopy
import json
from pathlib import Path
import tempfile
import unittest
from rewrite.experiments.android_native.source_failure_diagnostics import (
    LEGACY_STAGES, PREPARATION_STAGES, RESOURCE_DETAIL_STAGES, STAGES, correlate, rows,
)


class SourceFailureDiagnosticsTest(unittest.TestCase):
    def fixture(self):
        source = dict(id='a'*36, source_commit='e'*40, worker_pid=123, worker_uid=99001, error=2, python_calls=0,
            secret_url='https://example.invalid/?token=fixture-secret', network=dict(failure=2,requests=0,
            ready_notification_seen=True, configure_returned=True, ready_published=True, terminated=True, url='fixture-secret'))
        runtime = dict(id=source['id'], worker_pid=123, worker_uid=99001, python_entered=True, error=2,
            source_timeline=dict(limit=len(STAGES), diagnostic_only=True, grants_death_proof=False, events=[
                dict(phase='SUBMITTED',elapsed_ms=100,wall_ms=1000),dict(phase='PYTHON_ENTERED',elapsed_ms=120,wall_ms=1020),
                dict(phase='RETIRING',elapsed_ms=30100,wall_ms=31000),dict(phase='COMPLETED',elapsed_ms=30200,wall_ms=31100)]))
        return source, runtime

    def test_exact_operation_correlation_is_bounded_diagnostic_only_and_never_leaks_urls(self):
        source, runtime = self.fixture()
        out = correlate([source],[runtime],'e'*40)
        self.assertTrue(out[0]['python_entered']);self.assertEqual(out[0]['python_calls_result'],0)
        self.assertFalse(out[0]['grants_acceptance']);self.assertTrue(out[0]['diagnostic_only'])
        self.assertNotIn('fixture-secret',json.dumps(out));self.assertNotIn('https:',json.dumps(out))
        with self.assertRaises(ValueError):correlate([], [runtime], 'e'*40)
        for bad in ('commit','worker','missing','duplicate','scalar','unbounded','fake_proof','unknown_phase','duplicate_phase','timestamp','network_category'):
            s,r=deepcopy(source),deepcopy(runtime);rr=[r]
            if bad=='commit':s['source_commit']='d'*40
            elif bad=='worker':r['worker_pid']=124
            elif bad=='missing':rr=[]
            elif bad=='duplicate':rr.append(deepcopy(r))
            elif bad=='scalar':r['error']='fixture-secret'
            elif bad=='unbounded':r['source_timeline']['events']*=4
            elif bad=='fake_proof':r['source_timeline']['grants_death_proof']=True
            elif bad=='unknown_phase':r['source_timeline']['events'][0]['phase']='fixture-secret'
            elif bad=='duplicate_phase':r['source_timeline']['events'].append(deepcopy(r['source_timeline']['events'][0]))
            elif bad=='timestamp':r['source_timeline']['events'][0]['elapsed_ms']=True
            elif bad=='network_category':s['network']['handshake_phase']='https://example.invalid/?token=fixture-secret'
            with self.subTest(bad=bad),self.assertRaises(ValueError):correlate([s],rr,'e'*40)
        with tempfile.TemporaryDirectory() as folder:
            path=Path(folder)/'journal';path.write_text(json.dumps(source)+'\n')
            self.assertEqual(rows(path,4096),[source])
            path.write_bytes(b' '*4097)
            with self.assertRaises(ValueError):rows(path,4096)

    def test_preparation_stages_are_whitelisted_without_reinterpreting_historical_reports(self):
        source, runtime = self.fixture()
        timeline = runtime['source_timeline']
        historical_events = deepcopy(timeline['events'])
        timeline['limit'] = len(LEGACY_STAGES)
        self.assertEqual(correlate([source], [runtime], 'e'*40)[0]['source_timeline'], historical_events)

        preparation = [dict(phase=phase, elapsed_ms=110+i, wall_ms=1010+i)
                       for i, phase in enumerate(PREPARATION_STAGES)]
        timeline['events'][1:1] = preparation
        with self.assertRaisesRegex(ValueError, 'TIMELINE_EVENT'):
            correlate([source], [runtime], 'e'*40)
        for limit in (len(RESOURCE_DETAIL_STAGES), len(STAGES)):
            with self.subTest(limit=limit):
                timeline['limit'] = limit
                result = correlate([source], [runtime], 'e'*40)[0]
                self.assertEqual(result['source_timeline'][1:1+len(preparation)], preparation)
                self.assertFalse(result['grants_acceptance'])

    def test_preparation_cpu_samples_are_optional_and_whitelisted(self):
        source, runtime = self.fixture()
        timeline = runtime['source_timeline']
        for final_phase in ('RESOURCES_READY', 'PREPARATION_INTERRUPTED'):
            with self.subTest(final_phase=final_phase):
                phases = ('SUBMITTED', 'PREPARATION_STARTED', 'GUARD_READY', 'RESOURCE_INVENTORY_READ',
                          'RESOURCE_ZIP_ENTRIES_WRITTEN', 'RESOURCE_ZIP_FINALIZED',
                          'RESOURCE_ZIP_DIGEST_READY', final_phase, 'RETIRING', 'COMPLETED')
                samples = (None, 0, 2, None, 2, 5, 7, 9, None, None)
                events = []
                for index, (phase, cpu_ms) in enumerate(zip(phases, samples)):
                    event = dict(phase=phase, elapsed_ms=100+index*10, wall_ms=1000+index*10)
                    if cpu_ms is not None:
                        event['preparation_cpu_ms'] = cpu_ms
                    events.append(event)
                timeline['events'] = [dict(event, secret='fixture-secret') for event in events]
                result, = correlate([source], [runtime], 'e'*40)
                self.assertEqual(result['source_timeline'], events)
                self.assertFalse(result['grants_acceptance'])
                self.assertNotIn('fixture-secret', json.dumps(result))

    def test_invalid_preparation_cpu_samples_are_rejected(self):
        source, runtime = self.fixture()
        timeline = runtime['source_timeline']
        timeline['events'][1:1] = [
            dict(phase='PREPARATION_STARTED', elapsed_ms=110, wall_ms=1010, preparation_cpu_ms=0),
            dict(phase='RESOURCES_READY', elapsed_ms=115, wall_ms=1015, preparation_cpu_ms=2),
        ]
        for bad_sample in (-1, True, 1.5, '2', None, 1 << 63):
            with self.subTest(sample=bad_sample), self.assertRaisesRegex(ValueError, 'TIMELINE_PREPARATION_CPU'):
                invalid = deepcopy(runtime)
                invalid['source_timeline']['events'][2]['preparation_cpu_ms'] = bad_sample
                correlate([source], [invalid], 'e'*40)

        for index, phase, cpu_ms in ((1, 'PREPARATION_STARTED', 1), (2, 'NETWORK_CLIENT_CREATED', 2),
                                     (0, 'SUBMITTED', 0)):
            with self.subTest(phase=phase), self.assertRaisesRegex(ValueError, 'TIMELINE_PREPARATION_CPU'):
                invalid = deepcopy(runtime)
                invalid['source_timeline']['events'][index].update(phase=phase, preparation_cpu_ms=cpu_ms)
                correlate([source], [invalid], 'e'*40)

        for limit in (len(LEGACY_STAGES), len(RESOURCE_DETAIL_STAGES)):
            with self.subTest(old_limit=limit), self.assertRaisesRegex(ValueError, 'TIMELINE_PREPARATION_CPU'):
                invalid = deepcopy(runtime)
                invalid['source_timeline']['limit'] = limit
                correlate([source], [invalid], 'e'*40)

        timeline['events'].insert(2, dict(phase='GUARD_READY', elapsed_ms=112, wall_ms=1012, preparation_cpu_ms=3))
        with self.assertRaisesRegex(ValueError, 'TIMELINE_PREPARATION_CPU'):
            correlate([source], [runtime], 'e'*40)

    def test_interrupted_preparation_cannot_also_have_ready_resources(self):
        source, runtime = self.fixture()
        timeline = runtime['source_timeline']
        timeline['events'][1:1] = [
            dict(phase='PREPARATION_INTERRUPTED', elapsed_ms=110, wall_ms=1010),
            dict(phase='RESOURCES_READY', elapsed_ms=115, wall_ms=1015),
        ]
        with self.assertRaisesRegex(ValueError, 'TIMELINE_EVENT'):
            correlate([source], [runtime], 'e'*40)
        timeline['events'].pop(2)
        timeline['limit'] = len(RESOURCE_DETAIL_STAGES)
        with self.assertRaisesRegex(ValueError, 'TIMELINE_EVENT'):
            correlate([source], [runtime], 'e'*40)

    def test_exact_operation_selection_can_find_an_older_row_and_rejects_ambiguity(self):
        source, runtime = self.fixture()
        other_sources = [dict(source, id=f'{index:036x}') for index in range(7)]
        result, = correlate([source, *other_sources], [runtime], 'e'*40, operation_id=source['id'])
        self.assertEqual(result['id'], source['id'])
        with self.assertRaisesRegex(ValueError, 'SOURCE_OPERATION_IDENTITY'):
            correlate(other_sources, [runtime], 'e'*40, operation_id=source['id'])
        with self.assertRaisesRegex(ValueError, 'SOURCE_OPERATION_IDENTITY'):
            correlate([source, *other_sources, deepcopy(source)], [runtime], 'e'*40, operation_id=source['id'])
