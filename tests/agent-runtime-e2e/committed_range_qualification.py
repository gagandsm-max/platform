#!/usr/bin/env python3
"""Actual Kafka qualification of the admitted finite committed-range observer.

Uses the already-running owned broker, four discovered partitions and the same
pinned Java fixture/classes as the runtime observer. No compiler in the broker,
new dependency, secondary broker or host project runtime is needed.
"""
import argparse
import json
import selectors
import subprocess
from pathlib import Path
from committed_range_observer import observe,install
from kafka_observation_boundary import count_identity_matches,prove_stable_committed_ceiling,reconcile_inventories,KafkaObsError


def run_live(args):
    E=Path(args.evidence);E.mkdir(parents=True,exist_ok=True);container=args.container;ledger=[]
    def command(argv):
        r=subprocess.run(argv,capture_output=True,text=True,timeout=60);ledger.append({'argv':argv,'exit':r.returncode,'stdout':r.stdout,'stderr':r.stderr});(E/'commands.json').write_text(json.dumps(ledger,indent=2)+'\n')
        if r.returncode:raise RuntimeError('qualification command failed: '+r.stderr[-500:])
        return r.stdout
    command(['docker','exec',container,'/opt/kafka/bin/kafka-topics.sh','--bootstrap-server',args.bootstrap,'--create','--topic',args.topic,'--partitions','4','--replication-factor','1'])
    dest,manifest=install(container)
    def fixture(mode):return ['docker','exec','-i',container,'java','-Xmx128m','-Dlog4j.configuration=file:/opt/kafka/config/tools-log4j.properties','-cp',dest+':/opt/kafka/libs/*','KafkaCommittedRangeFixture',args.bootstrap,args.topic,mode]
    def start(mode):
        err=(E/(mode+'.stderr')).open('w');p=subprocess.Popen(fixture(mode),stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=err,text=True);err.close()
        selector=selectors.DefaultSelector();selector.register(p.stdout,selectors.EVENT_READ)
        if not selector.select(35):p.stdin.close();raise RuntimeError(mode+' producer readiness timeout')
        ready=p.stdout.readline();selector.close();(E/(mode+'.ready')).write_text(ready)
        if ready.strip()!='READY':p.stdin.close();raise RuntimeError(mode+' producer not ready: '+ready)
        return p
    start_bound,_=observe(container,args.topic,evidence=E,claim='presence',mode='snapshot')
    assert len(start_bound['partitions'])==4
    assert all(p['upper']==0 for p in start_bound['partitions'])
    command(fixture('setup'))
    opened=start('open');stream=None
    try:
        command(fixture('after-open'));stream=start('continuous')
        first,records=observe(container,args.topic,start_bound,E,claim='presence')
        assert opened.poll() is None and stream.poll() is None
        assert first['partitions'][1]['upper']<first['partitions'][1]['high_watermark']
        assert first['partitions'][3]['upper']==0 and first['partitions'][3]['count']==0
        payloads=[r['payload'] for r in records]
        assert count_identity_matches(payloads,'int08.target')==2
        assert count_identity_matches(payloads,'int08.aborted')==0
        assert count_identity_matches(payloads,'int08.open_aborted')==0
        assert count_identity_matches(payloads,'int08.after_open')==0 # hidden behind known open transaction, no global absence claim
        assert count_identity_matches(payloads,'int08.target.extra')==1
        # Negative exact-count/absence mode must expose the unresolved partition.
        try:observe(container,args.topic,start_bound,E,claim='settled')
        except Exception as exc:
            assert 'KAFKA_OBS_UNRESOLVED_TRANSACTION' in str(exc),str(exc)
            (E/'unresolved-negative.txt').write_text(str(exc)+'\n')
        else:raise AssertionError('unresolved coverage incorrectly accepted')
        opened.stdin.write('abort\n');opened.stdin.flush();opened.stdin.close();openout=opened.stdout.read();assert opened.wait(timeout=30)==0;assert 'OPEN_ABORT_COMPLETE' in openout;(E/'open-complete.stdout').write_text(openout)
        second,after=observe(container,args.topic,start_bound,E,claim='presence')
        assert stream.poll() is None
        lines=[r['payload'] for r in after]
        assert count_identity_matches(lines,'int08.target')==2
        assert count_identity_matches(lines,'int08.aborted')==0
        assert count_identity_matches(lines,'int08.open_aborted')==0
        assert count_identity_matches(lines,'int08.after_open')==1
        assert second['partitions'][1]['upper']>first['partitions'][1]['upper']
        assert second['partitions'][2]['upper']>first['partitions'][2]['upper']
        # Same original lower, later post-operation upper: replay counts unchanged.
        assert [p['lower'] for p in first['partitions']]==[p['lower'] for p in second['partitions']]
        assert count_identity_matches(lines,'"agentId":"int08-agent"')>=3
        assert count_identity_matches(lines,'int08.target.ex')==0
        assert first['partitions'][0]['upper']-first['partitions'][0]['lower']>first['partitions'][0]['count']
        # Preserve the original legacy moving-ceiling negative, using actual captures.
        try:prove_stable_committed_ceiling({p['partition']:p['upper'] for p in first['partitions']}, {p['partition']:p['upper'] for p in second['partitions']})
        except KafkaObsError as exc:(E/'legacy-moving-ceiling-negative.txt').write_text(str(exc)+'\n')
        else:raise AssertionError('legacy moving ceiling incorrectly accepted')
        actual={p['partition']:(args.topic,p['upper']) for p in first['partitions']}
        try:reconcile_inventories(dict(list(actual.items())[:-1]),actual)
        except KafkaObsError as exc:(E/'incomplete-inventory-negative.txt').write_text(str(exc)+'\n')
        else:raise AssertionError('missing partition incorrectly accepted')
        result={'state':'PASS_CANDIDATE','partitions':4,'target_exact_count':2,'aborted_payload_count':0,'empty_partition_complete':True,'open_transaction_excluded':True,'unresolved_settled_mode_rejected':True,'after_abort_record_visible':True,'same_lower_replay_count_preserved':True,'producer_active_during_both_completed_observations':True,'first_completion':first,'second_completion':second,'scope':'Actual broker evidence; per-partition intervals, no globally atomic snapshot or formal acceptance'}
        (E/'results.json').write_text(json.dumps(result,indent=2)+'\n')
        print('INT08_ACTUAL_KAFKA_QUALIFICATION_PASS',flush=True)
    finally:
        for name,p in [('open',opened),('continuous',stream)]:
            if p is None:continue
            if p.poll() is None:
                try:p.stdin.write('stop\n');p.stdin.flush();p.stdin.close()
                except (BrokenPipeError,ValueError):pass
            try:
                text=p.stdout.read();code=p.wait(timeout=30);(E/(name+'-final.stdout')).write_text(text);(E/(name+'-exit.txt')).write_text(str(code)+'\n')
            except subprocess.TimeoutExpired:
                # Do not falsely certify cleanup; the owning deployment wrapper must remove its broker.
                (E/(name+'-cleanup-pending.txt')).write_text('Producer termination unverified; deployment cleanup required\n');raise
    return 0

if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('--container',required=True);p.add_argument('--bootstrap',default='localhost:9092');p.add_argument('--topic',default='int08-qualified');p.add_argument('--evidence',required=True);p.add_argument('--idle-ms',type=int,default=8000);args=p.parse_args();raise SystemExit(run_live(args))
