#!/usr/bin/env python3
"""Test-only bounded observer using Kafka 3.8 client jars and staged Java21 classes.

PLATFORM_KAFKA_OBSERVER_CLASSES points to an approved Compose-compiled directory
with build.json binding Java source, class digests and kafka-clients-3.8.0.jar.
No group joins/offset commits, host runtimes, auto resets or producer suspension.
Stdout is emitted only after a complete validated receipt. Raw protocol, stderr,
commands and receipt remain in the owned evidence directory on every attempt.
"""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time
from kafka_observation_boundary import KafkaObsError,parse_record,prove_completed_range

HERE=Path(__file__).resolve().parent

def strict_json(text):
    def pairs(items):
        result={}
        for k,v in items:
            if k in result:raise KafkaObsError('KAFKA_OBS_DUPLICATE_PROTOCOL_KEY')
            result[k]=v
        return result
    return json.loads(text,object_pairs_hook=pairs,parse_constant=lambda x:(_ for _ in ()).throw(ValueError(x)))

def install(container):
    classes=Path(os.environ['PLATFORM_KAFKA_OBSERVER_CLASSES']).resolve()
    manifest=strict_json((classes/'build.json').read_text())
    source=hashlib.sha256((HERE/'KafkaCommittedRange.java').read_bytes()).hexdigest()
    if manifest['source_sha256']!=source or manifest['kafka_client']!='kafka-clients-3.8.0.jar':raise KafkaObsError('KAFKA_OBS_STALE_OBSERVER_BUILD')
    prefix=container.removesuffix('-kafka')
    if prefix==container or not prefix.startswith(('agent-e2e-','codexint08')):raise KafkaObsError('KAFKA_OBS_FOREIGN_CONTAINER')
    result=subprocess.run(['docker','inspect','--format','{{json .Config.Labels}}',container],capture_output=True,text=True,timeout=10)
    if result.returncode or strict_json(result.stdout).get('com.docker.compose.project')!=prefix:raise KafkaObsError('KAFKA_OBS_FOREIGN_CONTAINER')
    dest='/tmp/amrudai-committed-observer-'+source[:20]
    for name,digest in manifest['classes'].items():
        if '/' in name or not name.startswith('KafkaCommittedRange') or not name.endswith('.class'):raise KafkaObsError('KAFKA_OBS_BUILD_PATH')
        if hashlib.sha256((classes/name).read_bytes()).hexdigest()!=digest:raise KafkaObsError('KAFKA_OBS_CLASS_DIGEST')
    # Idempotent install inside the proven disposable broker only.
    result=subprocess.run(['docker','exec',container,'test','-f',dest+'/KafkaCommittedRange.class'],capture_output=True,timeout=10)
    if result.returncode:
        subprocess.run(['docker','exec',container,'mkdir','-p',dest],check=True,capture_output=True,timeout=10)
        for name in manifest['classes']:subprocess.run(['docker','cp',str(classes/name),container+':'+dest+'/'+name],check=True,capture_output=True,timeout=10)
    verify=['docker','exec',container,'sha256sum','/opt/kafka/libs/kafka-clients-3.8.0.jar',*[dest+'/'+n for n in manifest['classes']]]
    checked=subprocess.run(verify,capture_output=True,text=True,timeout=10)
    expected={'/opt/kafka/libs/kafka-clients-3.8.0.jar':manifest['kafka_client_sha256'],**{dest+'/'+n:h for n,h in manifest['classes'].items()}}
    actual={line.split(None,1)[1].strip():line.split(None,1)[0] for line in checked.stdout.splitlines()}
    if checked.returncode or actual!=expected:raise KafkaObsError('KAFKA_OBS_CONSUMED_CLASS_OR_CLIENT_DIGEST')
    return dest,manifest

def validate_protocol(text,mode,lower=None):
    events=[strict_json(l) for l in text.splitlines() if l.strip()]
    if not events or events[-1].get('kind')!='complete' or any(e.get('kind')!='record' for e in events[:-1]):raise KafkaObsError('KAFKA_OBS_MISSING_OR_DUPLICATE_COMPLETION')
    receipt=events[-1];records=[]
    if receipt.get('mode')!=mode:raise KafkaObsError('KAFKA_OBS_MODE_MISMATCH')
    for e in events[:-1]:
        payload=base64.b64decode(e['value'],validate=True).decode('utf-8',errors='strict')
        parse_record(payload)
        records.append({'partition':e['partition'],'offset':e['offset'],'payload':payload,'key_base64':e['key']})
    prove_completed_range(receipt,records)
    if lower:
        if receipt['topic']!=lower['topic'] or receipt['topic_id']!=lower['topic_id']:raise KafkaObsError('KAFKA_OBS_TOPIC_ID_CHANGED')
        want={p['partition']:p['upper'] for p in lower['partitions']}
        got={p['partition']:p['lower'] for p in receipt['partitions']}
        if want!=got:raise KafkaObsError('KAFKA_OBS_LOWER_BOUNDARY_CHANGED')
    return receipt,records

def observe(container,topic='telemetry.numeric.v1',lower=None,evidence=None,claim='settled',mode='observe'):
    root=Path(evidence or os.environ.get('PLATFORM_E2E_RUN_DIR','/tmp'))/'committed-ranges';root.mkdir(parents=True,exist_ok=True)
    run=Path(tempfile.mkdtemp(prefix='range-',dir=root));argv=[];start=time.time()
    try:
        dest,manifest=install(container)
        if lower is not None and isinstance(lower,(str,Path)):lower=strict_json(Path(lower).read_text())
        vector=','.join(str(p['partition'])+'='+str(p['upper']) for p in lower['partitions']) if lower else '-'
        argv=['docker','exec',container,'java','-Xmx128m','-Dlog4j.configuration=file:/opt/kafka/config/tools-log4j.properties','-cp',dest+':/opt/kafka/libs/*','KafkaCommittedRange',mode,'localhost:9092',topic,lower['topic_id'] if lower else '-',vector,claim]
        try:r=subprocess.run(argv,capture_output=True,text=True,timeout=65)
        except subprocess.TimeoutExpired as exc:
            (run/'protocol.stdout').write_text((exc.stdout or b'').decode(errors='replace') if isinstance(exc.stdout,bytes) else exc.stdout or '')
            raise KafkaObsError('KAFKA_OBS_TIMEOUT_INCOMPLETE') from exc
        (run/'protocol.stdout').write_text(r.stdout);(run/'consumer.stderr').write_text(r.stderr)
        if r.returncode:raise KafkaObsError('KAFKA_OBS_CONSUMER_FAILED '+r.stderr[-1200:])
        receipt,records=validate_protocol(r.stdout,mode,lower)
        (run/'completion.json').write_text(json.dumps(receipt,indent=2)+'\n');(run/'records.json').write_text(json.dumps(records,indent=2)+'\n')
        (run/'build.json').write_text(json.dumps(manifest,indent=2)+'\n')
        return receipt,records
    except Exception as exc:
        (run/'inconclusive.json').write_text(json.dumps({'error':str(exc),'state':'INCONCLUSIVE_TEST'},indent=2)+'\n');raise
    finally:
        (run/'command.json').write_text(json.dumps({'argv':argv,'start_epoch':start,'finish_epoch':time.time(),'claim':claim,'mode':mode,'lower':lower},indent=2)+'\n')

def main():
    p=argparse.ArgumentParser();p.add_argument('mode',choices=['snapshot','observe']);p.add_argument('--container',required=True);p.add_argument('--topic',default='telemetry.numeric.v1');p.add_argument('--lower');p.add_argument('--evidence',required=True);p.add_argument('--claim',choices=['presence','settled'],default='settled');a=p.parse_args()
    receipt,records=observe(a.container,a.topic,a.lower,a.evidence,a.claim,a.mode)
    if a.mode=='snapshot':print(json.dumps(receipt,separators=(',',':')))
    else:
        for r in records:print(r['payload'])

if __name__=='__main__':
    try:main()
    except Exception as exc:print(str(exc),file=sys.stderr);sys.exit(2)
