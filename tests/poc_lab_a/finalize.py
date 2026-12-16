#!/usr/bin/env python3
"""Bind provisional case assertions to the ACTUAL outer launcher exit and bytes.

Run after the launcher process finishes, in a pinned socket-free toolchain. A
partial/failed batch or failed guard custody cannot produce a qualifying PASS.
"""
import argparse
import hashlib
import json
from pathlib import Path
import re
import stat

AREAS={'DEP':3,'ENR':4,'SEC':6,'PRV':5,'DSC':5,'SNM':14}
WORKBOOK_SHA='c65302cd3799c925862d655d86ca3b3665251f9c9b8b882a23185cc7307c2fc6'


def read(path):
    info=path.lstat()
    if not stat.S_ISREG(info.st_mode) or info.st_nlink!=1 or info.st_size>2*1024*1024:
        raise ValueError('evidence file is not bounded, singly-linked regular data')
    return path.read_bytes()


def finalize(launcher,result_root):
    parent=json.loads(read(launcher/'receipt.json'))
    command=json.loads(read(launcher/'command.json'))
    out,err=read(launcher/'stdout.txt'),read(launcher/'stderr.txt')
    digest=hashlib.sha256(out+err).hexdigest()
    if (not isinstance(command,list) or not command or not all(isinstance(arg,str) for arg in command)
            or command!=parent['command'] or digest!=parent['output_sha256'] or type(parent['exit_code']) is not int):
        raise ValueError('launcher command/output/exit receipt is inconsistent')
    for key in ('candidate_commit','candidate_tree'):
        if re.fullmatch('[0-9a-f]{40}',parent[key]) is None:
            raise ValueError('launcher source identity is incomplete')
    results=json.loads(out).get('results')
    if not isinstance(results,list) or not results:
        raise ValueError('launcher did not emit provisional case results')
    closed=[];seen=set()
    for row in results:
        path=Path(row['evidence']).resolve()
        if not path.is_relative_to(result_root.resolve()) or path==result_root.resolve():
            raise ValueError('case result path leaves its admitted evidence root')
        case=json.loads(read(path/'case-result.json'))
        case_id=case['test_or_job_id']
        match=re.fullmatch(r'POC-(DEP|ENR|SEC|PRV|DSC|SNM)-([0-9]{2})',case_id)
        if (match is None or not 1<=int(match[2])<=AREAS[match[1]] or case_id in seen
                or case['workbook_sha256']!=WORKBOOK_SHA):
            raise ValueError('invalid or duplicate case identity')
        seen.add(case_id)
        if row['test_id']!=case_id or path.parent.name!=case['stage'] or path.parent.parent.name!=case_id:
            raise ValueError('case path/identity/stage mismatch')
        if case['stage'] not in ('DEV_TEST','INTEG_TEST'):
            raise ValueError('this author-run finalizer cannot grant VERIFY')
        for line in read(path/'RESULT_SHA256SUMS').decode().splitlines():
            expected,name=line.split('  ',1)
            if '/' in name or name in ('','..') or hashlib.sha256(read(path/name)).hexdigest()!=expected:
                raise ValueError('provisional case evidence digest mismatch')
        if any(case[key]!=parent[key] for key in ('candidate_commit','candidate_tree')):
            raise ValueError('launcher and case source identities differ')
        if (hashlib.sha256(read(path/'case-stdout.txt')+read(path/'case-stderr.txt')).hexdigest()
                !=case['case_output_sha256']):
            raise ValueError('case assertion output digest mismatch')
        assertion=case['assertion_outcome']
        reason=case['reason']
        if (assertion=='PASS' and parent['exit_code']==0 and parent.get('source_unchanged') is True
                and case.get('guard_custody_completed') is True
                and not (case['stage']=='INTEG_TEST' and case['dirty_checkout'])):
            outcome='PASS'
        elif assertion=='FAIL':
            outcome='FAIL'
        else:
            outcome='BLOCKED'
            if assertion=='PASS':reason='assertions passed, but overall launcher/custody did not qualify'
        receipt={key:case[key] for key in ('test_or_job_id','candidate_commit','candidate_tree',
                 'expected_outcome','executor_family','code_author_family','independent','stage',
                 'dirty_checkout','workbook_sha256')}
        receipt.update(receipt_id=case['result_id'],command=command,cwd=parent['cwd'],
                       started_utc=parent['started_utc'],ended_utc=parent['ended_utc'],
                       case_started_utc=case['started_utc'],case_ended_utc=case['ended_utc'],
                       exit_code=parent['exit_code'],output_sha256=digest,product_outcome=outcome,
                       reason=reason,launcher_evidence=str(launcher.resolve()),
                       executor_family='codex',independent=False,
                       run_verdict={'PASS':'VERIFIED_AS_OBSERVED','FAIL':'DEFECT_FOUND','BLOCKED':'BLOCKED'}[outcome])
        # Append only: an already closed receipt is never overwritten.
        files={'receipt.json':json.dumps(receipt,indent=2).encode(),
               'command.json':json.dumps(command).encode(),'stdout.txt':out,'stderr.txt':err}
        if any((path/name).exists() for name in files):
            raise ValueError('case has already been finalized')
        for name,data in files.items():
            with (path/name).open('xb') as file:file.write(data)
            (path/name).chmod(0o600)
        with (path/'SHA256SUMS').open('x') as file:
            file.write(''.join(hashlib.sha256(read(p)).hexdigest()+'  '+p.name+'\n'
                       for p in sorted(path.iterdir()) if p.is_file() and p.name!='SHA256SUMS'))
        closed.append({'test_id':case_id,'product_outcome':outcome,'evidence':str(path)})
    return closed


if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--launcher-evidence',type=Path,required=True)
    parser.add_argument('--result-root',type=Path,required=True)
    args=parser.parse_args()
    print(json.dumps({'finalized':finalize(args.launcher_evidence,args.result_root)},indent=2))
