"""Pure allowlist for contained identity/API output; no transport import."""
import re
from clients import Blocked
def validate_actual(actual):
    if not isinstance(actual,dict):raise Blocked('actual object required')
    common={'observation_sha256'}
    sec={'anonymous_denied_routes','authenticated_positive_routes','create_persisted','api_state_unchanged'}
    enr={'scoped_sensor_count','last_seen_epoch_ms','capture_epoch_ms'}
    if set(actual) not in (common|sec,common|enr) or not isinstance(actual.get('observation_sha256'),str) or not re.fullmatch('[0-9a-f]{64}',actual['observation_sha256']):raise Blocked('allowlisted API observation required')
    if sec.issubset(actual):
        if any(type(actual[k]) is not int or actual[k]!=4 for k in ('anonymous_denied_routes','authenticated_positive_routes')) or any(actual[k] is not True for k in ('create_persisted','api_state_unchanged')):raise Blocked('API control failure')
    elif any(type(actual[k]) is not int for k in enr) or actual['scoped_sensor_count']!=1 or not 0<=actual['capture_epoch_ms']-actual['last_seen_epoch_ms']<=60000:raise Blocked('invalid Sensor capture')
    return actual

