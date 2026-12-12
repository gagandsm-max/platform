import hashlib
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
# Immutable bytes obtained from accepted base b9ebf3939d451657bf5c1a23fd0927a4a7cfc46b.
LEGACY_DIGESTS = {'deploy/docker/clickhouse/migrations/V002__metric_numeric_replay_identity.sh': '57f620ca3affb1540d0eabb69846e7264368f955d4e393657dd59bcba4c19347', 'deploy/docker/clickhouse/migrations/V003__metric_counter_exact_uint64.sh': '1b6f47e99f1d3820eedcf9faae89751be8729fce36f6f44dff22855ead2b50f7', 'deploy/docker/clickhouse/migrations/V004__metric_labels_map.sh': '5d6a79a495624b5b7b0935114d7a9e473a1d78377667208b4b6918708d4dd5de', 'deploy/docker/clickhouse/migrations/V005__metric_numeric_unit.sh': '290267b51560cb8ac6a792a8da48085dffc808cfad294187c277d93253458726'}

class TypedProtocolEvidenceMigration(unittest.TestCase):
    def fixture(self, mode="clean", database="platform"):
        with tempfile.TemporaryDirectory() as directory:
            base = Path(directory)
            client = base / "clickhouse-client"
            client.write_text("""#!/usr/bin/python3
import json,os,sys
query=sys.argv[sys.argv.index('--query')+1]
with open(os.environ['FIXTURE_LOG'],'a') as output: output.write(json.dumps(query)+'\\n')
mode=os.environ['FIXTURE_MODE']
if query.startswith('SELECT count()'): print(9 if mode=='schema' else 10)
elif query.startswith('SELECT engine'): print('MergeTree' if mode=='engine' else 'ReplacingMergeTree')
elif query.startswith('SELECT sorting_key'): print('tenant_id' if mode=='identity' else 'tenant_id, entity_id, sensor_id, ts, sequence_id')
elif query.startswith('SELECT create_table_query'): print('SELECT payload_json' if mode=='view' else 'SELECT payload_json FROM icmp_observation_raw FINAL flow_evidence_raw FINAL syslog_event_raw FINAL')
""")
            client.chmod(0o700)
            log = base / "queries.jsonl"
            env = os.environ | {"PATH": str(base)+os.pathsep+os.environ['PATH'],"FIXTURE_MODE":mode,"FIXTURE_LOG":str(log),"CLICKHOUSE_DB":database}
            result = subprocess.run(['bash',str(ROOT/'deploy/docker/clickhouse/migrations/V006__typed_protocol_evidence.sh')],env=env,capture_output=True,text=True)
            queries = [json.loads(line) for line in log.read_text().splitlines()] if log.exists() else []
            return result,queries

    def test_accepted_earlier_migration_bytes_are_unchanged(self):
        for path, expected in LEGACY_DIGESTS.items():
            with self.subTest(path=path): self.assertEqual(expected,hashlib.sha256((ROOT/path).read_bytes()).hexdigest())

    def test_reviewed_sequence_is_additive_and_ordered(self):
        text=(ROOT/'deploy/docker/clickhouse/migrations/run-all.sh').read_text()
        paths=[Path(path).name for path in LEGACY_DIGESTS]+['V006__typed_protocol_evidence.sh']
        positions=[text.index(name) for name in paths]
        self.assertEqual(sorted(positions),positions)
        self.assertEqual(len(set(positions)),5)

    def test_complete_v006_operation_uses_typed_raw_stores_and_replay_guards(self):
        result,queries=self.fixture()
        self.assertEqual(0,result.returncode,result.stdout+result.stderr)
        creates=[query for query in queries if query.startswith('CREATE TABLE')]
        self.assertEqual(3,len(creates))
        for family in ('icmp_observation','flow_evidence','syslog_event'):
            self.assertTrue(any(family+'_raw' in query and 'payload_json String' in query and 'ReplacingMergeTree' in query for query in creates))
        self.assertFalse(any('DROP ' in query or 'DELETE ' in query for query in queries))

    def test_incompatible_existing_schema_engine_identity_or_view_refuses(self):
        for mode in ('schema','engine','identity','view'):
            with self.subTest(mode=mode):
                result,queries=self.fixture(mode)
                self.assertNotEqual(0,result.returncode)
                self.assertNotIn('schema verified',result.stdout)
                self.assertTrue(queries)

    def test_database_identifier_injection_refuses_before_any_client_call(self):
        result,queries=self.fixture(database='platform;DROP DATABASE foreign')
        self.assertNotEqual(0,result.returncode)
        self.assertEqual([],queries)

if __name__ == '__main__': unittest.main()
