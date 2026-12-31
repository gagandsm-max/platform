"""Synthetic Lab-sheet model. Counters use integer nanosecond arithmetic only."""
from dataclasses import dataclass
import os


@dataclass(frozen=True)
class Device:
    name: str
    snmp: str
    interfaces: int
    speed: int
    octets_per_second: int
    cpu_memory: bool = False
    icmp: bool = True
    initial_counter: int = 0
    counter_bits: int = 64


DEVICES = {
    "D01": Device("core-sw-01", "v2c", 24, 10**9, 12_500_000, True),
    "D02": Device("wan-rtr-01", "v2c", 4, 10**8, 10_625_000, True),
    "D03": Device("dist-sw-01", "v3authPriv", 24, 10**9, 62_500_000,
                  initial_counter=2**53 + 12_345),
    "D04": Device("branch-sw-02", "v2c", 8, 10**9, 12_500_000),
    "D05": Device("branch-rtr-03", "v2c", 4, 10**9, 12_500_000),
    "D06": Device("fw-01", "v2c", 4, 10**9, 0, icmp=False),
    "D07": Device("access-sw-01", "v3authPriv", 48, 10**9, 1_250_000),
    "D08": Device("access-sw-02", "v2c", 24, 10**9, 25_000_000,
                  initial_counter=2**32 - 1_000_000, counter_bits=32),
    "D09": Device("flap-sw-01", "v2c", 8, 10**9, 12_500_000),
    "D10": Device("icmp-host-01", "none", 0, 0, 0),
}


def counter(device_id, elapsed_ns, interface=1):
    if elapsed_ns < 0:
        raise ValueError("negative elapsed time")
    d = DEVICES[device_id]
    if not 1 <= interface <= d.interfaces:
        raise ValueError("unknown interface")
    # Invalid-speed interfaces still carry traffic; other D06 interfaces idle.
    rate = 12_500_000 if device_id == "D06" and interface <= 2 else d.octets_per_second
    return (d.initial_counter + rate * elapsed_ns // 10**9) % 2**d.counter_bits


def interface_speed(device_id, interface):
    d = DEVICES[device_id]
    if not 1 <= interface <= d.interfaces:
        raise ValueError("unknown interface")
    fixed = os.environ.get("POC_VALID_SPEED") == "1"
    if device_id == "D06" and interface == 1 and not fixed:
        return 0
    if device_id == "D06" and interface == 2 and not fixed:
        return None  # OID absent, distinct from zero.
    return d.speed


def oper_status(device_id, interface, elapsed_ns):
    d = DEVICES[device_id]
    if not 1 <= interface <= d.interfaces or elapsed_ns < 0:
        raise ValueError("invalid interface/time")
    return 2 if device_id == "D09" and interface == 1 and elapsed_ns // (60 * 10**9) % 2 == 0 else 1


def records(device_id):
    """Generate snmprec records with dynamic fields served by variation/poc.py."""
    d = DEVICES[device_id]
    if d.snmp == "none":
        return ""
    rows = ["1.3.6.1.2.1.1.1.0|4|Synthetic POC lab " + device_id,
            "1.3.6.1.2.1.1.2.0|6|1.3.6.1.4.1.8072.3.2.10",
            f"1.3.6.1.2.1.1.3.0|67:poc|{device_id},uptime,0",
            "1.3.6.1.2.1.1.5.0|4|" + d.name,
            f"1.3.6.1.2.1.2.1.0|2|{d.interfaces}"]
    for i in range(1, d.interfaces + 1):
        base = "1.3.6.1.2.1.2.2.1."
        rows += [f"{base}1.{i}|2|{i}", f"{base}2.{i}|4|eth{i}",
                 f"{base}3.{i}|2|6", f"{base}4.{i}|2|1500",
                 f"{base}7.{i}|2|1", f"{base}8.{i}|2:poc|{device_id},oper,{i}",
                 f"{base}10.{i}|65:poc|{device_id},counter32,{i}",
                 f"{base}16.{i}|65:poc|{device_id},counter32,{i}",
                 f"1.3.6.1.2.1.31.1.1.1.1.{i}|4|eth{i}",
                 f"1.3.6.1.2.1.31.1.1.1.19.{i}|67|0"]
        if d.counter_bits == 64:
            rows += [f"1.3.6.1.2.1.31.1.1.1.{column}.{i}|70:poc|{device_id},counter,{i}"
                     for column in (6, 10)]
        speed = interface_speed(device_id, i)
        if speed is not None:
            rows += [f"{base}5.{i}|66|{speed}",
                     f"1.3.6.1.2.1.31.1.1.1.15.{i}|66|{speed // 10**6}"]
    # HOST-RESOURCES-MIB CPU and storage values, available only on D01/D02.
    if d.cpu_memory:
        rows += ["1.3.6.1.2.1.25.3.3.1.2.1|2|20",
                 "1.3.6.1.2.1.25.2.2.0|2|1048576",
                 "1.3.6.1.2.1.25.2.3.1.1.1|2|1",
                 "1.3.6.1.2.1.25.2.3.1.2.1|6|1.3.6.1.2.1.25.2.1.2",
                 "1.3.6.1.2.1.25.2.3.1.3.1|4|Physical memory",
                 "1.3.6.1.2.1.25.2.3.1.4.1|2|1024",
                 "1.3.6.1.2.1.25.2.3.1.5.1|2|1048576",
                 "1.3.6.1.2.1.25.2.3.1.6.1|2|524288"]
    rows.sort(key=lambda row: tuple(map(int, row.split("|", 1)[0].split("."))))
    return "\n".join(rows) + "\n"
