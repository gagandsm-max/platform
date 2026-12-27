"""Adversarial fixture controls; none is a parent POC case."""
import copy
import json
import unittest
import wave0_reports as r


class Reports(unittest.TestCase):
    def test_five_snm_cases_and_exact_arithmetic(self):
        rows = []
        for name, delta in [('zero', 0), ('negative', -1000000000),
                            ('below_one_second', 999000000), ('duplicate_timestamp', 0),
                            ('normal_30_seconds', 30000000000)]:
            rows.append({'case': name, 'delta_ns': delta, 'previous': 1000,
                         'current': 1000 if name == 'duplicate_timestamp' else 31000,
                         'rate': 1000 if name == 'normal_30_seconds' else None,
                         'quality': 'VALID' if name == 'normal_30_seconds' else 'INVALID_INTERVAL',
                         'reason': '' if name == 'normal_30_seconds' else 'non-positive or subsecond'})
        self.assertEqual(r.snm14(rows)['cases'], 5)
        for field, value in [('rate', 0), ('reason', ''), ('quality', 'VALID')]:
            bad = copy.deepcopy(rows)
            bad[0][field] = value
            with self.subTest(field=field), self.assertRaises(r.Invalid):
                r.snm14(bad)
        for bad in [rows[:-1], rows + rows[:1], [*rows[:-1], dict(rows[-1], rate=999)]]:
            with self.assertRaises(r.Invalid):
                r.snm14(bad)

    def test_trivy_redacts_all_secret_content(self):
        raw = {'SchemaVersion': 2, 'ArtifactName': '/src', 'ArtifactType': 'filesystem',
               'Results': [{'Target': '/src/example.txt', 'Class': 'secret',
                            'Secrets': [{'RuleID': 'github-pat', 'StartLine': 3, 'EndLine': 3,
                                         'Match': 'synthetic-sensitive-value', 'Code': {'Lines': ['do not export']}}]}]}
        clean = r.redact_trivy(raw)
        public = json.dumps(clean)
        self.assertNotIn('synthetic-sensitive-value', public)
        self.assertNotIn('do not export', public)
        self.assertEqual(clean['unadjudicated_findings'], 1)
        self.assertFalse(clean['clean'])
        for malformed in [{}, {'Results': []}, dict(raw, Results=None)]:
            with self.assertRaises(r.Invalid):
                r.redact_trivy(malformed)

    def test_trivy_clean_report_requires_schema(self):
        self.assertTrue(r.redact_trivy({'SchemaVersion': 2, 'ArtifactType': 'filesystem', 'Results': []})['clean'])

    def test_go_reports_must_finish_every_package(self):
        events = [{'Action': 'start', 'Package': 'p'}, {'Action': 'run', 'Package': 'p', 'Test': 'T'},
                  {'Action': 'pass', 'Package': 'p', 'Test': 'T'}, {'Action': 'pass', 'Package': 'p'}]
        self.assertEqual(r.go_counts(events)['executed'], 1)
        for bad in [[], events[:-1], events + [{'Action': 'skip', 'Package': 'p', 'Test': 'S'}],
                    events + [{'Action': 'fail', 'Package': 'p'}]]:
            with self.assertRaises(r.Invalid):
                r.go_counts(bad)

    def test_package_without_tests_is_not_a_disabled_test(self):
        events = [{'Action': 'start', 'Package': 'p'},
                  {'Action': 'run', 'Package': 'p', 'Test': 'T'},
                  {'Action': 'pass', 'Package': 'p', 'Test': 'T'},
                  {'Action': 'pass', 'Package': 'p'},
                  {'Action': 'start', 'Package': 'empty'},
                  {'Action': 'output', 'Package': 'empty', 'Output': '? empty [no test files]\\n'},
                  {'Action': 'skip', 'Package': 'empty'}]
        self.assertEqual(r.go_counts(events)['non_test_packages'], 1)
        with self.assertRaises(r.Invalid):
            r.go_counts([x for x in events if x.get('Action') != 'output'])

    def test_surefire_totals_come_from_testcases(self):
        xml = b'<testsuite tests="1" failures="0" errors="0" skipped="0"><testcase classname="C" name="t"/></testsuite>'
        self.assertEqual(r.java_counts([xml])['executed'], 1)
        for bad in [[], [xml.replace(b'tests="1"', b'tests="1558"')],
                    [xml.replace(b'/></testsuite>', b'><skipped/></testcase></testsuite>')], [xml, xml]]:
            with self.assertRaises(r.Invalid):
                r.java_counts(bad)

    def test_ui_summary_is_not_success_without_full_tap(self):
        tap = 'TAP version 13\nok 1 - real case\n1..1\n# tests 1\n# pass 1\n# fail 0\n# cancelled 0\n# skipped 0\n# todo 0\n'
        self.assertEqual(r.ui_counts(tap)['executed'], 1)
        for bad in ['', tap.replace('ok 1', 'not ok 1'), tap.replace('# skipped 0', '# skipped 1'), '# tests 440\n# pass 440']:
            with self.assertRaises(r.Invalid):
                r.ui_counts(bad)

    def test_test_change_detection_fails_closed(self):
        for diff in ['diff --git a/core/src/test/A.java b/core/src/test/A.java\n-assertTrue(x);',
                     'diff --git a/ui/tests/a.mjs b/ui/tests/a.mjs\n+test.skip("x",()=>{});',
                     'diff --git a/tests/run-unit-tests.sh b/tests/run-unit-tests.sh\n-go test ./...\n+go test -run Safe ./...']:
            self.assertTrue(r.test_changes(diff)['review_required'])
        self.assertFalse(r.test_changes('diff --git a/core/src/main/A.java b/core/src/main/A.java\n+x')['review_required'])

    def test_baseline_is_not_invented(self):
        good = {'java': 1558, 'sensor_go': 4, 'agent_go': 2, 'pipeline_go': 1, 'ui': 440}
        self.assertEqual(r.regression(good, {k: {'executed': v, 'skipped': 0} for k, v in good.items()})['executed'], 2005)
        for key in good:
            bad = dict(good)
            bad[key] = 0
            with self.subTest(key=key), self.assertRaises(r.Invalid):
                r.regression(bad, {})
        with self.assertRaises(r.Invalid):
            r.regression(good, {k: {'executed': v - 1, 'skipped': 0} for k, v in good.items()})


class Controller(unittest.TestCase):
    def test_no_live_stage_or_case_override(self):
        import wave0
        from unittest.mock import patch
        for args in [['--live'], ['POC-GRD-02'], ['--stage', 'VERIFY']]:
            with self.subTest(args=args), patch('sys.argv', ['wave0.py', *args]), patch.object(wave0, 'CanonicalLock') as lock:
                with self.assertRaises(SystemExit):
                    wave0.main()
                lock.assert_not_called()

    def test_containers_are_fixed_pinned_socket_free(self):
        import wave0
        command = wave0.tool(wave0.TRIVY, [])
        self.assertIn('--pull=never', command)
        self.assertIn('--network=none', command)
        self.assertIn('--read-only', command)
        self.assertNotIn('docker.sock', ' '.join(command))
        self.assertRegex(command[-1], r'@sha256:[0-9a-f]{64}$')

    def test_candidate_export_preserves_tracked_symlinks(self):
        import tempfile
        from pathlib import Path
        from types import SimpleNamespace
        import wave0
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp)
            source=root/'source'
            source.mkdir()
            (source/'target').write_text('public synthetic fixture')
            (source/'alias').symlink_to('target')
            run=SimpleNamespace(output=root/'output', binding=SimpleNamespace(product_root=source))
            run.output.mkdir()
            copied=wave0.candidate_copy(run)
            self.assertTrue((copied/'alias').is_symlink())
            self.assertEqual((copied/'alias').readlink(), Path('target'))

    def test_native_proc_context_is_explicit_and_bounded(self):
        import wave0
        command=wave0.tool(wave0.GOLANG, [], network='bridge')
        self.assertIn('--network=bridge', command)
        self.assertNotIn('--privileged',command)
        self.assertFalse(any(x in ('-p','--publish','--network=host') for x in command))
        with self.assertRaises(r.Invalid):
            wave0.tool(wave0.GOLANG, [], network='host')

    def test_primary_receipt_hashes_actual_controller_stdout(self):
        import contextlib
        import hashlib
        import io
        import tempfile
        from pathlib import Path
        from types import SimpleNamespace
        import wave0
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp)
            meta={'candidate_commit':'a'*40,'candidate_tree':'b'*40,
                  'harness_commit':'c'*40,'harness_tree':'d'*40}
            binding=SimpleNamespace(verify=lambda:meta, product_root=root/'p',harness_root=root/'h')
            run=wave0.Run(binding,root/'evidence','POC-SNM-14')
            output=io.StringIO()
            with contextlib.redirect_stdout(output):
                self.assertEqual(2,run.finish({'fixture_only':True},2,'BLOCKED'))
            receipt=json.loads((root/'evidence/receipt.json').read_text())
            self.assertEqual(hashlib.sha256(output.getvalue().encode()).hexdigest(),receipt['output_sha256'])
            self.assertEqual(output.getvalue(),(root/'evidence/stdout.txt').read_text())
            self.assertEqual('NOT_RUN',receipt['parent_case_outcome'])
            import sys
            self.assertEqual(sys.orig_argv,receipt['command'])
            self.assertNotEqual('POC-SNM-14',receipt['test_or_job_id'])
            self.assertEqual('POC-SNM-14',receipt['parent_test_or_job_id'])

    def test_zero_child_execution_cannot_claim_component_pass(self):
        import contextlib
        import io
        import tempfile
        from pathlib import Path
        from types import SimpleNamespace
        import wave0
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp)
            meta={'candidate_commit':'a'*40,'candidate_tree':'b'*40,
                  'harness_commit':'c'*40,'harness_tree':'d'*40}
            binding=SimpleNamespace(verify=lambda:meta, product_root=root/'p',harness_root=root/'h')
            run=wave0.Run(binding,root/'evidence','POC-SNM-14')
            with contextlib.redirect_stdout(io.StringIO()), self.assertRaises(r.Invalid):
                run.finish({'fixture_only':True},0,'PASS')

    def test_marker_strings_never_approve_test_changes(self):
        diff = 'diff --git a/core/src/test/X.java b/core/src/test/X.java\n-assertTrue(x);\n+// approved TEST_CHANGE PASS'
        self.assertTrue(r.test_changes(diff)['review_required'])


if __name__ == '__main__':
    unittest.main()
