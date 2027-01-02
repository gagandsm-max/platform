#!/usr/bin/env python3
"""Minimal Java class-file reader: constant pool + every method name/access/descriptor.

Stdlib only. Used to detect engineering seams without grepping source words alone.
Records package-private, private, protected and public methods (not private-only).
"""
from __future__ import annotations

import struct
from dataclasses import dataclass, field
from typing import Dict, List, Optional, Tuple


class ClassFileError(ValueError):
    pass


ACC_PUBLIC = 0x0001
ACC_PRIVATE = 0x0002
ACC_PROTECTED = 0x0004
ACC_STATIC = 0x0008


def access_label(flags: int) -> str:
    if flags & ACC_PRIVATE:
        return "private"
    if flags & ACC_PROTECTED:
        return "protected"
    if flags & ACC_PUBLIC:
        return "public"
    return "package-private"


@dataclass
class MethodInfo:
    name: str
    descriptor: str
    access_flags: int
    access: str  # public|private|protected|package-private


@dataclass
class ClassInfo:
    this_class: str
    super_class: str
    access_flags: int = 0
    utf8: List[str] = field(default_factory=list)
    class_names: List[str] = field(default_factory=list)
    method_names: List[str] = field(default_factory=list)
    descriptors: List[str] = field(default_factory=list)
    methods: List[MethodInfo] = field(default_factory=list)
    # Retained for older fixtures/tests: private boolean constructors only.
    private_constructors: List[Dict[str, str]] = field(default_factory=list)
    fields: List[Dict[str, str]] = field(default_factory=list)

    def constructors(self) -> List[MethodInfo]:
        return [m for m in self.methods if m.name == "<init>"]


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
        elif tag in (7, 8, 16, 19, 20):
            ref, i = _u2(data, i)
            cp[j] = (tag, ref)
        elif tag in (3, 4):
            _, i = _u4(data, i)
            cp[j] = (tag,)
        elif tag in (5, 6):
            _, i = _u4(data, i)
            _, i = _u4(data, i)
            cp[j] = (tag,)
            j += 1
        elif tag in (9, 10, 11, 12, 18):
            a, i = _u2(data, i)
            b, i = _u2(data, i)
            cp[j] = (tag, a, b)
        elif tag == 15:
            _, i = _u1(data, i)
            _, i = _u2(data, i)
            cp[j] = (tag,)
        elif tag == 17:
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
        access_flags=access_flags,
        utf8=list(utf8_map.values()),
        class_names=[class_name(k) for k, v in enumerate(cp) if isinstance(v, tuple) and v[0] == 7],
    )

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

    method_count, i = _u2(data, i)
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
        method = MethodInfo(
            name=name,
            descriptor=desc,
            access_flags=m_access,
            access=access_label(m_access),
        )
        info.methods.append(method)
        if name == "<init>" and (m_access & ACC_PRIVATE) and "Z" in desc:
            info.private_constructors.append({
                "class": info.this_class,
                "descriptor": desc,
                "access": f"{m_access:04x}",
                "access_label": "private",
            })

    return info


def build_minimal_class(
    *,
    binary_name: str,
    utf8_extras: Optional[List[str]] = None,
    private_bool_ctor: bool = False,
    public_bool_ctor: bool = False,
    package_private_bool_ctor: bool = False,
    package_private_multi_bool_ctor: bool = False,
) -> bytes:
    """Build a tiny valid-enough class file for fixture scanning.

    When package_private_multi_bool_ctor is set, emits
    (Lorg/springframework/jdbc/core/namedparam/NamedParameterJdbcTemplate;Lcom/fasterxml/jackson/databind/ObjectMapper;Z)V
    as a package-private <init> (workload seam look-alike).
    """
    internal = binary_name.replace(".", "/")
    extras = list(utf8_extras or [])
    if package_private_multi_bool_ctor:
        desc = (
            "(Lorg/springframework/jdbc/core/namedparam/NamedParameterJdbcTemplate;"
            "Lcom/fasterxml/jackson/databind/ObjectMapper;Z)V"
        )
        m_access = 0x0000  # package-private
    elif private_bool_ctor or public_bool_ctor or package_private_bool_ctor:
        desc = "(Z)V"
        if private_bool_ctor:
            m_access = 0x0002
        elif public_bool_ctor:
            m_access = 0x0001
        else:
            m_access = 0x0000
    else:
        desc = "()V"
        m_access = 0x0001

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

    cp_count = len(cp_entries) + 1
    out = bytearray()
    out += b"\xca\xfe\xba\xbe"
    out += struct.pack(">HH", 0, 65)  # major 65 ≈ Java 21
    out += struct.pack(">H", cp_count)
    for e in cp_entries:
        out += e

    access = 0x0021  # public super
    out += struct.pack(">H", access)
    out += struct.pack(">H", this_cls)
    out += struct.pack(">H", obj_cls)
    out += struct.pack(">H", 0)  # interfaces
    out += struct.pack(">H", 0)  # fields

    # locals: boolean ctor needs 2; multi-arg needs 4 (this+3 args)
    if package_private_multi_bool_ctor:
        max_locals = 4
    elif "Z" in desc:
        max_locals = 2
    else:
        max_locals = 1
    code_body = struct.pack(">HHI", 1, max_locals, 1) + b"\xb1" + struct.pack(">HH", 0, 0)
    method = bytearray()
    method += struct.pack(">H", m_access)
    method += struct.pack(">H", init_utf)
    method += struct.pack(">H", desc_utf)
    method += struct.pack(">H", 1)
    method += struct.pack(">H", code_utf)
    method += struct.pack(">I", len(code_body))
    method += code_body

    out += struct.pack(">H", 1)
    out += method
    out += struct.pack(">H", 0)
    return bytes(out)
