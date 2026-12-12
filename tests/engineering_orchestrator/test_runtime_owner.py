"""Real subprocess/flock lifecycle tests with AUD-AG-022 fake Docker; no shared lock."""
import datetime
import fcntl
import importlib.util
import json
import os
from pathlib import Path
import selectors
import signal
import subprocess
import sys
import tempfile
import time
import unittest

HERE=Path(__file__).resolve().parent
BASE=HERE.parent
try:
    from .runtime_owner_fixtures import make_fake_docker, flock_is_free
except ImportError:
    from runtime_owner_fixtures import make_fake_docker, flock_is_free
SOURCE=HERE.parents[1]/'scripts/runtime_owner.py'
spec=importlib.util.spec_from_file_location('runtime_candidate',SOURCE);m=importlib.util.module_from_spec(spec);spec.loader.exec_module(m)
_TEMP_RECEIPTS = tempfile.TemporaryDirectory(prefix='runtime-owner-receipts-') if not os.environ.get('LIFECYCLE_RECEIPTS') else None
RECEIPTS=Path(os.environ['LIFECYCLE_RECEIPTS']) if _TEMP_RECEIPTS is None else Path(_TEMP_RECEIPTS.name)
RECEIPTS.mkdir(parents=True,exist_ok=True)

class LifecycleTests(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory(prefix='aud018-fixture-');self.b=Path(self.temp.name);self.processes=[];self.counter=0
        self.root=self.b/'repo';self.root.mkdir()
        for c in [['git','init','-q'],['git','config','user.name','Fixture'],['git','config','user.email','fixture@example.invalid']]:subprocess.run(c,cwd=self.root,check=True)
        (self.root/'source.txt').write_text('fixture\n');subprocess.run(['git','add','.'],cwd=self.root,check=True);subprocess.run(['git','commit','-qm','fixture'],cwd=self.root,check=True)
        self.lock=self.b/'disposable.lock';self.reset();self.inode=self.lock.stat().st_ino
        self.plan=self.b/'plan.json';self.plan.write_text('{}\n');self.compose=self.b/'compose.yaml';self.compose.write_text('services: {}\n')
        self.behavior=self.b/'behavior.json';self.log=self.b/'docker_calls.jsonl';self.behave()
        self.bin=make_fake_docker(self.b/'bin',self.behavior);self.env=os.environ.copy();self.env['PATH']=str(self.bin)+':'+self.env['PATH'];self.env['PYTHONDONTWRITEBYTECODE']='1'
        self.foreign=self.b/'unrelated-resource';self.foreign.write_text('preserve\n')
    def tearDown(self):
        for p in self.processes:
            if p.poll() is None:p.kill()
            try:p.communicate(timeout=3)
            except subprocess.TimeoutExpired:pass
        self.assertEqual(self.foreign.read_text(),'preserve\n')
        if self.lock.exists():self.assertEqual(self.lock.stat().st_ino,self.inode)
        self.temp.cleanup()
    def reset(self):self.lock.write_text(json.dumps({'event':'RUNTIME_RELEASED','status':'FREE','cleanup_verified':True})+'\n')
    def behave(self,**kw):self.behavior.write_text(json.dumps({'log':str(self.log),**kw}))
    def config(self,**kw):
        self.counter+=1;e=self.b/('evidence-'+str(self.counter));e.mkdir();c={'root':str(self.root),'evidence_dir':str(e),'owner':'Codex fixture','session':self.id(),'project':'aud018fixture','compose':str(self.compose),'lock':str(self.lock),'expected_inode':self.inode,'expected_device':self.lock.stat().st_dev,'plan':str(self.plan),'working_files':['source.txt'],'term_grace':0.1,'cleanup_timeout':3,'command_timeout':3,'session_timeout':8,**kw};f=self.b/('config-'+str(self.counter)+'.json');f.write_text(json.dumps(c));return f,e
    def start(self,**kw):
        f,e=self.config(**kw);p=subprocess.Popen([sys.executable,'-B',str(SOURCE),'--config',str(f),'--disposable-fixture'],stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.PIPE,text=True,env=self.env);self.processes.append(p);return p,e
    def until(self,p,event):
        config=json.loads(Path(p.args[p.args.index('--config')+1]).read_text());journal=Path(config['evidence_dir'])/'runtime-journal.jsonl'
        end=time.monotonic()+6
        while time.monotonic()<end:
            if journal.exists():
                for line in journal.read_text().splitlines():
                    try: obj=json.loads(line)
                    except ValueError: continue
                    if obj.get('event')==event:return obj
            if p.poll() is not None:break
            time.sleep(.01)
        self.fail('Missing event '+event+'; process exit='+str(p.poll()))
    def finish(self,p,e,input='{"action":"release"}\n'):
        start=time.monotonic();out,err=p.communicate(input=input,timeout=8)
        try: metadata=json.loads(self.lock.read_text())
        except ValueError: metadata={'unparsed':self.lock.read_text()}
        record={'argv':p.args,'exit':p.returncode,'stdout_tail':out,'stderr':err,'finish_wait_seconds':time.monotonic()-start,'metadata':metadata,'evidence_files':{x.name:x.read_text() for x in e.glob('*.json*')} if e.is_dir() else {},'fake_docker_calls':self.log.read_text() if self.log.exists() else ''}
        target=RECEIPTS/(self._testMethodName+'-'+e.name+'.json')
        with target.open('x') as f:json.dump(record,f,indent=2)
        return p.returncode,record
    def command(self,p,label,argv,**extra):p.stdin.write(json.dumps({'label':label,'argv':argv,**extra})+'\n');p.stdin.flush()
    def ready(self,**kw):
        p,e=self.start(**kw);self.until(p,'RUNTIME_READY');return p,e
    def test_success_single_json_consistent_journal_inode(self):
        p,e=self.ready();self.assertFalse(flock_is_free(self.lock));code,r=self.finish(p,e);self.assertEqual(code,0)
        meta=r['metadata'];self.assertRegex(meta['source_head'],r'^[0-9a-f]{40}$');self.assertRegex(meta['source_tree'],r'^[0-9a-f]{40}$');self.assertEqual(meta['status'],'RELEASE_READY');self.assertTrue(meta['cleanup_verified']);self.assertTrue(flock_is_free(self.lock))
        journal=[json.loads(x) for x in (e/'runtime-journal.jsonl').read_text().splitlines()];self.assertEqual(journal[-2],meta);self.assertEqual(journal[-1]['status'],'RELEASED');self.assertEqual(journal[-1]['global_availability'],'NOT_ASSERTED')
    def test_contention_nonzero_and_no_foreign_cleanup(self):
        p,e=self.ready();before=self.lock.read_bytes();q,qe=self.start();code,r=self.finish(q,qe,input='');self.assertEqual(code,75);self.assertEqual(self.lock.read_bytes(),before)
        self.assertLess(r['metadata']['wait_seconds'],0.5);self.assertEqual(self.finish(p,e)[0],0)
    def test_bounded_wait_timeout_reports_actual_elapsed(self):
        p,e=self.ready();q,qe=self.start(wait_seconds=0.2);begin=time.monotonic();code,r=self.finish(q,qe,input='');self.assertEqual(code,75)
        block=json.loads((qe/'runtime-wait-blocker.json').read_text());self.assertGreaterEqual(block['wait_seconds'],0.18);self.assertLess(block['wait_seconds'],0.8);self.assertEqual(self.finish(p,e)[0],0)
    def test_delayed_acquisition_time_is_not_start_time(self):
        p,e=self.ready();q,qe=self.start(wait_seconds=2);self.until(q,'WAITING_FOR_KERNEL_LOCK');time.sleep(.15);self.finish(p,e);self.until(q,'RUNTIME_READY')
        a=json.loads((qe/'lease-acquired.json').read_text());self.assertGreater(a['wait_seconds'],.1);self.assertEqual(a['acquired_at'],a['utc']);self.assertEqual(self.finish(q,qe)[0],0)
    def test_failed_cleanup_nonzero_blocks_next_admission(self):
        p,e=self.ready();self.behave(down_rc=1);code,r=self.finish(p,e);self.assertEqual(code,76);self.assertEqual(r['metadata']['status'],'CLEANUP_INCOMPLETE');self.assertTrue(flock_is_free(self.lock))
        calls=self.log.read_text();q,qe=self.start();self.assertEqual(self.finish(q,qe,input='')[0],76);self.assertEqual(self.log.read_text(),calls)
    def test_leftover_resources_block_next_admission(self):
        p,e=self.ready();self.behave(ps_out='owned-leftover\n');self.assertEqual(self.finish(p,e)[0],76)
        q,qe=self.start();self.assertEqual(self.finish(q,qe,input='')[0],76)
    def test_preexisting_project_is_never_cleaned(self):
        self.behave(ps_out='foreign-collision\n');p,e=self.start();code,r=self.finish(p,e,input='');self.assertEqual(code,76);self.assertNotIn('down',r['fake_docker_calls'])
    def test_workload_failure_propagates_and_cleanup_still_runs(self):
        p,e=self.ready();self.command(p,'fail',[sys.executable,'-c','raise SystemExit(7)']);self.assertEqual(self.finish(p,e,input='')[0],7);self.assertTrue(json.loads(self.lock.read_text())['cleanup_verified'])
    def test_timeout_kills_child_and_runs_cleanup(self):
        p,e=self.ready();self.command(p,'timeout',[sys.executable,'-c','import time;time.sleep(5)'],timeout=.15);self.assertEqual(self.finish(p,e,input='')[0],124);self.assertTrue(flock_is_free(self.lock))
    def test_sigterm_cancels_active_owned_process_group(self):
        p,e=self.ready();marker=self.b/'child.json'
        body='import os,time,json;from pathlib import Path;Path('+repr(str(marker))+').write_text(json.dumps({"pid":os.getpid()}));time.sleep(8)'
        self.command(p,'active',[sys.executable,'-c',body]);until=time.monotonic()+3
        while not marker.exists() and time.monotonic()<until:time.sleep(.01)
        self.assertTrue(marker.exists());self.assertFalse(flock_is_free(self.lock));p.send_signal(signal.SIGTERM);code,r=self.finish(p,e,input='');self.assertEqual(code,143);self.assertTrue(r['metadata']['cleanup_verified'])
        with self.assertRaises(ProcessLookupError):os.kill(json.loads(marker.read_text())['pid'],0)
    def test_repeated_sigterm_does_not_interrupt_owned_cleanup(self):
        p,e=self.ready();self.behave(down_delay=.3);p.send_signal(signal.SIGTERM);time.sleep(.12);p.send_signal(signal.SIGTERM);code,r=self.finish(p,e,input='');self.assertEqual(code,143);self.assertTrue(r['metadata']['cleanup_verified'])
    def test_cleanup_timeout_is_bounded_and_persists_incomplete(self):
        p,e=self.ready(cleanup_timeout=.6);self.behave(down_delay=5);begin=time.monotonic();code,r=self.finish(p,e);self.assertEqual(code,76);self.assertLess(time.monotonic()-begin,1.8);self.assertEqual(r['metadata']['status'],'CLEANUP_INCOMPLETE')
    def test_missing_auxiliary_plan_cannot_abort_cleanup(self):
        p,e=self.ready();self.plan.unlink();self.command(p,'aux-failure',[sys.executable,'-c','pass']);self.until(p,'COMMAND_COMPLETED');code,r=self.finish(p,e);self.assertEqual(code,74);self.assertTrue(r['metadata']['cleanup_verified']);self.assertTrue(flock_is_free(self.lock))
    def test_auxiliary_output_failure_cannot_skip_cleanup(self):
        p,e=self.ready();e.rename(self.b/'retained-evidence');e.write_text('blocked path');code,r=self.finish(p,e);self.assertEqual(code,74);self.assertTrue(r['metadata']['cleanup_verified']);self.assertTrue(flock_is_free(self.lock))
    def test_metadata_free_does_not_override_held_kernel_lock(self):
        p,e=self.ready();self.reset();q,qe=self.start();self.assertEqual(self.finish(q,qe,input='')[0],75);self.finish(p,e)
    def test_sigkill_releases_kernel_but_unverified_cleanup_blocks(self):
        p,e=self.ready();p.kill();p.communicate(timeout=3);self.assertTrue(flock_is_free(self.lock));q,qe=self.start();self.assertEqual(self.finish(q,qe,input='')[0],76)
    def test_owner_death_child_retains_exclusion_until_execution_finishes(self):
        p,e=self.ready();marker=self.b/'child'
        self.command(p,'child',[sys.executable,'-c','import time;from pathlib import Path;Path('+repr(str(marker))+').write_text("ready");time.sleep(.7)']);end=time.monotonic()+3
        while not marker.exists() and time.monotonic()<end:time.sleep(.01)
        self.assertTrue(marker.exists());p.kill();p.communicate(timeout=3);self.assertFalse(flock_is_free(self.lock));time.sleep(.8);self.assertTrue(flock_is_free(self.lock));q,qe=self.start();self.assertEqual(self.finish(q,qe,input='')[0],76)
    def test_successful_release_not_invalidated_by_next_owner(self):
        p,e=self.ready();self.assertEqual(self.finish(p,e)[0],0);release=(e/'lease-released.json').read_bytes();q,qe=self.ready();self.assertFalse(flock_is_free(self.lock));self.assertEqual((e/'lease-released.json').read_bytes(),release);self.assertEqual(self.finish(q,qe)[0],0)
    def test_canonical_inode_mismatch_refuses_before_any_command(self):
        p,e=self.start(expected_inode=self.inode+1);self.assertNotEqual(self.finish(p,e,input='')[0],0);self.assertFalse(self.log.exists())
    def test_malformed_latest_legacy_record_is_hold(self):
        self.lock.write_text(json.dumps({'cleanup_verified':True,'event':'RUNTIME_RELEASED'})+'\n{"event":"RUNTIME_ACQ');p,e=self.start();self.assertNotEqual(self.finish(p,e,input='')[0],0);self.assertFalse(self.log.exists())
    def test_legacy_clean_compact_tail_supported(self):
        self.lock.write_text(json.dumps({'historical':'header'},indent=2)+'\n'+json.dumps({'event':'RUNTIME_RELEASED','cleanup_verified':True})+'\n');p,e=self.ready();self.assertEqual(self.finish(p,e)[0],0)
    def test_duplicate_command_label_fails_closed(self):
        p,e=self.ready();self.command(p,'same',[sys.executable,'-c','pass']);self.until(p,'COMMAND_COMPLETED');self.command(p,'same',[sys.executable,'-c','pass']);self.assertNotEqual(self.finish(p,e,input='')[0],0)
    def test_foreign_compose_project_rejected(self):
        p,e=self.ready();self.command(p,'foreign',['docker','compose','-p','other','-f',str(self.compose),'down']);code,r=self.finish(p,e,input='');self.assertNotEqual(code,0);self.assertNotIn('other',r['fake_docker_calls'])
    def test_idle_campaign_deadline_still_performs_cleanup(self):
        # Keep stdin open until the real session timer fires. Use the normal fixture
        # budget so preflight scheduling is not squeezed into half a second.
        p,e=self.ready();p.wait(timeout=10);code,r=self.finish(p,e,input='');self.assertEqual(code,124);self.assertTrue(r['metadata']['cleanup_verified'])
        self.assertEqual(json.loads((e/'session-timeout.json').read_text())['stage'],'admitted')

    def slow_preflight(self, seconds):
        # Wrap only the disposable fake client, never the real Docker executable.
        docker = self.bin/'docker'
        fake = self.bin/'fixture-docker'
        docker.rename(fake)
        marker = self.b/'preflight-child'
        docker.write_text('#!'+sys.executable+'\nimport os,sys,time\nfrom pathlib import Path\n'
            +'if sys.argv[1:3] == ["ps", "-aq"] and not Path('+repr(str(marker))+').exists():\n'
            +' Path('+repr(str(marker))+').write_text(str(os.getpid()))\n'
            +' print("preflight-started", flush=True)\n'
            +' time.sleep('+repr(seconds)+')\n'
            +'os.execv('+repr(str(fake))+', ['+repr(str(fake))+']+sys.argv[1:])\n')
        docker.chmod(0o755)
        return marker

    def test_session_deadline_during_preflight_is_not_inventory_refusal(self):
        marker = self.slow_preflight(.3)
        prior = self.lock.read_bytes()
        p,e = self.start(session_timeout=.25)
        code,r = self.finish(p,e,input='')
        self.assertEqual(code,124,r)
        self.assertEqual(self.lock.read_bytes(),prior)
        self.assertTrue(flock_is_free(self.lock))
        self.assertNotIn('PREFLIGHT_REFUSED',r['stdout_tail'])
        self.assertNotIn('RUNTIME_READY',r['stdout_tail'])
        self.assertNotIn('down',r['fake_docker_calls'])
        timeout = json.loads((e/'session-timeout.json').read_text())
        self.assertEqual(timeout['stage'],'pre_ready')
        self.assertTrue(timeout['kernel_acquired'])
        self.assertFalse(timeout['admitted'])
        command = json.loads((e/'initial-containers.json').read_text())
        self.assertEqual(command['exit'],124)
        self.assertEqual(command['timeout_scope'],'session')
        if marker.exists():
            with self.assertRaises(ProcessLookupError):os.kill(int(marker.read_text()),0)
            self.assertIn('preflight-started',(e/'initial-containers.stdout').read_text())
        # A timed-out preflight cannot poison a legitimate next admission.
        q,qe = self.ready();self.assertEqual(self.finish(q,qe)[0],0)

    def test_command_timeout_during_preflight_remains_refusal(self):
        self.slow_preflight(.3)
        prior = self.lock.read_bytes()
        p,e = self.start(command_timeout=.15,session_timeout=3)
        code,r = self.finish(p,e,input='')
        self.assertEqual(code,76,r)
        self.assertEqual(self.lock.read_bytes(),prior)
        self.assertIn('PREFLIGHT_REFUSED',r['stdout_tail'])
        self.assertFalse((e/'session-timeout.json').exists())
        command = json.loads((e/'initial-containers.json').read_text())
        self.assertEqual(command['exit'],124)
        self.assertEqual(command['timeout_scope'],'command')

    def test_session_deadline_during_admitted_command_retains_receipt_and_cleans(self):
        p,e = self.ready()
        marker = self.b/'session-child'
        # Send the same signal as ITIMER_REAL only after the owned child starts.
        body = 'import os,signal,time;from pathlib import Path;Path('+repr(str(marker))+').write_text(str(os.getpid()));os.kill(os.getppid(),signal.SIGALRM);time.sleep(8)'
        self.command(p,'session-child',[sys.executable,'-c',body])
        code,r = self.finish(p,e,input='')
        self.assertEqual(code,124,r)
        self.assertTrue(r['metadata']['cleanup_verified'])
        self.assertEqual(r['metadata']['workload_exit'],124)
        self.assertTrue(flock_is_free(self.lock))
        timeout = json.loads((e/'session-timeout.json').read_text())
        self.assertEqual(timeout['stage'],'admitted')
        self.assertTrue(timeout['admitted'])
        command = json.loads((e/'session-child.json').read_text())
        self.assertEqual(command['exit'],124)
        self.assertEqual(command['timeout_scope'],'session')
        self.assertIn('down',r['fake_docker_calls'])
        with self.assertRaises(ProcessLookupError):os.kill(int(marker.read_text()),0)

    def test_session_expiry_during_command_termination_preserves_bounded_reaping(self):
        p,e = self.ready()
        marker = self.b/'terminating-child'
        body = ('import os,signal,time;from pathlib import Path;'
                'signal.signal(signal.SIGTERM,lambda *_:os.kill(os.getppid(),signal.SIGALRM));'
                'Path('+repr(str(marker))+').write_text(str(os.getpid()));time.sleep(8)')
        self.command(p,'terminating-child',[sys.executable,'-c',body],timeout=.5)
        try:
            code,r = self.finish(p,e,input='')
            self.assertEqual(code,124,r)
            self.assertTrue(r['metadata']['cleanup_verified'])
            command = json.loads((e/'terminating-child.json').read_text())
            self.assertEqual(command['timeout_scope'],'session')
            self.assertEqual(json.loads((e/'session-timeout.json').read_text())['stage'],'admitted')
            with self.assertRaises(ProcessLookupError):os.kill(int(marker.read_text()),0)
            self.assertTrue(flock_is_free(self.lock))
        finally:
            # Failure-path disposal is restricted to this fixture's known process group.
            if marker.exists():
                try:os.killpg(int(marker.read_text()),signal.SIGKILL)
                except ProcessLookupError:pass

    def injected_deadline(self, site):
        f,e = self.config()
        body = ("import importlib.util,sys\n"
                "spec=importlib.util.spec_from_file_location('owner',"+repr(str(SOURCE))+");m=importlib.util.module_from_spec(spec);spec.loader.exec_module(m)\n"
                "original_emit=m.Owner.emit;original_source=m.Owner.source_evidence;calls=0\n"
                "def emit(self,data,name=None):\n"
                " original_emit(self,data,name)\n"
                " if "+repr(site)+" == 'acquired' and data['event']=='RUNTIME_ACQUIRED':raise m.Deadline()\n"
                "def source(self):\n"
                " global calls\n"
                " calls+=1\n"
                " if "+repr(site)+" == 'source' and calls==2:raise m.Deadline()\n"
                " return original_source(self)\n"
                "m.Owner.emit=emit;m.Owner.source_evidence=source;sys.exit(m.main())\n")
        p = subprocess.Popen([sys.executable,'-B','-c',body,'--config',str(f),'--disposable-fixture'],
            stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.PIPE,text=True,env=self.env)
        self.processes.append(p)
        return p,e

    def test_expiry_after_custody_write_before_ready_is_pre_ready_and_cleans(self):
        p,e = self.injected_deadline('acquired')
        code,r = self.finish(p,e,input='')
        self.assertEqual(code,124,r)
        timeout = json.loads((e/'session-timeout.json').read_text())
        self.assertEqual(timeout['stage'],'pre_ready')
        self.assertTrue(timeout['admitted'])
        self.assertNotIn('RUNTIME_READY',r['stdout_tail'])
        self.assertTrue(r['metadata']['cleanup_verified'])
        self.assertIn('down',r['fake_docker_calls'])
        self.assertTrue(flock_is_free(self.lock))

    def test_expiry_during_command_source_observation_preserves_receipt(self):
        prior = self.lock.read_bytes()
        p,e = self.injected_deadline('source')
        code,r = self.finish(p,e,input='')
        self.assertEqual(code,124,r)
        command = json.loads((e/'initial-containers.json').read_text())
        self.assertEqual(command['timeout_scope'],'session')
        self.assertEqual(command['source_observation'],'REUSED_SESSION_TIMEOUT')
        self.assertEqual(self.lock.read_bytes(),prior)
        self.assertNotIn('PREFLIGHT_REFUSED',r['stdout_tail'])
        self.assertNotIn('down',r['fake_docker_calls'])

    def test_wait_deadline_remains_busy_without_session_timeout(self):
        p,e = self.ready();prior = self.lock.read_bytes()
        q,qe = self.start(wait_seconds=.15,session_timeout=.01)
        code,r = self.finish(q,qe,input='')
        self.assertEqual(code,75,r)
        self.assertEqual(self.lock.read_bytes(),prior)
        self.assertFalse((qe/'session-timeout.json').exists())
        self.assertFalse((qe/'command-ledger.json').exists())
        self.assertEqual(json.loads((qe/'runtime-wait-blocker.json').read_text())['reason'],'Deadline')
        self.assertEqual(self.finish(p,e)[0],0)

    def spawn_interruption(self, mode, pre_ready=False, orphan=False):
        marker = self.b/'spawn-child.json'; escaped = self.b/'child-after-cleanup'
        # The child observes custody itself; it must never execute after a new clean
        # completion. Only this fixture's known process group is disposed on failure.
        child = ('import importlib.util,json,os,signal,time\nfrom pathlib import Path\n'
            +'spec=importlib.util.spec_from_file_location("owner",'+repr(str(SOURCE))+');m=importlib.util.module_from_spec(spec);spec.loader.exec_module(m)\n'
            +'context_ok=False\n'
            +('m.check_context('+repr(str(self.root))+');context_ok=True\n' if not pre_ready else '')
            +'Path('+repr(str(marker))+').write_text(json.dumps(dict(pid=os.getpid(),pgid=os.getpgrp(),context_ok=context_ok,context_present=m.CONTEXT in os.environ,blocked=[int(x) for x in signal.pthread_sigmask(signal.SIG_BLOCK,[])])))\n'
            +'end=time.monotonic()+8\nwhile time.monotonic()<end:\n'
            +' try:clean=json.loads(Path('+repr(str(self.lock))+').read_text()).get("status")=="RELEASE_READY"\n'
            +' except ValueError:clean=False\n'
            +' if clean:Path('+repr(str(escaped))+').write_text("executing after verified completion")\n'
            +' time.sleep(.01)\n')
        if pre_ready:
            docker=self.bin/'docker';fake=self.bin/'fixture-docker';docker.rename(fake)
            docker.write_text('#!'+sys.executable+'\nimport os,sys\n'
                +'if sys.argv[1:3]==["ps","-aq"] and not os.path.exists('+repr(str(marker))+'):\n'
                +' exec('+repr(child)+')\n'
                +'else:os.execv('+repr(str(fake))+',['+repr(str(fake))+']+sys.argv[1:])\n')
            docker.chmod(0o755)
        launch=child
        if orphan:
            launch=('import json,os,subprocess,sys,time\nfrom pathlib import Path\n'
                +'fd=json.loads(os.environ['+repr(m.CONTEXT)+'])["fd"]\n'
                +'subprocess.Popen([sys.executable,"-c",'+repr(child)+'],pass_fds=(fd,))\n'
                +'end=time.monotonic()+2\n'
                +'while not Path('+repr(str(marker))+').exists() and time.monotonic()<end:time.sleep(.005)\n')
        f,e=self.config();prior=self.lock.read_bytes()
        # Pause at the actual CPython post-fork/pre-Popen-return seam, rather than
        # replacing Popen with a stub that never creates a real descriptor holder.
        body=('import importlib.util,json,os,signal,subprocess,sys,time\nfrom pathlib import Path\n'
            +'spec=importlib.util.spec_from_file_location("owner",'+repr(str(SOURCE))+');m=importlib.util.module_from_spec(spec);spec.loader.exec_module(m)\n'
            +'original=subprocess.Popen._close_pipe_fds;fired=False\n'
            +'def close(self,*args,**kwargs):\n original(self,*args,**kwargs)\n global fired\n'
            +' selected='+('self.args[:2]==["docker","ps"]' if pre_ready else 'self.args[-1]=="spawn-lifecycle-child"')+'\n'
            +' if not selected or fired:return\n fired=True\n end=time.monotonic()+2\n'
            +' while not Path('+repr(str(marker))+').exists() and time.monotonic()<end:time.sleep(.005)\n'
            +' if not Path('+repr(str(marker))+').exists():raise RuntimeError("fixture child did not start")\n'
            +(' while self.poll() is None and time.monotonic()<end:time.sleep(.005)\n if self.poll() is None:raise RuntimeError("fixture direct child did not exit")\n' if orphan else '')
            +' Path('+repr(str(e/'spawn-pid'))+').write_text(str(self.pid))\n'
            +(' signal.setitimer(signal.ITIMER_REAL,.02)\n' if mode in ('alarm','both') else '')
            +(' os.kill(os.getpid(),signal.SIGTERM)\n' if mode in ('term','both') else '')
            +(' os.kill(os.getpid(),signal.SIGINT)\n' if mode=='int' else '')
            +(' raise RuntimeError("fixture construction error after fork")\n' if mode=='error' else ' time.sleep(.06)\n')
            +'subprocess.Popen._close_pipe_fds=close\nsys.exit(m.main())\n')
        p=subprocess.Popen([sys.executable,'-B','-c',body,'--config',str(f),'--disposable-fixture'],
            stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.PIPE,text=True,env=self.env)
        self.processes.append(p);previous=None;observations={}
        try:
            if not pre_ready:
                self.until(p,'RUNTIME_READY')
                self.command(p,'before-spawn',[sys.executable,'-c','print("previous-evidence")'])
                end=time.monotonic()+2
                while not (e/'before-spawn.json').exists() and time.monotonic()<end:time.sleep(.005)
                self.assertTrue((e/'before-spawn.json').exists())
                previous=(e/'before-spawn.json').read_bytes()
                self.command(p,'spawn-child',[sys.executable,'-c',launch,'spawn-lifecycle-child'])
            code,r=self.finish(p,e,input='')
            # Give the unchanged-source counterexample a bounded chance to record
            # actual execution following its misleading clean metadata publication.
            end=time.monotonic()+.15
            while not escaped.exists() and time.monotonic()<end:time.sleep(.005)
            data=json.loads(marker.read_text());pid=data['pid']
            try:alive=Path('/proc/'+str(pid)+'/stat').read_text().rsplit(')',1)[1].split()[0]!='Z'
            except FileNotFoundError:alive=False
            observations=dict(mode=mode,pre_ready=pre_ready,owner_exit=code,child=data,
                child_alive_at_owner_exit=alive,flock_free_at_owner_exit=flock_is_free(self.lock),
                child_ran_after_verified_cleanup=escaped.exists(),metadata=r['metadata'],
                evidence_files={x.name:x.read_text() for x in e.iterdir() if x.is_file()})
            self.assertEqual(data['pgid'],int((e/'spawn-pid').read_text()))
            self.assertLess(r['finish_wait_seconds'],4)
            self.assertFalse(set(data['blocked']) & {signal.SIGALRM,signal.SIGTERM,signal.SIGINT})
            self.assertEqual(data['context_present'],not pre_ready)
            if previous is not None:self.assertEqual((e/'before-spawn.json').read_bytes(),previous)
            if mode=='error':
                self.assertEqual(code,76,observations)
                self.assertFalse(r['metadata']['cleanup_verified'],observations)
                self.assertEqual(r['metadata']['status'],'CLEANUP_INCOMPLETE')
                self.assertEqual(r['metadata']['workload_exit'],70)
                self.assertEqual(json.loads((e/'spawn-child.json').read_text())['exit'],70)
                self.assertFalse(escaped.exists(),observations)
                q,qe=self.start();self.assertEqual(self.finish(q,qe,input='')[0],75)
            else:
                expected=124 if mode=='alarm' else 130 if mode=='int' else 143
                self.assertEqual(code,expected,r)
                self.assertFalse(alive,observations)
                self.assertTrue(observations['flock_free_at_owner_exit'],observations)
                self.assertFalse(escaped.exists(),observations)
                label='initial-containers' if pre_ready else 'spawn-child'
                command=json.loads((e/(label+'.json')).read_text())
                self.assertEqual(command['exit'],expected)
                self.assertEqual(command['timeout_scope'],'session' if mode=='alarm' else None)
                if pre_ready:
                    self.assertEqual(self.lock.read_bytes(),prior)
                    self.assertNotIn('down',r['fake_docker_calls'])
                    self.assertNotIn('RUNTIME_READY',r['stdout_tail'])
                else:
                    self.assertTrue(data['context_ok'])
                    self.assertTrue(r['metadata']['cleanup_verified'])
                    self.assertEqual(r['metadata']['workload_exit'],expected)
        finally:
            (RECEIPTS/(self._testMethodName+'-spawn-observation.json')).write_text(json.dumps(observations,indent=2)+'\n')
            if marker.exists():
                pid=json.loads(marker.read_text())['pgid']
                try:os.killpg(pid,signal.SIGKILL)
                except ProcessLookupError:pass
                end=time.monotonic()+1
                while not flock_is_free(self.lock) and time.monotonic()<end:time.sleep(.005)
                self.assertTrue(flock_is_free(self.lock))

    def test_session_expiry_during_admitted_spawn_accounts_for_child(self):
        self.spawn_interruption('alarm')

    def test_sigterm_during_admitted_spawn_accounts_for_child(self):
        self.spawn_interruption('term')

    def test_sigint_during_admitted_spawn_accounts_for_child(self):
        self.spawn_interruption('int')

    def test_session_expiry_during_pre_ready_spawn_preserves_custody(self):
        self.spawn_interruption('alarm',pre_ready=True)

    def test_sigterm_during_pre_ready_spawn_preserves_custody(self):
        self.spawn_interruption('term',pre_ready=True)

    def test_spawn_cancellation_and_deadline_keep_cancellation_receipt(self):
        self.spawn_interruption('both')

    def test_unaccounted_spawn_error_cannot_verify_cleanup(self):
        self.spawn_interruption('error')

    def test_spawn_interruption_reaps_descendants_after_direct_child_exit(self):
        self.spawn_interruption('term',orphan=True)

    def test_lock_remains_held_through_owned_cleanup(self):
        p,e=self.ready();self.behave(down_delay=.5);p.stdin.write('{"action":"release"}\n');p.stdin.flush();end=time.monotonic()+3
        while time.monotonic()<end:
            if self.log.exists() and any('down' in row for row in self.log.read_text().splitlines()):break
            time.sleep(.01)
        self.assertFalse(flock_is_free(self.lock));q,qe=self.start();self.assertEqual(self.finish(q,qe,input='')[0],75);self.assertEqual(self.finish(p,e,input='')[0],0)
    def test_term_ignoring_owned_child_is_killed(self):
        p,e=self.ready();marker=self.b/'ignore-child'
        self.command(p,'ignore',[sys.executable,'-c','import signal,time;from pathlib import Path;signal.signal(signal.SIGTERM,signal.SIG_IGN);Path('+repr(str(marker))+').write_text("ready");time.sleep(8)'])
        end=time.monotonic()+3
        while not marker.exists() and time.monotonic()<end:time.sleep(.01)
        self.assertTrue(marker.exists());p.send_signal(signal.SIGTERM);code,r=self.finish(p,e,input='');self.assertEqual(code,143);self.assertTrue(r['metadata']['cleanup_verified'])
    def test_disposable_fixture_rejects_path_escape_and_symlink(self):
        for path in [str(self.b/'..'/'..'/'home'/'gagan'/'amrudai-evidence'/'runtime'/'platform-dev-runner.lock'),str(self.b/'link')]:
            if path.endswith('/link'):Path(path).symlink_to(self.lock)
            p,e=self.start(lock=path);self.assertEqual(self.finish(p,e,input='')[0],64)
        self.assertFalse(self.log.exists())
    def test_source_evidence_path_escape_rejected(self):
        p,e=self.start(working_files=['../../outside']);self.assertEqual(self.finish(p,e,input='')[0],64);self.assertFalse(self.log.exists())

    def test_aux_failure_stops_further_workload(self):
        p,e=self.ready();self.plan.unlink();marker=self.b/'unrecorded-second-command'
        self.command(p,'first',[sys.executable,'-c','pass'])
        self.command(p,'second',[sys.executable,'-c','from pathlib import Path;Path('+repr(str(marker))+').write_text("unsafe continuation")'])
        code,r=self.finish(p,e);self.assertEqual(code,74);self.assertFalse(marker.exists());self.assertTrue(r['metadata']['cleanup_verified'])

    def test_legacy_history_preserved_before_metadata_normalization(self):
        raw=json.dumps({'legacy':'header'},indent=2)+'\n'+json.dumps({'event':'RUNTIME_RELEASED','cleanup_verified':True})+'\n'
        self.lock.write_text(raw);p,e=self.ready();self.assertEqual((e/'prior-custody-metadata.txt').read_text(),raw);self.assertEqual(self.finish(p,e)[0],0)


    def test_adoption_preflight_refusal_preserves_clean_custody_and_next_owner(self):
        prior=self.lock.read_bytes();self.behave(ps_out='foreign-collision\n')
        p,e=self.start();code,r=self.finish(p,e,input='');self.assertEqual(code,76)
        self.assertEqual(self.lock.read_bytes(),prior);self.assertNotIn('down',r['fake_docker_calls'])
        self.assertEqual(json.loads((e/'preflight-refused.json').read_text())['event'],'PREFLIGHT_REFUSED')
        self.behave();q,qe=self.ready();self.assertEqual(self.finish(q,qe)[0],0)

    def test_adoption_unknown_inventory_preserves_prior_custody(self):
        prior=self.lock.read_bytes();self.behave(net_rc=1)
        p,e=self.start();self.assertEqual(self.finish(p,e,input='')[0],76)
        self.assertEqual(self.lock.read_bytes(),prior);self.assertNotIn('down',self.log.read_text())

    def test_adoption_preexisting_volume_is_not_deleted_or_poisoned(self):
        prior=self.lock.read_bytes();self.behave(volume_out='preexisting-owned-name\n')
        p,e=self.start();self.assertEqual(self.finish(p,e,input='')[0],76)
        self.assertEqual(self.lock.read_bytes(),prior);self.assertNotIn('down',self.log.read_text())

    def test_adoption_remaining_labelled_volume_quarantines_next_workload(self):
        p,e=self.ready();self.behave(volume_out='owned-leftover\n')
        code,r=self.finish(p,e);self.assertEqual(code,76);self.assertFalse(r['metadata']['cleanup_verified'])
        calls=self.log.read_text();q,qe=self.start();self.assertEqual(self.finish(q,qe,input='')[0],76)
        self.assertEqual(self.log.read_text(),calls);self.assertNotIn('prune',calls);self.assertNotIn('"rm"',calls)

    def test_adoption_explicit_external_volume_reconciled_without_deletion(self):
        volume='aud018fixture-kafka-data';p,e=self.ready(owned_volumes=[volume])
        self.behave(volume_outputs={'name=^'+m.re.escape(volume)+'$':volume+'\n'})
        code,r=self.finish(p,e);self.assertEqual(code,76);self.assertTrue(any(row[-1]=='name=^'+m.re.escape(volume)+'$' for row in map(json.loads,r['fake_docker_calls'].splitlines())))
        self.assertNotIn('"rm"',r['fake_docker_calls'])
        inventory=json.loads((e/'cleanup-volume-0.json').read_text());self.assertEqual(inventory['exit'],0)
        self.assertEqual((e/'cleanup-volume-0.stdout').read_text(),volume+'\n')

    def test_adoption_volume_inventory_failure_is_incomplete(self):
        p,e=self.ready();self.behave(volume_rc=1);self.assertEqual(self.finish(p,e)[0],76)
        self.assertFalse(json.loads(self.lock.read_text())['cleanup_verified'])

    def test_adoption_configuration_requires_explicit_canonical_identity(self):
        for key in ['lock','expected_inode','expected_device']:
            f,e=self.config();config=json.loads(f.read_text());del config[key]
            with self.assertRaises(ValueError):m.Owner(config,True)
        self.assertFalse(self.log.exists())

    def test_adoption_wrong_device_fails_before_resource_commands(self):
        p,e=self.start(expected_device=self.lock.stat().st_dev+1)
        self.assertNotEqual(self.finish(p,e,input='')[0],0);self.assertFalse(self.log.exists())

    def test_adoption_invalid_volume_scope_is_configuration_error(self):
        for volumes in [['foreign'],['aud018fixture-a','aud018fixture-a'],['aud018fixture-.*']]:
            p,e=self.start(owned_volumes=volumes);self.assertEqual(self.finish(p,e,input='')[0],64)
        self.assertFalse(self.log.exists())

    def test_adoption_legacy_free_without_verified_cleanup_is_hold_and_unchanged(self):
        self.lock.write_text(json.dumps({'status':'FREE','owner':'legacy CUR014'})+'\n');prior=self.lock.read_bytes()
        p,e=self.start();self.assertEqual(self.finish(p,e,input='')[0],76)
        self.assertEqual(self.lock.read_bytes(),prior);self.assertFalse(self.log.exists())

    def test_adoption_inherited_context_verifies_without_nested_acquisition(self):
        p,e=self.ready();self.command(p,'context',[sys.executable,'-B',str(SOURCE),'--check-context','--root',str(self.root)])
        self.assertEqual(self.finish(p,e)[0],0)
        calls=[json.loads(x) for x in self.log.read_text().splitlines()]
        self.assertEqual(sum(x[:2]==['ps','-aq'] for x in calls),3)
        journal=[json.loads(x) for x in (e/'runtime-journal.jsonl').read_text().splitlines()]
        self.assertEqual(sum(x['event']=='RUNTIME_ACQUIRED' for x in journal),1)

    def test_adoption_nested_acquisition_is_rejected(self):
        p,e=self.ready();self.command(p,'nested',[sys.executable,'-B',str(SOURCE),'--config',str(self.b/'does-not-exist')])
        self.assertEqual(self.finish(p,e)[0],64);self.assertTrue(json.loads(self.lock.read_text())['cleanup_verified'])

    def test_adoption_separate_open_descriptor_cannot_impersonate_inherited_lock(self):
        p,e=self.ready()
        body="import os,json,subprocess,sys;from pathlib import Path;c=json.loads(os.environ['PLATFORM_RUNTIME_CONTEXT']);fd=os.open(c['lock'],os.O_RDWR);c['fd']=fd;os.environ['PLATFORM_RUNTIME_CONTEXT']=json.dumps(c);sys.exit(subprocess.call([sys.executable,'-B',"+repr(str(SOURCE))+",'--check-context','--root',c['root']],pass_fds=(fd,)))"
        self.command(p,'wrong-descriptor',[sys.executable,'-c',body]);self.assertEqual(self.finish(p,e)[0],64)

    def test_adoption_context_project_tampering_rejected(self):
        p,e=self.ready()
        body="import os;os.environ['COMPOSE_PROJECT_NAME']='foreign';os.execv("+repr(sys.executable)+",["+repr(sys.executable)+",'-B',"+repr(str(SOURCE))+",'--check-context','--root',"+repr(str(self.root))+"])"
        self.command(p,'tamper',[sys.executable,'-c',body]);self.assertEqual(self.finish(p,e)[0],64)

    def test_adoption_platform_mutator_refuses_without_context(self):
        env=self.env.copy();env.pop('PLATFORM_RUNTIME_CONTEXT',None)
        q=subprocess.run(['bash',str(SOURCE.parent/'platform.sh'),'dev-up'],env=env,text=True,capture_output=True)
        self.assertEqual(q.returncode,64);self.assertFalse(self.log.exists())

    def test_adoption_platform_mutator_reuses_context_and_pins_make_binding(self):
        make=self.bin/'make';marker=self.b/'make-args'
        make.write_text('#!/bin/sh\nprintf "%s\\n" "$@" > '+str(marker)+'\n');make.chmod(0o755)
        p,e=self.ready(root=str(SOURCE.parents[1]),working_files=[])
        self.command(p,'platform',['bash',str(SOURCE.parent/'platform.sh'),'dev-up'])
        self.assertEqual(self.finish(p,e)[0],0)
        self.assertEqual(marker.read_text().splitlines(),['dev-up','COMPOSE_PROJECT_NAME=aud018fixture','COMPOSE_FILE='+str(self.compose)])

    def test_adoption_readonly_platform_command_remains_unguarded(self):
        make=self.bin/'make';marker=self.b/'make-help'
        make.write_text('#!/bin/sh\nprintf "%s\\n" "$@" > '+str(marker)+'\n');make.chmod(0o755)
        env=self.env.copy();env.pop('PLATFORM_RUNTIME_CONTEXT',None)
        q=subprocess.run(['bash',str(SOURCE.parent/'platform.sh'),'help'],env=env,capture_output=True,text=True)
        self.assertEqual(q.returncode,0);self.assertEqual(marker.read_text(),'help\n');self.assertFalse(self.log.exists())

    def test_adoption_isolated_entrypoint_refuses_before_creating_run_directory(self):
        run=self.b/'new-run';env=dict(self.env,PLATFORM_E2E_RUN_DIR=str(run));env.pop('PLATFORM_RUNTIME_CONTEXT',None)
        q=subprocess.run(['bash',str(SOURCE.parents[1]/'tests/agent-runtime-e2e/run-isolated.sh')],env=env,capture_output=True,text=True)
        self.assertEqual(q.returncode,64);self.assertFalse(run.exists());self.assertFalse(self.log.exists())

    def test_adoption_isolated_entrypoint_refuses_mismatched_compose_before_mutation(self):
        run=self.b/'new-run';p,e=self.ready(root=str(SOURCE.parents[1]),working_files=[])
        body="import os;os.environ['PLATFORM_E2E_RUN_DIR']="+repr(str(run))+";os.execv('/bin/bash',['bash',"+repr(str(SOURCE.parents[1]/'tests/agent-runtime-e2e/run-isolated.sh'))+"])"
        self.command(p,'e2e-binding',[sys.executable,'-c',body]);self.assertEqual(self.finish(p,e)[0],1)
        self.assertFalse(run.exists())

    def test_adoption_default_receipts_are_outside_repository(self):
        self.assertFalse(RECEIPTS.resolve().is_relative_to(SOURCE.parents[1]))
        self.assertEqual(SOURCE.resolve(),HERE.parents[1]/'scripts/runtime_owner.py')


    def test_adoption_anonymous_mount_reconciled_after_container_removal(self):
        p,e=self.ready();cid='a'*64;volume='b'*64
        obj={'Id':cid,'Config':{'Labels':{'com.docker.compose.project':'aud018fixture'}},'Mounts':[{'Type':'volume','Name':volume}]}
        self.behave(ps_out=cid+'\n',inspect_out=json.dumps([obj]),down_clear_ps=True,
                    volume_outputs={'name=^'+volume+'$':volume+'\n'})
        code,r=self.finish(p,e);self.assertEqual(code,76)
        self.assertEqual((e/'cleanup-containers.stdout').read_text(),'')
        self.assertEqual((e/'cleanup-volume-0.stdout').read_text(),volume+'\n')
        self.assertNotIn('"rm"',r['fake_docker_calls']);self.assertFalse(r['metadata']['cleanup_verified'])

    def test_adoption_unverified_mount_inventory_cannot_claim_cleanup(self):
        p,e=self.ready();cid='a'*64
        self.behave(ps_out=cid+'\n',inspect_out='[]',down_clear_ps=True)
        code,r=self.finish(p,e);self.assertEqual(code,76);self.assertFalse(r['metadata']['cleanup_verified'])

if __name__=='__main__':unittest.main(verbosity=2)
