from copy import deepcopy
import json
from pathlib import Path
import tempfile
import unittest

from rewrite.experiments.android_native import test_bridge_report
from rewrite.experiments.android_native.external_source_report import MEDIA, PAGE, SHA256, SIZE, inspect, verify_journal


class ExternalSourceIntakeTest(unittest.TestCase):
    def fixture(self):
        _, main, _, source = test_bridge_report.BridgeIntakeTest().fixture()
        analysis = deepcopy(main['public']['runtime'])
        analysis['python_entered'] = True
        analysis['network']['transfer_only'] = False
        analysis['network']['exact_public_url'] = True
        transfer = dict(analysis['network'], source_commit=source, id='1' * 36, instance='2' * 36,
                        pid=1234, transfer_only=True, transfer_receipt=True, verified_media=False, payload_bytes=SIZE)
        identity = dict(source_commit=source, api=36, pages=16384, production_ready=False)
        ui = dict(identity, runtime=analysis, transfer=transfer, page_url=PAGE, selected_url=MEDIA,
                  backend='ISOLATED_EXTERNAL', mime='video/mp4', verified_bytes=SIZE, sha256=SHA256,
                  width=320, height=240, video_codec='video/avc', audio_codec='audio/mp4a-latm',
                  publication='mediastore_downloads', actual_main_ui=True, only_approved_format_visible=True,
                  unknown_analysis_metadata=True, all_tracks_sampled=True, playback_after_recreate=True,
                  durable_history=True, open_action=True)
        grant = dict(identity, analysis_refusals=4, transfer_refusals=8, recovery_pin_refusals=3,
                     no_fallback=True, no_broker_or_staging=True)
        return ui, grant, source

    def test_independent_media_and_exact_grant_with_distinct_real_broker_evidence(self):
        ui, grant, source = self.fixture()
        self.assertEqual(inspect(ui, grant, source, 36, 16384)['additional_tests'], 2)
        changes = [
            ('ui', {'selected_url': MEDIA + '?alias=1'}), ('ui', {'backend': 'DIRECT'}),
            ('ui', {'sha256': '0' * 64}), ('ui', {'unknown_analysis_metadata': False}),
            ('ui', {'durable_history': False}), ('ui', {'publication': 'app_download_file_provider'}),
            ('grant', {'no_fallback': False}), ('grant', {'transfer_refusals': 7}),
            ('grant', {'recovery_pin_refusals': 2}), ('network', {'exact_public_url': False}),
            ('transfer', {'source_commit': 'a' * 40}), ('transfer', {'requests': 2}),
            ('transfer', {'id': ui['runtime']['id']}), ('transfer', {'verified_media': True}),
            ('transfer', {'kernel_process_gone': False}), ('transfer', {'payload_bytes': 0}),
            ('transfer', {'exact_public_url': False}),
        ]
        for group, change in changes:
            changed_ui, changed_grant = deepcopy(ui), deepcopy(grant)
            {'ui': changed_ui, 'transfer': changed_ui['transfer'], 'grant': changed_grant,
             'network': changed_ui['runtime']['network']}[group].update(change)
            with self.subTest(group=group, change=change), self.assertRaises(AssertionError):
                inspect(changed_ui, changed_grant, source, 36, 16384)

    def test_rejects_missing_changed_or_duplicate_journal_record(self):
        ui, _, _ = self.fixture()
        proof = ui['transfer']
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / 'transfer-journal.jsonl'
            path.write_text(json.dumps(proof) + '\n', encoding='utf-8')
            verify_journal(path, proof)
            for bad in ([dict(proof, id='wrong')], [dict(proof, requests=2)], [proof, proof]):
                path.write_text(''.join(json.dumps(row) + '\n' for row in bad), encoding='utf-8')
                with self.subTest(records=len(bad)), self.assertRaises(AssertionError):
                    verify_journal(path, proof)
