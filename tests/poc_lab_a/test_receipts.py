import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from run_a import save
from finalize import finalize


class ReceiptClosureTest(unittest.TestCase):
    def fixture(self,root,custody=True,exit_code=0):
        cases=root/'cases';launcher=root/'launcher';launcher.mkdir()
        case={'id':'POC-SEC-05','passing_parameters':'synthetic harness fixture, not a product run'}
        row=save(cases,case,'DEV_TEST',('a'*40,'b'*40,False),['fixture-inner'],
                 '2026-12-14T00:00:00Z','2026-12-14T00:00:01Z','PASS',0,b'fixture output',b'',
                 custody_valid=custody)
        output=json.dumps({'results':[row]}).encode()
        command=['docker','run','--rm','pinned-synthetic-fixture-only']
        receipt={'command':command,'exit_code':exit_code,'output_sha256':hashlib.sha256(output).hexdigest(),
                 'source_unchanged':True,
                 'candidate_commit':'a'*40,'candidate_tree':'b'*40,'cwd':'/synthetic-fixture',
                 'started_utc':'2026-12-14T00:00:00Z','ended_utc':'2026-12-14T00:00:02Z'}
        for name,data in {'stdout.txt':output,'stderr.txt':b'',
                          'command.json':json.dumps(command).encode(),'receipt.json':json.dumps(receipt).encode()}.items():
            (launcher/name).write_bytes(data)
        return cases,launcher,Path(row['evidence'])

    def test_no_receipt_exists_before_actual_launcher_closure(self):
        with tempfile.TemporaryDirectory() as name:
            _,_,path=self.fixture(Path(name))
            self.assertFalse((path/'receipt.json').exists())
            self.assertEqual('NOT_FINALIZED',json.loads((path/'case-result.json').read_text())['receipt_status'])

    def test_positive_binds_actual_parent_command_exit_and_bytes(self):
        with tempfile.TemporaryDirectory() as name:
            cases,launcher,path=self.fixture(Path(name))
            self.assertEqual('PASS',finalize(launcher,cases)[0]['product_outcome'])
            receipt=json.loads((path/'receipt.json').read_text())
            self.assertEqual(0,receipt['exit_code'])
            self.assertEqual(hashlib.sha256((launcher/'stdout.txt').read_bytes()).hexdigest(),receipt['output_sha256'])
            self.assertFalse(receipt['independent'])

    def test_failed_custody_withholds_successful_assertions(self):
        with tempfile.TemporaryDirectory() as name:
            cases,launcher,_=self.fixture(Path(name),custody=False)
            self.assertEqual('BLOCKED',finalize(launcher,cases)[0]['product_outcome'])

    def test_failed_batch_withholds_individual_success(self):
        with tempfile.TemporaryDirectory() as name:
            cases,launcher,_=self.fixture(Path(name),exit_code=2)
            self.assertEqual('BLOCKED',finalize(launcher,cases)[0]['product_outcome'])

    def test_output_tamper_is_not_a_result(self):
        with tempfile.TemporaryDirectory() as name:
            cases,launcher,_=self.fixture(Path(name))
            (launcher/'stderr.txt').write_text('tampered')
            with self.assertRaises(ValueError):finalize(launcher,cases)

    def test_closed_receipts_are_not_overwritten(self):
        with tempfile.TemporaryDirectory() as name:
            cases,launcher,path=self.fixture(Path(name))
            finalize(launcher,cases)
            before=(path/'receipt.json').read_bytes()
            with self.assertRaises(ValueError):finalize(launcher,cases)
            self.assertEqual(before,(path/'receipt.json').read_bytes())


if __name__=='__main__':unittest.main(verbosity=2)
