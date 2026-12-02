#!/usr/bin/env python3
import argparse
import importlib.util
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

SCRIPT = Path(__file__).parents[1] / 'scripts' / 'continuity.py'
spec = importlib.util.spec_from_file_location('continuity', SCRIPT)
c = importlib.util.module_from_spec(spec)
spec.loader.exec_module(c)
SID = '11111111-1111-4111-8111-111111111111'
NEW = '22222222-2222-4222-8222-222222222222'


def args(**kwargs):
    return argparse.Namespace(**kwargs)


def messages(n=4):
    return [{'message_id': f'm{i}', 'role': 'assistant' if i else 'user',
             'text': '目标测试 ' + str(i), 'tool_calls': [{'name': 'file_read', 'input': {'path': '/test'}}] if i else [],
             'tool_results': []} for i in range(n)]


class Tests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.old_root, c.ROOT = c.ROOT, Path(self.tmp.name) / 'data'
        self.addCleanup(lambda: setattr(c, 'ROOT', self.old_root))
        self.coverage = {'complete': True, 'warnings': [], 'total_reported': 4}
        self.fixture = messages()

    def make_bundle(self, structured=True):
        text = '\n'.join('## ' + x + '\n已核实测试。' for x in c.REQUIRED)
        summary = Path(self.tmp.name) / 'summary.md'
        summary.write_text(text)
        with patch.object(c, 'read_messages', return_value=(self.fixture, self.coverage)):
            return c.cmd_prepare(args(session=SID, summary=str(summary) if structured else None))['bundle']

    def test_config_is_90(self):
        self.assertEqual(c.config()['step_threshold'], 90)

    def test_parallel_batch_counts_once(self):
        m = messages(2)
        m[1]['tool_calls'] *= 4
        self.assertEqual(c.steps(m), 1)

    def test_results_do_not_count(self):
        self.assertEqual(c.steps([{'role': 'user', 'tool_results': [1]}, {'role': 'assistant', 'text': 'answer'}]), 0)

    def test_enroll_idempotent(self):
        with patch.object(c, 'read_messages', return_value=(self.fixture, self.coverage)):
            self.assertEqual(c.cmd_enroll(args(session=SID))['steps_since_enrollment'], 0)
            self.fixture += messages(2)[1:]
            self.fixture[-1]['message_id'] = 'next'
            self.assertEqual(c.cmd_enroll(args(session=SID))['steps_since_enrollment'], 1)

    def test_89_not_due_90_due(self):
        for n in (89, 90):
            m = messages(n + 1)
            state = {'sessions': {SID: {'baseline_message_id': 'm0'}}}
            st = c.stats(SID, m, self.coverage, state)
            self.assertEqual(st['due'], n == 90)

    def test_missing_baseline_fails_closed(self):
        st = c.stats(SID, self.fixture, self.coverage, {'sessions': {SID: {'baseline_message_id': 'lost'}}})
        self.assertFalse(st['count_reliable'])
        self.assertFalse(st['due'])

    def test_incomplete_does_not_trigger(self):
        st = c.stats(SID, messages(100), {'complete': False}, {'sessions': {SID: {'baseline_message_id': 'm0'}}})
        self.assertFalse(st['due'])

    def test_prepare_verify_restore_search(self):
        p = self.make_bundle()
        self.assertEqual(c.cmd_verify(args(bundle=p))['message_count'], 4)
        self.assertEqual(c.cmd_restore(args(bundle=p, message='m0'))['message']['text'], '目标测试 0')
        self.assertIn('目标测试', ' '.join(x['snippet'] for x in c.cmd_search(args(bundle=p, query='目标测试'))['matches']))

    def test_checksum_tamper_blocked(self):
        p = self.make_bundle()
        (Path(p) / 'summary.md').write_text('tampered')
        with self.assertRaises(RuntimeError):
            c.cmd_verify(args(bundle=p))

    def test_path_escape_blocked(self):
        with self.assertRaises(ValueError):
            c.safe_bundle('/tmp/not-owned')

    def test_redaction(self):
        self.assertNotIn('abcdefghijklmnop', c.redact('Bearer abcdefghijklmnop'))
        self.assertNotIn('abcdefghijklmnop', c.redact('api_key=abcdefghijklmnop'))

    def test_snapshot_permissions(self):
        p = Path(self.make_bundle())
        self.assertEqual(p.stat().st_mode & 0o777, 0o700)
        self.assertEqual((p / 'history.jsonl.gz').stat().st_mode & 0o777, 0o600)

    def test_unreviewed_summary_cannot_dispatch(self):
        p = self.make_bundle(structured=False)
        with self.assertRaises(RuntimeError):
            c.cmd_dispatch(args(bundle=p, manual=True, dry_run=True, model='group:test'))

    def test_under_threshold_no_schedule(self):
        p = self.make_bundle()
        with patch.object(c, 'read_messages', return_value=(self.fixture, self.coverage)), patch.object(c, 'native') as run:
            r = c.cmd_dispatch(args(bundle=p, manual=False, dry_run=False, model='group:test'))
        self.assertFalse(r['scheduled'])
        run.assert_not_called()

    def test_dry_run_does_not_schedule(self):
        p = self.make_bundle()
        with patch.object(c, 'read_messages', return_value=(self.fixture, self.coverage)), patch.object(c, 'native') as run:
            r = c.cmd_dispatch(args(bundle=p, manual=True, dry_run=True, model='group:test'))
        self.assertTrue(r['dry_run'])
        run.assert_not_called()

    def test_nested_task_id_and_dedup(self):
        p = self.make_bundle()
        response = {'created': {'id': 'test-task', 'target': 'NEW_SESSION'}, 'deliveryTarget': {'target': 'new'}}
        with patch.object(c, 'read_messages', return_value=(self.fixture, self.coverage)), patch.object(c, 'native', return_value=response) as run:
            r = c.cmd_dispatch(args(bundle=p, manual=True, dry_run=False, model='group:test'))
            self.assertEqual(r['task_id'], 'test-task')
            r2 = c.cmd_dispatch(args(bundle=p, manual=True, dry_run=False, model='group:test'))
        self.assertEqual(r2['reason'], 'source_already_dispatched')
        self.assertEqual(run.call_count, 2)
        self.assertEqual(run.call_args_list[1].args[0][:3], ['minis-scheduled', 'enable', '--id'])

    def test_wrong_target_cancelled(self):
        p = self.make_bundle()
        response = {'created': {'id': 'test-task', 'target': 'APPEND_TO:x'}, 'deliveryTarget': {'target': 'follow-up'}}
        with patch.object(c, 'read_messages', return_value=(self.fixture, self.coverage)), patch.object(c, 'native', side_effect=[response, {'deleted': 'test-task'}]) as run:
            with self.assertRaises(RuntimeError):
                c.cmd_dispatch(args(bundle=p, manual=True, dry_run=False, model='group:test'))
        self.assertEqual(run.call_args_list[1].args[0], ['minis-scheduled', 'delete', '--id', 'test-task'])

    def test_resume_and_receipt(self):
        p = self.make_bundle()
        with patch.object(c, 'read_messages', return_value=(messages(1), self.coverage)):
            r = c.cmd_resume(args(bundle=p, session=NEW))
        self.assertTrue(r['resumed'])
        self.assertEqual(json.loads((Path(p) / 'receipt.json').read_text())['successor_session'], NEW)

    def test_resume_source_blocked(self):
        p = self.make_bundle()
        with self.assertRaises(ValueError):
            c.cmd_resume(args(bundle=p, session=SID))

    def test_summary_missing_headings_rejected(self):
        f = Path(self.tmp.name) / 'bad.md'
        f.write_text('## 目标\n不足')
        with patch.object(c, 'read_messages', return_value=(self.fixture, self.coverage)), self.assertRaises(ValueError):
            c.cmd_prepare(args(session=SID, summary=str(f)))


    def test_raw_offsets_advance_past_hidden_slot(self):
        raw = messages(205)
        def read(cmd):
            offset = int(cmd[cmd.index('--offset') + 1])
            limit = int(cmd[cmd.index('--limit') + 1])
            return {'data': {'total': 205, 'messages': [m for i, m in enumerate(raw[offset:offset + limit], offset) if i != 101]}}
        with patch.object(c, 'native', side_effect=read) as run:
            exported, cov = c.read_messages(SID, full=True)
        self.assertEqual([int(x.args[0][x.args[0].index('--offset') + 1]) for x in run.call_args_list], [0, 100, 200])
        self.assertEqual(len(exported), 204)
        self.assertEqual(exported[-1]['message_id'], 'm204')
        self.assertTrue(cov['complete'])
        self.assertEqual(cov['hidden_or_nonexported_slots'], 1)

    def test_export_freezes_initial_raw_boundary(self):
        calls = []
        def read(cmd):
            offset = int(cmd[cmd.index('--offset') + 1])
            limit = int(cmd[cmd.index('--limit') + 1])
            calls.append((offset, limit))
            return {'data': {'total': 105 if not offset else 110, 'messages': messages(110)[offset:offset + limit]}}
        with patch.object(c, 'native', side_effect=read):
            exported, cov = c.read_messages(SID)
        self.assertEqual(calls, [(0, 100), (100, 5)])
        self.assertEqual(len(exported), 105)
        self.assertEqual(cov['total_reported'], 105)

    def test_truncated_export_marked_incomplete(self):
        m = messages(1)
        m[0]['truncated'] = True
        with patch.object(c, 'native', return_value={'data': {'total': 1, 'messages': m}}):
            _, cov = c.read_messages(SID, full=True)
        self.assertFalse(cov['complete'])


if __name__ == '__main__':
    unittest.main(verbosity=2)
