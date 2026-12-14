"""snmpsim 1.2.1 variation module; synthetic data only."""
import time
from oracle import counter, oper_status

_started = None


def init(**context):
    global _started
    _started = time.monotonic_ns()


def variate(oid, tag, value, **context):
    device_id, field, interface = str(value).split(",")
    elapsed = time.monotonic_ns() - _started
    interface = int(interface)
    if field == "uptime":
        result = elapsed // 10_000_000 % 2**32
    elif field == "oper":
        result = oper_status(device_id, interface, elapsed)
    elif field in ("counter", "counter32"):
        result = counter(device_id, elapsed, interface)
        if field == "counter32":
            result %= 2**32
    else:
        raise ValueError("unknown synthetic field")
    return oid, tag, str(result)


def shutdown(**context):
    pass
