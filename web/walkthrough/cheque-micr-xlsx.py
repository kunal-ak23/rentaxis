"""Derive test workbooks from the downloaded cut-over template.

usage: cheque-micr-xlsx.py <in.xlsx> <out.xlsx> old|numeric
  old      drop the RoutingNo and AccountNo columns (a workbook from the older template)
  numeric  store the first cheque row's RoutingNo as an Excel number
"""
import sys
import openpyxl

src, dst, mode = sys.argv[1], sys.argv[2], sys.argv[3]
wb = openpyxl.load_workbook(src)
hit = False
for ws in wb.worksheets:
    header = [c.value for c in ws[1]]
    if "RoutingNo" not in header:
        continue
    hit = True
    r = header.index("RoutingNo") + 1
    a = header.index("AccountNo") + 1
    if mode == "old":
        for col in sorted([r, a], reverse=True):
            ws.delete_cols(col)
    elif mode == "numeric":
        for row in range(2, ws.max_row + 1):
            v = ws.cell(row=row, column=r).value
            if v:
                ws.cell(row=row, column=r).value = int(str(v))
                ws.cell(row=row, column=r).number_format = "0"
                break
    print(ws.title, header)
if not hit:
    sys.exit("no sheet with a RoutingNo column")
wb.save(dst)
