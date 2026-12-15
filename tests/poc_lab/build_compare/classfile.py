#!/usr/bin/env python3
"""Minimal Java class-file reader: constant pool, descriptors, private constructors.

Stdlib only. Used to detect engineering seams without grepping source words alone.
"""
from __future__ import annotations

import struct
from dataclasses import dataclass, field
from typing import Dict, List, Optional, Tuple


class ClassFileError(ValueError):
    pass


@dataclass
class ClassInfo:
    this_class: str
    super_class: str
    utf8: List[str] = field(default_factory=list)
    class_names: List[str] = field(default_factory=list)
    method_names: List[str] = field(default_factory=list)
    descriptors: List[str] = field(default_factory=list)
    private_constructors: List[Dict[str, str]] = field(default_factory=list)
    fields: List[Dict[str, str]] = field(default_factory=list)


def _u1(data: bytes, i: int) -> Tuple[int, int]:
    return data[i], i + 1


def _u2(data: bytes, i: int) -> Tuple[int, int]:
    return struct.unpack_from(">H", data, i)[0], i + 2


def _u4(data: bytes, i: int) -> Tuple[int, int]:
    return struct.unpack_from(">I", data, i)[0], i + 4


def parse_class_file(data: bytes) -> ClassInfo:
    if len(data) < 10 or data[:4] != b"\xca\xfe\xba\xbe":
        raise ClassFileError("not a class file")
    i = 8  # skip magic + minor + major
    cp_count, i = _u2(data, i)
    # constant pool is 1-based; index 0 unused
    cp: List[Optional[object]] = [None] * cp_count
    utf8_map: Dict[int, str] = {}
    j = 1
    while j < cp_count:
        tag, i = _u1(data, i)
        if tag == 1:  # Utf8
            length, i = _u2(data, i)
            raw = data[i : i + length]
            i += length
            try:
                s = raw.decode("utf-8")
            except UnicodeDecodeError:
                s = raw.decode("latin-1", errors="replace")
            cp[j] = ("Utf8", s)
            utf8_map[j] = s
        elif tag in (7, 8, 16, 19, 20):  # Class, String, MethodType, Module, Package
            ref, i = _u2(data, i)
            cp[j] = (tag, ref)
        elif tag in (3, 4):  # Integer, Float
            _, i = _u4(data, i)
            cp[j] = (tag,)
        elif tag in (5, 6):  # Long, Double — take two slots
            _, i = _u4(data, i)
            _, i = _u4(data, i)
            cp[j] = (tag,)
            j += 1
        elif tag in (9, 10, 11, 12, 18):  # Fieldref, Methodref, InterfaceMethodref, NameAndType, InvokeDynamic
            a, i = _u2(data, i)
            b, i = _u2(data, i)
            cp[j] = (tag, a, b)
        elif tag == 15:  # MethodHandle
            _, i = _u1(data, i)
            _, i = _u2(data, i)
            cp[j] = (tag,)
        elif tag == 17:  # Dynamic
            _, i = _u2(data, i)
            _, i = _u2(data, i)
            cp[j] = (tag,)
        else:
            raise ClassFileError(f"unsupported constant pool tag {tag} at index {j}")
        j += 1

    def utf8(idx: int) -> str:
        if idx <= 0 or idx >= cp_count or not isinstance(cp[idx], tuple) or cp[idx][0] != "Utf8":
            return ""
        return cp[idx][1]  # type: ignore[index]

    def class_name(idx: int) -> str:
        if idx <= 0 or idx >= cp_count or not isinstance(cp[idx], tuple) or cp[idx][0] != 7:
            return ""
        return utf8(cp[idx][1]).replace("/", ".")  # type: ignore[index]

    access_flags, i = _u2(data, i)
    this_idx, i = _u2(data, i)
    super_idx, i = _u2(data, i)
    iface_count, i = _u2(data, i)
    i += 2 * iface_count

    info = ClassInfo(
        this_class=class_name(this_idx),
        super_class=class_name(super_idx),
        utf8=list(utf8_map.values()),
        class_names=[class_name(k) for k, v in enumerate(cp) if isinstance(v, tuple) and v[0] == 7],
    )

    # fields
    field_count, i = _u2(data, i)
    for _ in range(field_count):
        f_access, i = _u2(data, i)
        name_i, i = _u2(data, i)
        desc_i, i = _u2(data, i)
        attr_count, i = _u2(data, i)
        for _a in range(attr_count):
            _, i = _u2(data, i)
            length, i = _u4(data, i)
            i += length
        name = utf8(name_i)
        desc = utf8(desc_i)
        info.fields.append({"name": name, "descriptor": desc, "access": f"{f_access:04x}"})
        info.descriptors.append(desc)

    # methods
    method_count, i = _u2(data, i)
    ACC_PRIVATE = 0x0002
    for _ in range(method_count):
        m_access, i = _u2(data, i)
        name_i, i = _u2(data, i)
        desc_i, i = _u2(data, i)
        attr_count, i = _u2(data, i)
        for _a in range(attr_count):
            _, i = _u2(data, i)
            length, i = _u4(data, i)
            i += length
        name = utf8(name_i)
        desc = utf8(desc_i)
        info.method_names.append(name)
        info.descriptors.append(desc)
        if name == "<init>" and (m_access & ACC_PRIVATE) and "Z" in desc:
            info.private_constructors.append({
                "class": info.this_class,
                "descriptor": desc,
                "access": f"{m_access:04x}",
            })

    return info


def build_minimal_class(
    *,
    binary_name: str,
    utf8_extras: Optional[List[str]] = None,
    private_bool_ctor: bool = False,
    public_bool_ctor: bool = False,
) -> bytes:
    """Build a tiny valid-enough class file for fixture scanning.

    Constant pool layout (1-based):
      1: Utf8 this internal name
      2: Class ->1
      3: Utf8 java/lang/Object
      4: Class ->3
      5: Utf8 <init>
      6: Utf8 ()V or (Z)V
      7+: extras / Code attr name
    """
    internal = binary_name.replace(".", "/")
    extras = list(utf8_extras or [])
    desc = "(Z)V" if (private_bool_ctor or public_bool_ctor) else "()V"

    # Build constant pool bytes
    cp_entries: List[bytes] = []

    def add_utf8(s: str) -> int:
        raw = s.encode("utf-8")
        cp_entries.append(b"\x01" + struct.pack(">H", len(raw)) + raw)
        return len(cp_entries)

    def add_class(name_idx: int) -> int:
        cp_entries.append(b"\x07" + struct.pack(">H", name_idx))
        return len(cp_entries)

    this_utf = add_utf8(internal)
    this_cls = add_class(this_utf)
    obj_utf = add_utf8("java/lang/Object")
    obj_cls = add_class(obj_utf)
    init_utf = add_utf8("<init>")
    desc_utf = add_utf8(desc)
    code_utf = add_utf8("Code")
    for s in extras:
        add_utf8(s)

    cp_count = len(cp_entries) + 1  # includes unused slot 0
    out = bytearray()
    out += b"\xca\xfe\xba\xbe"
    out += struct.pack(">HH", 0, 52)  # major 52 = Java 8
    out += struct.pack(">H", cp_count)
    for e in cp_entries:
        out += e

    access = 0x0021  # public super
    out += struct.pack(">H", access)
    out += struct.pack(">H", this_cls)
    out += struct.pack(">H", obj_cls)
    out += struct.pack(">H", 0)  # interfaces

    # no fields
    out += struct.pack(">H", 0)

    # one constructor method with empty Code attribute
    # Code: max_stack=1, max_locals=2 if Z else 1, code_length=1 (return), no exc, no attrs
    code_body = struct.pack(">HHI", 1, 2 if "Z" in desc else 1, 1) + b"\xb1" + struct.pack(">HH", 0, 0)
    m_access = 0x0002 if private_bool_ctor else 0x0001  # private or public
    method = bytearray()
    method += struct.pack(">H", m_access)
    method += struct.pack(">H", init_utf)
    method += struct.pack(">H", desc_utf)
    method += struct.pack(">H", 1)  # one attribute: Code
    method += struct.pack(">H", code_utf)
    method += struct.pack(">I", len(code_body))
    method += code_body

    out += struct.pack(">H", 1)
    out += method
    out += struct.pack(">H", 0)  # class attributes
    return bytes(out)
