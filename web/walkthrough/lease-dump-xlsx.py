"""Reads a downloaded Lease Dump workbook (standard library only) and prints its header row and contract-row count as JSON.

usage: lease-dump-xlsx.py <file.xlsx> <first header label> <tenant header label>

The header row is the first row whose first cell is the given label; contract rows are the rows below it that
carry a tenant, up to the REPORT TOTAL row.
"""
import json
import re
import sys
import zipfile
import xml.etree.ElementTree as ET

NS = {"m": "http://schemas.openxmlformats.org/spreadsheetml/2006/main"}
path, first, tenant = sys.argv[1], sys.argv[2], sys.argv[3]
z = zipfile.ZipFile(path)
shared = []
if "xl/sharedStrings.xml" in z.namelist():
    for si in ET.fromstring(z.read("xl/sharedStrings.xml")).findall("m:si", NS):
        shared.append("".join(t.text or "" for t in si.iter("{%s}t" % NS["m"])))
sheet_xml = ET.fromstring(z.read("xl/worksheets/sheet1.xml"))
rtl = sheet_xml.find("m:sheetViews/m:sheetView", NS)
rtl = rtl is not None and rtl.get("rightToLeft") in ("1", "true")


def col_index(ref):
    letters = re.match(r"[A-Z]+", ref).group(0)
    n = 0
    for ch in letters:
        n = n * 26 + ord(ch) - 64
    return n - 1


rows = []
for r in sheet_xml.findall("m:sheetData/m:row", NS):
    cells = {}
    for c in r.findall("m:c", NS):
        t = c.get("t")
        if t == "s":
            v = c.find("m:v", NS)
            val = shared[int(v.text)] if v is not None else None
        elif t == "inlineStr":
            val = "".join(x.text or "" for x in c.iter("{%s}t" % NS["m"]))
        else:
            v = c.find("m:v", NS)
            val = v.text if v is not None else None
        cells[col_index(c.get("r"))] = val
    width = max(cells) + 1 if cells else 0
    rows.append([cells.get(i) for i in range(width)])

head = next(i for i, r in enumerate(rows) if r and r[0] == first)
header = [str(v) for v in rows[head]]
col = header.index(tenant)
tenants = []
for r in rows[head + 1:]:
    if r and isinstance(r[0], str) and r[0].startswith("REPORT TOTAL"):
        break
    if len(r) > col and r[col]:
        tenants.append(str(r[col]))
print(json.dumps({"header": header, "contractRows": len(tenants), "tenants": tenants, "rtl": rtl}))
