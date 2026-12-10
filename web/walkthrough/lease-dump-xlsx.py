"""Reads a downloaded Lease Dump workbook and prints its header row and contract-row count as JSON.

usage: lease-dump-xlsx.py <file.xlsx> <first header label> <tenant header label>

The header row is the first row whose first cell is the given label; contract rows are the rows below it that
carry a tenant, up to the REPORT TOTAL row.
"""
import json
import sys
import openpyxl

path, first, tenant = sys.argv[1], sys.argv[2], sys.argv[3]
ws = openpyxl.load_workbook(path).worksheets[0]
rows = [[c.value for c in r] for r in ws.iter_rows()]
head = next(i for i, r in enumerate(rows) if r and r[0] == first)
header = [str(v) for v in rows[head]]
col = header.index(tenant)
n = 0
tenants = []
for r in rows[head + 1:]:
    if r and isinstance(r[0], str) and r[0].startswith("REPORT TOTAL"):
        break
    if r[col]:
        n += 1
        tenants.append(str(r[col]))
print(json.dumps({"header": header, "contractRows": n, "tenants": tenants, "rtl": bool(ws.sheet_view.rightToLeft)}))
