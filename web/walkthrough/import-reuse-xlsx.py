"""Derive the dry-run walkthrough's workbooks (PR: import reuse and dry run).

usage:
  import-reuse-xlsx.py cutover <template.xlsx> <out.xlsx> <suffix> wb1|wb2
      wb1  the downloaded cut-over template, made unique to this run: the property is
           "Reuse Tower <suffix>", the renters, contract numbers, Ejari numbers and
           cheque numbers carry the suffix
      wb2  wb1 again, unit A-102's ExpectedRent typed as 25000 (the unit keeps its own),
           and a new unit A-103
  import-reuse-xlsx.py portfolio <out.xlsx> <suffix>
      a v1 portfolio workbook (Properties, Units, Renters, Leases) with one property,
      two units, one renter and one lease, all synthetic

Synthetic data only. Run with python3 -P (openpyxl is a user install).
"""
import sys
import openpyxl


def cutover(src, dst, suffix, mode):
    wb = openpyxl.load_workbook(src)
    prop = f"Reuse Tower {suffix}"
    low = suffix.lower()
    swaps = {
        "Sample Tower": prop,
        "sample.renter.one@example.com": f"wt-reuse-one-{low}@example.invalid",
        "sample.renter.two@example.com": f"wt-reuse-two-{low}@example.invalid",
        "Sample Renter One": f"TEST-Reuse Renter One {suffix}",
        "Sample Renter Two": f"TEST-Reuse Renter Two {suffix}",
        "SAMPLE-0001": f"RU-{suffix}-0001",
        "SAMPLE-0002": f"RU-{suffix}-0002",
        "EJ-2026-0001": f"EJ-RU-{suffix}-1",
        "EJ-2026-0002": f"EJ-RU-{suffix}-2",
    }
    digits = str(int(suffix, 16) % 9000 + 1000)
    for ws in wb.worksheets:
        header = [c.value for c in ws[1]]
        cheque_col = header.index("ChequeNumber") + 1 if "ChequeNumber" in header else None
        for row in ws.iter_rows(min_row=2):
            for cell in row:
                if isinstance(cell.value, str) and cell.value in swaps:
                    cell.value = swaps[cell.value]
            if cheque_col and row[cheque_col - 1].value:
                row[cheque_col - 1].value = digits + str(row[cheque_col - 1].value)[-2:]
        if ws.title == "Parking":
            # Bay numbers are per property, so the template's stay as they are.
            pass
    if mode == "wb2":
        units = wb["Units"]
        header = [c.value for c in units[1]]
        rent = header.index("ExpectedRent") + 1
        number = header.index("UnitNumber") + 1
        for r in range(2, units.max_row + 1):
            if units.cell(row=r, column=number).value == "A-102":
                units.cell(row=r, column=rent).value = "25000"
        new_row = units.max_row + 1
        values = {"PropertyName": prop, "BuildingName": "", "UnitNumber": "A-103", "UnitType": "BHK2",
                  "Size": "1200", "SizeSqft": "1200", "AreaUnit": "SQFT", "ExpectedRent": "70000"}
        for c, h in enumerate(header, start=1):
            if h in values:
                units.cell(row=new_row, column=c).value = values[h]
        # Review of #528 (I1): the sheet now says P-001 is on level B9. The bay exists,
        # so the import keeps it on B1 and the preview lists the difference; P-002 (free)
        # is attached to A-102.
        parking = wb["Parking"]
        ph = [c.value for c in parking[1]]
        for r in range(2, parking.max_row + 1):
            bay = parking.cell(row=r, column=ph.index("BayNumber") + 1).value
            if bay == "P-001":
                parking.cell(row=r, column=ph.index("Level") + 1).value = "B9"
            if bay == "P-002":
                parking.cell(row=r, column=ph.index("AttachedUnitNumber") + 1).value = "A-102"
    wb.save(dst)


def portfolio(dst, suffix):
    wb = openpyxl.Workbook()
    wb.remove(wb.active)
    prop = f"Preview Gardens {suffix}"
    low = suffix.lower()

    def sheet(name, rows):
        ws = wb.create_sheet(name)
        for r in rows:
            ws.append(r)

    sheet("Properties", [["PropertyName", "PropertyNameAr", "Emirate", "Address", "Type", "MakaniNumber"],
                         [prop, "", "DUBAI", "1 Preview Street, Dubai", "RESIDENTIAL", ""]])
    sheet("Units", [["PropertyName", "BuildingName", "UnitNumber", "UnitType", "SizeSqft", "ExpectedRent"],
                    [prop, "Block A", "G-01", "BHK1", "850", "60000"],
                    [prop, "Block A", "G-02", "STUDIO", "450", "40000"]])
    sheet("Renters", [["Name", "NameAr", "Email", "Phone"],
                      [f"TEST-Preview Renter {suffix}", "", f"wt-preview-{low}@example.invalid", "+971500000777"]])
    sheet("Leases", [["PropertyName", "BuildingName", "UnitNumber", "RenterEmail", "StartDate", "EndDate",
                      "RentAmount", "DepositAmount", "PaymentTerms", "PaymentMethod", "EjariNumber"],
                     [prop, "Block A", "G-01", f"wt-preview-{low}@example.invalid", "2027-01-01", "2027-12-31",
                      "60000", "5000", "4", "CHEQUE", f"EJ-PV-{suffix}"]])
    wb.save(dst)


if __name__ == "__main__":
    if sys.argv[1] == "cutover":
        cutover(sys.argv[2], sys.argv[3], sys.argv[4], sys.argv[5])
    elif sys.argv[1] == "portfolio":
        portfolio(sys.argv[2], sys.argv[3])
    else:
        sys.exit(__doc__)
