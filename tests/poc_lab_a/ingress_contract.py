"""Pure fixed output contract; no network/credential imports on host."""
import re
from clients import Blocked
CASES={'POC-ENR-02':('enr02','untrusted-client'), 'POC-ENR-03':('enr03','expired-client'), 'POC-ENR-04':('enr04','unenrolled-client')}

def validate_actual(value):
    keys={'positive_http_status','acknowledged_through_sequence','denial_http_status','peer_alert_code',
          'positive_payload_sha256','negative_payload_sha256','positive_ack_sha256'}
    if not isinstance(value,dict) or set(value)!=keys:raise Blocked('fixed ingress output required')
    for key in ('positive_payload_sha256','negative_payload_sha256','positive_ack_sha256'):
        if not isinstance(value[key],str) or not re.fullmatch('[0-9a-f]{64}',value[key]):raise Blocked('actual digest required')
    if any(type(value[k]) is not int for k in ('positive_http_status','acknowledged_through_sequence','denial_http_status','peer_alert_code')) or value['positive_http_status']!=200 or value['acknowledged_through_sequence']<1:raise Blocked('actual acknowledged positive required')
    if (value['denial_http_status'] in (401,403) and value['peer_alert_code']==0) or (value['denial_http_status']==0 and value['peer_alert_code'] in (1,2)):
        return value
    raise Blocked('negative observation missing')
