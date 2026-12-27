"""Contained fixed identity/API collection. No entry can grant host authority."""
import datetime
import hashlib
import http.cookiejar
import json
import re
import sys
from urllib.error import HTTPError
from urllib.parse import urlencode,urljoin
from urllib.request import Request
from clients import Blocked,LoginForm,UI,IDP,allowed_url
from container_transport import build_transport
from sec03_preparation import identity
from api_contract import validate_actual

TENANT='018f0e0a-0000-7000-8000-000000000001'
PREFIX='/api/v1/tenants/'+TENANT
MAX_BODY=2*1024*1024

def digest(value):
    return hashlib.sha256(json.dumps(value,sort_keys=True,separators=(',',':'),allow_nan=False).encode()).hexdigest()

def complete_items(status,body):
    if type(status) is not int or status!=200 or not isinstance(body,dict) or body.get('hasMore') is not False:
        raise Blocked('complete successful bounded page required')
    rows=body.get('items');total=body.get('total')
    if not isinstance(rows,list) or type(total) is not int or total!=len(rows) or len(rows)>500 or any(not isinstance(r,dict) for r in rows):
        raise Blocked('partial/invalid page refuses')
    return rows

class ContainedClient:
    def __init__(self):
        self.jar=http.cookiejar.CookieJar()
        self.opener=build_transport('/poc/ca.crt',self.jar)
    def request(self,method,url,data=None,headers=None):
        if not allowed_url(url):raise Blocked('fixed HTTPS origins required')
        request=Request(url,data=data,headers=headers or {},method=method)
        try:
            with self.opener.open(request,timeout=5) as response:
                status,body,final=response.status,response.read(MAX_BODY+1),response.geturl()
        except HTTPError as error:
            status,body,final=error.code,error.read(MAX_BODY+1),error.geturl()
        if len(body)>MAX_BODY or not allowed_url(final):raise Blocked('bounded same-origin response required')
        return status,body,final
    def login(self):
        from pathlib import Path
        values=json.loads(Path('/poc/logins.json').read_text())
        if values.get('tenant_id')!=TENANT or values.get('issuer')!=IDP+'/realms/platform':raise Blocked('fixed identity fixture required')
        status,body,final=self.request('GET',UI+'/browser/login')
        form=LoginForm();form.feed(body.decode())
        action=urljoin(final,form.action or '')
        if status!=200 or not final.startswith(IDP+'/realms/platform/') or form.found!=1 or not action.startswith(IDP+'/realms/platform/login-actions/') or not allowed_url(action):
            raise Blocked('ordinary OIDC login did not reach fixed IdP')
        form.fields.update(username='synthetic-operator',password=values['users']['synthetic-operator'])
        status,_,_=self.request('POST',action,urlencode(form.fields).encode(),{'Content-Type':'application/x-www-form-urlencoded'})
        if status!=200:raise Blocked('ordinary login rejected')
        status,body,final=self.request('GET',UI+'/browser/session')
        value=json.loads(body)
        if status!=200 or final!=UI+'/browser/session' or value.get('authenticated') is not True:raise Blocked('authenticated session missing')
        return identity(value.get('subjectId'))
    def api(self,method,path,body=None):
        if not path.startswith(PREFIX+'/') or '?' in path or '#' in path or method not in ('GET','POST'):
            raise Blocked('fixed scoped API route required')
        headers={'Accept':'application/json'}
        if body is not None:headers['Content-Type']='application/json'
        csrf=next((c.value for c in self.jar if c.name=='XSRF-TOKEN' and c.secure),None)
        if method=='POST' and csrf:headers['X-XSRF-TOKEN']=csrf
        status,raw,final=self.request(method,UI+'/browser'+path,json.dumps(body).encode() if body is not None else None,headers)
        if final!=UI+'/browser'+path:raise Blocked('API redirect is not denial or positive')
        return status,json.loads(raw)

def snapshot(client):
    fields={'entities':('entityId','tenantId','displayName','lifecycleState'),
            'alerts':('alertId','entityId','lifecycleState','version','occurrenceCount'),
            'sensors':('sensorId','tenantId','status','role')}
    result={}
    for route,keys in fields.items():
        rows=complete_items(*client.api('GET',PREFIX+'/'+route))
        result[route]=sorted(({k:r[k] for k in keys if k in r} for r in rows),key=lambda r:json.dumps(r,sort_keys=True))
    return result

def anonymous_routes(auth,anonymous,run,subject):
    if not isinstance(run,str) or not re.fullmatch('[a-z0-9][a-z0-9-]{0,39}',run):raise Blocked('bounded run required')
    name='poc-sec02-'+run+'-positive'
    body={'entityType':'NETWORK_DEVICE','displayName':name,'description':'synthetic SEC02 fixture','lifecycleState':'DISCOVERED','createdBy':identity(subject)}
    status,created=auth.api('POST',PREFIX+'/entities',body)
    if status!=201 or not isinstance(created,dict):raise Blocked('actual authenticated create positive required')
    entity=identity(created.get('entityId'))
    status,readback=auth.api('GET',PREFIX+'/entities/'+entity)
    if status!=200 or any(readback.get(k)!=v for k,v in {'entityId':entity,'tenantId':TENANT,'displayName':name,'lifecycleState':'DISCOVERED'}.items()):raise Blocked('created fixture not persisted')
    before=snapshot(auth)
    if not any(r.get('entityId')==entity for r in before['entities']):raise Blocked('positive missing from list')
    for route,method,expected in (('entities','GET',200),('entities','POST',201),('alerts','GET',200),('sensors','GET',200)):
        request={**body,'displayName':'poc-sec02-'+run+'-anonymous'} if method=='POST' else None
        denied,_=anonymous.api(method,PREFIX+'/'+route,request)
        if type(denied) is not int or denied not in (401,403):raise Blocked('strict anonymous denial required')
        if method=='GET':
            positive,_=auth.api(method,PREFIX+'/'+route)
            if positive!=expected:raise Blocked('same-route authenticated positive missing')
    after=snapshot(auth)
    if before!=after:raise Blocked('stable protected API state changed after anonymous attempts')
    return {'anonymous_denied_routes':4,'authenticated_positive_routes':4,'create_persisted':True,'api_state_unchanged':True,'observation_sha256':digest(after)}

def sensor_contact(client,now_ms):
    if type(now_ms) is not int:raise Blocked('capture clock required')
    rows=complete_items(*client.api('GET',PREFIX+'/sensors'))
    matches=[r for r in rows if r.get('sensorId')=='sensor-net-01']
    if len(matches)!=1:raise Blocked('exact one scoped Sensor required')
    row=matches[0]
    if row.get('tenantId')!=TENANT or row.get('status')!='ACTIVE' or row.get('livenessStatus')!='ONLINE':raise Blocked('actual active online Sensor required')
    seen=row.get('lastSeenAt')
    if not isinstance(seen,str) or not seen.endswith('Z'):raise Blocked('server contact timestamp required')
    instant=datetime.datetime.fromisoformat(seen.replace('Z','+00:00'))
    seen_ms=int(instant.timestamp()*1000)
    if not 0<=now_ms-seen_ms<=60000:raise Blocked('contact stale or future')
    return {'scoped_sensor_count':1,'last_seen_epoch_ms':seen_ms,'capture_epoch_ms':now_ms,'observation_sha256':digest(row)}

def evaluate(envelope):
    if not isinstance(envelope,dict) or set(envelope)!= {'mode','payload'} or envelope['mode']!='identity-api':raise Blocked('fixed mode required')
    payload=envelope['payload']
    if not isinstance(payload,dict) or set(payload)!= {'action','run'} or payload['action'] not in ('anonymous-routes','sensor-contact'):raise Blocked('fixed action required')
    auth=ContainedClient();subject=auth.login()
    if payload['action']=='anonymous-routes':return anonymous_routes(auth,ContainedClient(),payload['run'],subject)
    return sensor_contact(auth,int(datetime.datetime.now(datetime.timezone.utc).timestamp()*1000))

def main():
    try:
        raw=sys.stdin.buffer.read(4097)
        if len(raw)>4096:raise Blocked('input bound')
        print(json.dumps({'assertion':'PASS','actual':validate_actual(evaluate(json.loads(raw)))}));return 0
    except Exception:
        print(json.dumps({'assertion':'FAIL','reason':'identity API capture blocked; private details suppressed'}));return 1

if __name__=='__main__':raise SystemExit(main())
