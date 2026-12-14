#!/usr/bin/env python3
"""Read only the Founder-admitted workbook, not the private QA catalogue."""
import argparse
import hashlib
import json
import re
import zipfile
import xml.etree.ElementTree as ET

AREAS = {"DEP": 3, "ENR": 4, "SEC": 6, "PRV": 5, "DSC": 5, "SNM": 14}
NS = {"m": "http://schemas.openxmlformats.org/spreadsheetml/2006/main"}


def load(path):
    with zipfile.ZipFile(path) as book:
        strings = []
        if "xl/sharedStrings.xml" in book.namelist():
            strings = ["".join(node.itertext()) for node in ET.fromstring(
                book.read("xl/sharedStrings.xml"))]
        rels = {node.attrib["Id"]: node.attrib["Target"] for node in ET.fromstring(
            book.read("xl/_rels/workbook.xml.rels"))}
        workbook = ET.fromstring(book.read("xl/workbook.xml"))
        sheet = next(node for node in workbook.find("m:sheets", NS)
                     if node.attrib["name"] == "Test_Cases")
        target = rels[sheet.attrib["{http://schemas.openxmlformats.org/officeDocument/2006/relationships}id"]]
        target = target.lstrip("/") if target.startswith("/") else "xl/" + target
        result = []
        for row in ET.fromstring(book.read(target)).findall(".//m:sheetData/m:row", NS):
            cells = {}
            for cell in row:
                col = re.sub(r"\d", "", cell.attrib["r"])
                value = cell.find("m:v", NS)
                text = value.text if value is not None else "".join(
                    cell.find("m:is", NS).itertext()) if cell.find("m:is", NS) is not None else ""
                cells[col] = strings[int(text)] if cell.attrib.get("t") == "s" else text
            match = re.fullmatch(r"POC-(DEP|ENR|SEC|PRV|DSC|SNM)-(\d{2})", cells.get("A", ""))
            if match:
                result.append({"id": cells["A"], "area": match[1], "level": cells.get("D"),
                               "title": cells.get("E"), "preconditions": cells.get("Q"),
                               "steps": cells.get("R"), "expected": cells.get("S"),
                               "passing_parameters": cells.get("T"), "controls": cells.get("U"),
                               "evidence": cells.get("V"), "outcome": "NOT_RUN"})
        expected = {f"POC-{area}-{i:02}" for area, count in AREAS.items() for i in range(1, count + 1)}
        if len(result) != 37 or {row["id"] for row in result} != expected:
            raise ValueError("workbook case inventory differs from admitted 37-test scope")
        return {"workbook_sha256": hashlib.sha256(path.read_bytes()).hexdigest(), "cases": result}


if __name__ == "__main__":
    from pathlib import Path
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("workbook", type=Path)
    args = parser.parse_args()
    print(json.dumps(load(args.workbook), indent=2))
