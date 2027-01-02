"""Failing-first REPORT-1 + exact-rational fixtures. Stdlib unittest only."""
from __future__ import annotations

import hashlib
import unittest
from fractions import Fraction

from report1 import (
    GOLDEN_HEX,
    GOLDEN_OBJ,
    GOLDEN_SHA256,
    Report1Error,
    assert_canonical_roundtrip,
    ceil9,
    ceil_ratio,
    encode_report1,
    floor9,
    format_strip_derived_trailing_zeros,
    parse_decimal_string,
)


class TestReport1Golden(unittest.TestCase):
    def test_golden_bytes_hex_sha256(self) -> None:
        raw = encode_report1(GOLDEN_OBJ)
        self.assertEqual(raw.hex(), GOLDEN_HEX)
        self.assertEqual(hashlib.sha256(raw).hexdigest(), GOLDEN_SHA256)
        self.assertEqual(
            raw,
            b'{"a":"1.2","b":"quote\\" slash/ backslash\\\\","c":"bytes"}',
        )
        assert_canonical_roundtrip(raw)


class TestReport1Refusals(unittest.TestCase):
    def test_refuse_del(self) -> None:
        with self.assertRaises(Report1Error):
            encode_report1({"a": "x\x7f"})

    def test_refuse_lf(self) -> None:
        with self.assertRaises(Report1Error):
            encode_report1({"a": "x\n"})

    def test_refuse_non_ascii(self) -> None:
        with self.assertRaises(Report1Error):
            encode_report1({"a": "café"})

    def test_solidus_not_escaped(self) -> None:
        raw = encode_report1({"p": "a/b"})
        self.assertNotIn(b"\\/", raw)
        self.assertIn(b"a/b", raw)

    def test_html_chars_not_escaped(self) -> None:
        raw = encode_report1({"p": "a<b>&c"})
        self.assertNotIn(b"\\u003c", raw)
        self.assertNotIn(b"\\u003e", raw)
        self.assertNotIn(b"\\u0026", raw)
        self.assertIn(b"a<b>&c", raw)

    def test_key_order_sorted(self) -> None:
        raw = encode_report1({"b": "2", "a": "1"})
        self.assertEqual(raw, b'{"a":"1","b":"2"}')

    def test_noncanonical_captured_bytes_fail_roundtrip(self) -> None:
        # Unicode escape form is not REPORT-1 canonical
        bad = b'{"a":"\\u0041"}'
        with self.assertRaises(Report1Error):
            assert_canonical_roundtrip(bad)

    def test_refuse_decimal_gt9_frac(self) -> None:
        with self.assertRaises(Report1Error):
            parse_decimal_string("1.1234567890")

    def test_refuse_trailing_frac_zero(self) -> None:
        with self.assertRaises(Report1Error):
            parse_decimal_string("1.20")

    def test_refuse_exponent(self) -> None:
        with self.assertRaises(Report1Error):
            parse_decimal_string("1e2")


class TestExactRationals(unittest.TestCase):
    def test_ceil_fixtures(self) -> None:
        # ceil(3*1.2)=4, ceil(5*1.2)=6, ceil(6*1.200000001)=8
        self.assertEqual(ceil_ratio(Fraction(3) * parse_decimal_string("1.2")), 4)
        self.assertEqual(ceil_ratio(Fraction(5) * parse_decimal_string("1.2")), 6)
        self.assertEqual(ceil_ratio(Fraction(6) * parse_decimal_string("1.200000001")), 8)

    def test_ceil9_floor9_one_third(self) -> None:
        one_third = Fraction(1, 3)
        self.assertEqual(format_strip_derived_trailing_zeros(ceil9(one_third)), "0.333333334")
        self.assertEqual(format_strip_derived_trailing_zeros(floor9(one_third)), "0.333333333")

    def test_used_reserve_binding_projection_fixture(self) -> None:
        # Catalogue symbolic fixtures only (not capacity approval / not a derivation tool):
        # used10 + reserve5 + bindingMax3 with binding1.5 / global1.2 => 23; global1.5 => 28.
        used, reserve, binding_max = 10, 5, 3
        binding_factor = parse_decimal_string("1.5")
        global_12 = parse_decimal_string("1.2")
        global_15 = parse_decimal_string("1.5")
        p23 = (
            ceil_ratio(Fraction(used) * global_12)
            + ceil_ratio(Fraction(reserve) * global_12)
            + ceil_ratio(Fraction(binding_max) * binding_factor)
        )
        p28 = (
            ceil_ratio(Fraction(used) * global_15)
            + ceil_ratio(Fraction(reserve) * global_15)
            + ceil_ratio(Fraction(binding_max) * binding_factor)
        )
        self.assertEqual(p23, 23)
        self.assertEqual(p28, 28)


if __name__ == "__main__":
    unittest.main()
