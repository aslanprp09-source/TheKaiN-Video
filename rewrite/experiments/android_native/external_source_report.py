"""Exact-MDN acceptance in addition to the existing 99 native device tests."""
import argparse
import json
from pathlib import Path
import re

from rewrite.experiments.android_native.bridge_report import process, raw, read, runtime


BASE = 'https://mdn.github.io/learning-area/html/multimedia-and-embedding/video-and-audio-content/'
PAGE = BASE + 'multiple-video-formats.html'
MEDIA = BASE + 'rabbit320.mp4'
SIZE = 834563
SHA256 = 'd0502ba7824940e90424847cd6094c858bab778703e382a0fbb71db533e4ad30'


def inspect(ui, grant, source, api, pages):
    assert re.fullmatch('[0-9a-f]{40}', source)
    assert (api, pages) in ((26, 4096), (29, 4096), (35, 4096), (36, 16384))
    for row in (ui, grant):
        assert row['source_commit'] == source and row['api'] == api and row['pages'] == pages
        assert row['production_ready'] is False
    assert grant['analysis_refusals'] == 4 and grant['transfer_refusals'] == 8
    assert grant['recovery_pin_refusals'] == 3
    assert grant['no_fallback'] is True and grant['no_broker_or_staging'] is True

    assert ui['page_url'] == PAGE and ui['selected_url'] == MEDIA
    assert ui['backend'] == 'ISOLATED_EXTERNAL' and ui['mime'] == 'video/mp4'
    assert all(ui[key] is True for key in ('actual_main_ui', 'only_approved_format_visible', 'unknown_analysis_metadata',
                                          'all_tracks_sampled', 'playback_after_recreate', 'durable_history', 'open_action'))
    assert (ui['verified_bytes'], ui['sha256'], ui['width'], ui['height']) == (SIZE, SHA256, 320, 240)
    assert (ui['video_codec'], ui['audio_codec']) == ('video/avc', 'audio/mp4a-latm')
    assert ui['publication'] == ('app_download_file_provider' if api == 26 else 'mediastore_downloads')

    analysis = ui['runtime']
    runtime(analysis, source)
    assert analysis['python_entered'] is True and analysis['python_calls'] == 1
    assert analysis['error'] == 0 and analysis['formats'] == 1
    assert analysis['machine'] == 'x86_64' and analysis['pages'] == pages
    network = analysis['network']
    assert network['failure'] == 0 and network['requests'] == 1 and network['transfer_only'] is False
    assert network['exact_public_url'] is True

    transfer = ui['transfer']
    process(transfer, source)
    assert transfer['source_commit'] == source
    assert transfer['transfer_only'] is True and transfer['transfer_receipt'] is True
    assert transfer['verified_media'] is False and transfer['failure'] == 0
    assert transfer['exact_public_url'] is True
    assert transfer['requests'] == 1 and transfer['payload_bytes'] == SIZE
    assert transfer['id'] != network['id'] and transfer['instance'] != network['instance']
    assert (transfer['pid'], transfer['start_ticks']) != (network['pid'], network['start_ticks'])
    return dict(external_mdn_main_pipeline='PASS', source_commit=source, api=api, pages=pages,
                additional_tests=2, original_99='SEPARATE_MANDATORY_GATES', verified_bytes=SIZE, sha256=SHA256,
                physical_arm64='NOT_RUN', mux='NOT_IMPLEMENTED', youtube='NOT_IMPLEMENTED',
                production_ready=False, automatic_publication=False)


def verify_journal(path, proof):
    with path.open('rb') as stream:
        data = stream.read(256 * 1024 + 1)
    assert 0 < len(data) <= 256 * 1024
    rows = (json.loads(line) for line in data.splitlines() if line.strip())
    matches = [row for row in rows if row['id'] == proof['id']]
    assert matches == [proof]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--evidence', type=Path, required=True)
    parser.add_argument('--source', required=True)
    parser.add_argument('--api', type=int, required=True)
    parser.add_argument('--pages', type=int, required=True)
    args = parser.parse_args()
    raw(args.evidence, 'instrumentation.txt', 2)
    for name in ('ready.png', 'history.png'):
        with (args.evidence / name).open('rb') as picture:
            data = picture.read(5 * 1024 * 1024 + 1)
        assert 1024 < len(data) <= 5 * 1024 * 1024 and data.startswith(b'\x89PNG\r\n\x1a\n')
    ui = read(args.evidence / 'ui.json')
    result = inspect(ui, read(args.evidence / 'grant.json'), args.source, args.api, args.pages)
    verify_journal(args.evidence / 'source-journal.jsonl', ui['runtime'])
    verify_journal(args.evidence / 'transfer-journal.jsonl', ui['transfer'])
    (args.evidence / 'external-source-summary.json').write_text(json.dumps(result, indent=2) + '\n')
    print('::notice::' + json.dumps(result))


if __name__ == '__main__':
    main()
