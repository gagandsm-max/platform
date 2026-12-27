"""Execute the actual unit runner to its first Docker boundary using a source-only stub.
No Docker resource is acquired. The deliberate exit 77 stops before other test stages.
"""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]

class UnitRunnerTypedFixtureContract(unittest.TestCase):
    def test_sensor_container_can_read_exact_shared_core_wire_fixtures_read_only(self):
        with tempfile.TemporaryDirectory() as directory:
            fake = Path(directory) / "docker"
            fake.write_text("""#!/usr/bin/python3
import hashlib,json,os,sys
from pathlib import Path
args=sys.argv[1:]
mounts={}
for i,arg in enumerate(args):
    if arg=='-v' and i+1<len(args) and args[i+1].startswith('/'):
        source,target,mode=args[i+1].rsplit(':',2)
        mounts[target]=(Path(source),mode)
required='/app/core/src/test/resources/typed-evidence'
if required not in mounts or mounts[required][1]!='ro':
    print('MISSING_READ_ONLY_SHARED_CORE_FIXTURE_BIND',file=sys.stderr)
    sys.exit(42)
source=mounts[required][0]
for name in ['flow-go-spool.json','icmp-go-spool.json','syslog-go-spool.json']:
    print(json.dumps({'fixture':name,'sha256':hashlib.sha256((source/name).read_bytes()).hexdigest()}))
sys.exit(77)
""")
            fake.chmod(0o700)
            result = subprocess.run(['bash',str(ROOT/'tests/run-unit-tests.sh')],
                env=os.environ | {'PATH':str(fake.parent)+os.pathsep+os.environ['PATH']},
                capture_output=True,text=True,timeout=5)
            self.assertEqual(77,result.returncode,result.stdout+result.stderr)
            actual=[json.loads(line) for line in result.stdout.splitlines() if line.startswith('{')]
            self.assertEqual(3,len(actual))
            for row in actual:
                expected=ROOT/'core/src/test/resources/typed-evidence'/row['fixture']
                self.assertEqual(hashlib.sha256(expected.read_bytes()).hexdigest(),row['sha256'])
