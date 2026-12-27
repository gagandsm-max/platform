"""Contained real same-route upload positive/negative. No parent receipt."""
import hashlib
import json
from pathlib import Path
import re
import sys
from clients import Blocked,private_file
from ingress_transport import upload,MAX_UPLOAD
from ingress_contract import CASES,validate_actual

def batch(raw):
    if not isinstance(raw,bytes) or not 0<len(raw)<=MAX_UPLOAD:raise Blocked('bounded actual synthetic batch required')
    value=json.loads(raw)
    if not isinstance(value,dict) or value.get('schemaVersion')!=1 or value.get('sensorId')!='sensor-net-01' or not isinstance(value.get('records'),list) or not value['records']:raise Blocked('actual scoped batch required')
    if not isinstance(value.get('batchId'),str) or not re.fullmatch('[A-Za-z0-9._:-]{1,128}',value['batchId']):raise Blocked('bounded actual batch id required')
    if any(type(value.get(k)) is not int for k in ('firstSequence','lastSequence')) or not 1<=value['firstSequence']<=value['lastSequence']:raise Blocked('actual sequence interval required')
    return value

def assess(case,positive_raw,negative_raw,positive,negative):
    if case not in CASES:raise Blocked('fixed ingress case required')
    pos,neg=batch(positive_raw),batch(negative_raw)
    if pos['batchId']==neg['batchId']:raise Blocked('distinct positive/negative batch ids required')
    if not isinstance(positive,dict) or positive.get('status')!=200 or not isinstance(positive.get('body'),bytes):raise Blocked('same-route valid enrolled positive required')
    ack=json.loads(positive['body'])
    if (not isinstance(ack,dict) or ack.get('status')!='ACCEPTED' or ack.get('sensor_identity')!='sensor-net-01'
            or type(ack.get('accepted_through_sequence')) is not int or ack['accepted_through_sequence']<pos['lastSequence']):raise Blocked('Core ACK does not cover actual scoped batch')
    status,alert=0,0
    if isinstance(negative,dict) and type(negative.get('status')) is int and negative['status'] in (401,403):status=negative['status']
    elif isinstance(negative,dict) and set(negative)=={'tls_server_alert'}:
        expected={'POC-ENR-02':'TLSV1_ALERT_UNKNOWN_CA','POC-ENR-03':'SSLV3_ALERT_CERTIFICATE_EXPIRED'}.get(case)
        if expected is None or negative['tls_server_alert']!=expected:raise Blocked('case-appropriate peer certificate alert required')
        alert=1 if case=='POC-ENR-02' else 2
    else:raise Blocked('actual HTTP denial or exact peer alert required')
    sha=lambda raw:hashlib.sha256(raw).hexdigest()
    return validate_actual({'positive_http_status':200,'acknowledged_through_sequence':ack['accepted_through_sequence'],
        'denial_http_status':status,'peer_alert_code':alert,'positive_payload_sha256':sha(positive_raw),
        'negative_payload_sha256':sha(negative_raw),'positive_ack_sha256':sha(positive['body'])})

def evaluate(envelope):
    if not isinstance(envelope,dict) or set(envelope)!= {'mode','payload'} or envelope['mode']!='ingress-case' or not isinstance(envelope['payload'],dict) or set(envelope['payload'])!= {'case'}:raise Blocked('fixed ingress envelope required')
    case=envelope['payload']['case']
    if case not in CASES:raise Blocked('fixed case required')
    raw=[]
    for name in ('positive','negative'):
        with private_file(Path('/poc/'+name+'.json')).open('rb') as stream:
            raw.append(stream.read(MAX_UPLOAD+1))
    pos,neg=[batch(value) for value in raw]
    if pos['batchId']==neg['batchId']:raise Blocked('distinct batch ids required')
    positive=upload(raw[0],'/poc/ca.crt','/poc/positive.crt','/poc/positive.key',idempotency_key=pos['batchId'])
    # A failed positive cannot be masked by a successful denial.
    if positive.get('status')!=200:raise Blocked('actual enrolled positive rejected; no admission bypass')
    negative=upload(raw[1],'/poc/ca.crt','/poc/negative.crt','/poc/negative.key',idempotency_key=neg['batchId'])
    return assess(case,raw[0],raw[1],positive,negative)

def main():
    try:
        raw=sys.stdin.buffer.read(4097)
        if len(raw)>4096:raise Blocked('input bound')
        print(json.dumps({'assertion':'PASS','actual':evaluate(json.loads(raw))}));return 0
    except Exception:
        print(json.dumps({'assertion':'FAIL','reason':'ingress capture blocked; private details suppressed'}));return 1
if __name__=='__main__':raise SystemExit(main())
