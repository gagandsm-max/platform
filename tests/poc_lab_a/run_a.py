#!/usr/bin/env python3
"""Builder A case runner. Default is blocked Stage A; --plan never runs a case."""
import argparse
from contextlib import redirect_stdout, redirect_stderr
from datetime import datetime, timezone
import hashlib
import io
import json
from pathlib import Path
import subprocess
import sys

REPO=Path(__file__).resolve().parents[2]
sys.path.insert(0,str(REPO/'tests/poc_lab'))
from packet import load
from runtime import admitted_session
from guard import Refused
from clients import Blocked
from host_controller import SUPPORTED, run_case
from checks import CHECKS
from sec03_preparation import preparation_status
from no_admission import preparation as no_admission_preparation

WORKBOOK_SHA='c65302cd3799c925862d655d86ca3b3665251f9c9b8b882a23185cc7307c2fc6'


def utc():return datetime.now(timezone.utc).isoformat()


def contract(path):
    if path.stat().st_size>8*1024*1024 or hashlib.sha256(path.read_bytes()).hexdigest()!=WORKBOOK_SHA:
        raise Blocked('workbook differs from Founder-admitted v2.2 bytes')
    return load(path)['cases']


def identity(candidate=None):
    def git(*args):return subprocess.check_output(['git',*args],cwd=REPO,text=True).strip()
    head=git('rev-parse','HEAD')
    if candidate is not None and candidate!=head:
        raise Blocked('case runner checkout does not match candidate')
    return head,git('rev-parse','HEAD^{tree}'),bool(git('status','--porcelain'))


def save(root,case,stage,source,command,started,ended,outcome,exit_code,stdout,stderr,actual=None,reason=None,custody_valid=False):
    root=root.resolve()
    if root.is_relative_to(REPO) or root.is_relative_to(Path('/home/gagan/nms')) or root.is_relative_to(Path('/home/gagan/amrudai-evidence/runtime')):
        raise Blocked('case evidence must remain outside protected/source paths')
    stamp=datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
    destination=root/case['id']/stage/stamp
    destination.mkdir(mode=0o700,parents=True,exist_ok=False)
    result={'result_id':case['id']+'-'+stamp,'test_or_job_id':case['id'],
             'candidate_commit':source[0],'candidate_tree':source[1],
             'inner_command':command,'cwd':str(REPO),'started_utc':started,'ended_utc':ended,
             'case_return_code':exit_code,'assertion_outcome':outcome,'expected_outcome':case['passing_parameters'],
             'case_output_sha256':hashlib.sha256(stdout+stderr).hexdigest(),'executor_family':'codex',
             'code_author_family':'mixed/unestablished','independent':False,'stage':stage,
             'dirty_checkout':source[2],'workbook_sha256':WORKBOOK_SHA,'reason':reason,
             'receipt_status':'NOT_FINALIZED','guard_custody_completed':custody_valid}
    files={'case-stdout.txt':stdout,'case-stderr.txt':stderr,
           'inner-command.json':json.dumps(command).encode(),
           'case-result.json':json.dumps(result,indent=2).encode(),
           'actual.json':json.dumps(actual or {},indent=2).encode()}
    for name,data in files.items():
        with (destination/name).open('xb') as file:file.write(data)
        (destination/name).chmod(0o600)
    hashes={str(path.relative_to(REPO)):hashlib.sha256(path.read_bytes()).hexdigest()
            for directory in ('tests/poc_lab_a','tests/poc_lab') for path in (REPO/directory).rglob('*.py')}
    (destination/'source-digests.json').write_text(json.dumps(hashes,indent=2)+'\n')
    (destination/'RESULT_SHA256SUMS').write_text(''.join(hashlib.sha256(path.read_bytes()).hexdigest()+'  '+path.name+'\n'
          for path in sorted(destination.iterdir()) if path.is_file()))
    return {'test_id':case['id'],'assertion_outcome':outcome,'evidence':str(destination)}


def execute(case,session,args,source,defer=False):
    started=utc();out=io.StringIO();err=io.StringIO();actual={};reason=None
    outcome,exit_code='BLOCKED',None
    with redirect_stdout(out),redirect_stderr(err):
        if case['id'] not in SUPPORTED:
            reason='full live adapter not implemented; no control or workbook credit'
        elif session is None:
            reason='Stage B not admitted; no live case executed'
        else:
            try:
                actual=run_case(session,case['id'])
                outcome,exit_code='PASS',0
            except (Blocked,Refused) as exc:
                # Our exception messages are constant boundary diagnostics, not response bodies.
                reason=str(exc)
            except AssertionError as exc:
                outcome,exit_code,reason='FAIL',1,str(exc)
            except Exception as exc:
                outcome,exit_code,reason='FAIL',1,'adapter exception class: '+type(exc).__name__
        if reason:print(reason,file=sys.stderr)
    result={'case':case,'started':started,'ended':utc(),'outcome':outcome,'exit_code':exit_code,
            'stdout':out.getvalue().encode(),'stderr':err.getvalue().encode(),'actual':actual,'reason':reason}
    return result if defer else persist(result,args,source)


def persist(result,args,source,custody_stdout=b'',custody_stderr=b'',custody_failed=False,custody_valid=False):
    if custody_failed:
        result={**result,'outcome':'BLOCKED','exit_code':2,
                'actual':{**result['actual'],'intermediate_assertion_outcome':result['outcome'],
                          'intermediate_reason':result['reason']},
                'reason':'guard admission/startup/cleanup failed; intermediate assertions cannot qualify'}
    # Successful case assertions are committed only after guarded cleanup and
    # residual checks succeed. Preserve the custody output in every case bundle.
    return save(args.evidence_root,result['case'],args.stage,source,[sys.executable,*sys.argv],
                result['started'],utc(),result['outcome'],result['exit_code'],
                result['stdout']+custody_stdout,result['stderr']+custody_stderr,
                result['actual'],result['reason'],custody_valid=custody_valid and not custody_failed)


def live_batch(cases,args,source):
    pending=[];out=io.StringIO();err=io.StringIO();failed=False
    with redirect_stdout(out),redirect_stderr(err):
        try:
            with admitted_session(project='poc-lab',run=args.run,config=args.config,
                                  private_root=args.private_root,candidate=args.candidate,
                                  approval_comment=args.approval_comment) as session:
                for case in cases:
                    pending.append(execute(case,session,args,source,defer=True))
        except BaseException as exc:
            failed=True
            print('guard custody failed: '+type(exc).__name__,file=sys.stderr)
    finished={result['case']['id'] for result in pending}
    pending += [execute(case,None,args,source,defer=True) for case in cases if case['id'] not in finished]
    return [persist(result,args,source,out.getvalue().encode(),err.getvalue().encode(),failed,not failed)
            for result in pending]


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--workbook',type=Path,required=True)
    parser.add_argument('--evidence-root',type=Path,required=True)
    parser.add_argument('--test-id',default='all')
    parser.add_argument('--stage',choices=('DEV_TEST','INTEG_TEST'),default='DEV_TEST')
    parser.add_argument('--candidate')
    parser.add_argument('--plan',action='store_true')
    parser.add_argument('--live',action='store_true')
    parser.add_argument('--run')
    parser.add_argument('--config',type=Path)
    parser.add_argument('--private-root',type=Path)
    parser.add_argument('--approval-comment',type=int)
    args=parser.parse_args()
    if args.live:
        print('BLOCKED: Lead7696110961 requires host guard / container assertions separation; this prepared live entry remains disabled pending that integration',file=sys.stderr)
        return 2
    try:
        cases=contract(args.workbook)
        if args.test_id!='all':
            cases=[case for case in cases if case['id']==args.test_id]
            if not cases:raise Blocked('test ID is outside Builder A scope')
        if args.plan:
            print(json.dumps({'mode':'PLAN_ONLY','workbook_sha256':WORKBOOK_SHA,
                  'cases':[{'id':case['id'],'area':case['area'],'level':case['level'],
                            'live_adapter':False,'legacy_definition_present':case['id'] in CHECKS,
                            'partial_preparation':preparation_status() if case['id']=='POC-SEC-03' else
                                next((row for row in no_admission_preparation() if row['id']==case['id']),None),
                            'product_outcome':'NOT_RUN'} for case in cases]},indent=2))
            return 0
        if args.stage=='INTEG_TEST' and not args.candidate:
            raise Blocked('INTEG_TEST requires the named frozen candidate')
        source=identity(args.candidate)
        if not args.live:
            results=[execute(case,None,args,source) for case in cases]
        else:
            if not all((args.run,args.config,args.private_root,args.candidate,args.approval_comment)):
                raise Blocked('live cases require complete run/config/private-root/candidate/GO binding')
            if not any(case['id'] in SUPPORTED for case in cases):
                results=[execute(case,None,args,source) for case in cases]
            else:
                # Guard startup, typed faults and cleanup use ONE admission/flock.
                results=live_batch(cases,args,source)
        print(json.dumps({'results':results,'receipt_status':'NOT_FINALIZED',
                          'scope':'assertions only until actual launcher exit/output are bound; no VERIFY'},indent=2))
        if any(row['assertion_outcome']=='FAIL' for row in results):return 1
        return 0 if all(row['assertion_outcome']=='PASS' for row in results) else 2
    except (Blocked,Refused) as exc:
        print('BLOCKED: '+str(exc),file=sys.stderr)
        return 2


if __name__=='__main__':raise SystemExit(main())
