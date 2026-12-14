"""Stage A fakes only; no Docker socket, protected lock or actual resource snapshot."""
import fcntl
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

SOURCE=Path(__file__).parent
CANONICAL="/home/gagan/amrudai-evidence/runtime/platform-dev-runner.lock"
A="1"*64
B="2"*64

FAKE_DOCKER='''#!/usr/bin/env python3
import json,os,sys
from pathlib import Path
state=Path(os.environ['FAKE_STATE']);s=json.loads(state.read_text());a=sys.argv[1:]
with open(os.environ['FAKE_CALLS'],'a') as f:f.write(json.dumps(a)+'\\n')
if a[:2]==['context','show']: print('default')
elif a[:2]==['context','inspect']: print('tcp://wrong-host:2375' if s['mode']=='remote' else 'unix:///var/run/docker.sock')
elif a[0]=='ps':
    assert '--filter' in a and 'label=com.docker.compose.project=amrudai-dev-20261201-lr02' in a
    if '--all' in a: print('1'*64+'\\n'+'2'*64)
    elif s['running']: print('1'*64)
elif a[:2]==['container','inspect']:
    template=a[a.index('--format')+1]
    if 'com.docker.compose.project' in template: print('foreign' if s['mode']=='foreign' else 'amrudai-dev-20261201-lr02')
    elif '.Mounts' in template: print('fixture-volume')
    elif '.NetworkSettings.Networks' in template: print('a'*64)
    elif '.Image' in template: print('sha256:'+'b'*64)
    else:sys.exit(41)
elif a[:2]==['volume','inspect']:
    if s['mode']=='lost-volume' and not s['running']:sys.exit(1)
    template=a[a.index('--format')+1]
    if template=='{{.Name}}':print('fixture-volume')
    elif template=='{{.Name}}|{{.CreatedAt}}|{{.Driver}}':print('fixture-volume|2026-12-01T00:00:00Z|local')
    else:sys.exit(42)
elif a[:2] in (['network','inspect'],['image','inspect']):print(a[-1])
elif a[0]=='stop':
    assert a[1:3]==['--time','120'] and a[3:]==['1'*64]
    if s['mode']=='stop-failed':sys.exit(17)
    s['running']=False;state.write_text(json.dumps(s));print('1'*64)
else:sys.exit(43)
'''

class ReadinessToolTests(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory();self.addCleanup(self.temp.cleanup)
        self.root=Path(self.temp.name)
        self.source=self.root/'source/tests/poc_lab_ready';self.source.mkdir(parents=True)
        self.lock=self.root/'scratch-unit-lock';self.lock.write_text('SYNTHETIC UNIT LOCK ONLY\n')
        text=(SOURCE/'founder_stop_dev.sh').read_text()
        self.assertEqual(1,text.count(CANONICAL))
        # Private test copy substitutes only the constant; shipped script has no lock-path override.
        self.script=self.source/'founder_stop_dev.sh';self.script.write_text(text.replace(CANONICAL,str(self.lock)))
        self.bin=self.root/'bin';self.bin.mkdir()
        fake=self.bin/'docker';fake.write_text(FAKE_DOCKER);fake.chmod(0o700)
        self.state=self.root/'state.json';self.calls=self.root/'calls.jsonl'
        self.env={**os.environ,'PATH':str(self.bin)+':'+os.environ['PATH'],
                  'FAKE_STATE':str(self.state),'FAKE_CALLS':str(self.calls)}
        self.env.pop('DOCKER_HOST',None)
        self.set_mode('normal')
        self.records=self.root/'records'

    def set_mode(self,mode):self.state.write_text(json.dumps({'mode':mode,'running':True}))
    def run_tool(self,mode):
        return subprocess.run(['bash',str(self.script),mode,'--evidence-root',str(self.records)],
                              env=self.env,capture_output=True,timeout=5)
    def commands(self):return [json.loads(line) for line in self.calls.read_text().splitlines()] if self.calls.exists() else []

    def test_sources_have_valid_bash_syntax(self):
        for name in ('founder_stop_dev.sh','resource_snapshot.sh'):
            self.assertEqual(0,subprocess.run(['bash','-n',str(SOURCE/name)],capture_output=True).returncode)

    def test_plan_calls_no_docker_and_creates_no_records(self):
        result=self.run_tool('--plan');self.assertEqual(0,result.returncode)
        self.assertFalse(self.commands());self.assertFalse(self.records.exists())

    def test_success_stops_only_running_project_ids_and_readonly_verifies_retention(self):
        before=self.lock.read_bytes();inode=self.lock.stat().st_ino
        result=self.run_tool('--founder-stop');self.assertEqual(0,result.returncode,result.stderr)
        commands=self.commands();stops=[c for c in commands if c[0]=='stop']
        self.assertEqual([['stop','--time','120',A]],stops)
        self.assertFalse(any(c[0] in ('rm','rmi','down','prune') for c in commands))
        self.assertIn(b'No recorded container',result.stdout)
        follow=self.run_tool('--verify-only');self.assertEqual(0,follow.returncode,follow.stderr)
        self.assertEqual(1,len([c for c in self.commands() if c[0]=='stop']))
        self.assertEqual(before,self.lock.read_bytes());self.assertEqual(inode,self.lock.stat().st_ino)
        rec=Path((self.records/'last-attempt.path').read_text().strip())
        self.assertEqual([A,B],(rec/'containers.before.ids').read_text().splitlines())
        self.assertTrue((rec/'COMPLETED').is_file())

    def test_foreign_ownership_and_remote_context_refuse_before_stop(self):
        for mode in ('foreign','remote'):
            self.set_mode(mode);self.calls.write_text('')
            result=self.run_tool('--founder-stop');self.assertEqual(2,result.returncode)
            self.assertIn(b'foreign project' if mode=='foreign' else b'local Unix',result.stderr)
            self.assertFalse(any(c[0]=='stop' for c in self.commands()))

    def test_stop_failure_preserved_and_cannot_be_verified_as_complete(self):
        self.set_mode('stop-failed')
        result=self.run_tool('--founder-stop');self.assertEqual(17,result.returncode)
        follow=self.run_tool('--verify-only');self.assertEqual(2,follow.returncode)
        rec=Path((self.records/'last-attempt.path').read_text().strip())
        self.assertFalse((rec/'COMPLETED').exists());self.assertTrue((rec/'stop.argv.nul').is_file())

    def test_missing_volume_after_stop_refuses_preservation_claim(self):
        self.set_mode('lost-volume');result=self.run_tool('--founder-stop')
        self.assertEqual(2,result.returncode)
        self.assertIn(b'previously recorded resource',result.stderr)
        self.assertEqual(1,len([c for c in self.commands() if c[0]=='stop']))
        self.assertNotIn(b'OBSERVED: dev project stopped',result.stdout)

    def test_runtime_busy_does_not_call_docker_or_modify_scratch_lock(self):
        before=self.lock.read_bytes()
        with self.lock.open('rb') as held:
            fcntl.flock(held,fcntl.LOCK_EX|fcntl.LOCK_NB)
            result=self.run_tool('--founder-stop')
        self.assertEqual(2,result.returncode);self.assertIn(b'runtime-busy',result.stderr)
        self.assertFalse(self.commands());self.assertEqual(before,self.lock.read_bytes())

    def test_real_canonical_path_has_no_override_and_snapshot_has_no_mutation_command(self):
        text=(SOURCE/'founder_stop_dev.sh').read_text()
        self.assertNotIn('--lock-path',text)
        snapshot=(SOURCE/'resource_snapshot.sh').read_text()
        for forbidden in ('docker stop','docker run','docker compose','docker rm','docker system prune'):
            self.assertNotIn(forbidden,snapshot)
        for required in ('docker system df','MemAvailable','dev_running_container_count','CPU_TICKS_BEGIN'):
            self.assertIn(required,snapshot)

if __name__=='__main__':unittest.main()
