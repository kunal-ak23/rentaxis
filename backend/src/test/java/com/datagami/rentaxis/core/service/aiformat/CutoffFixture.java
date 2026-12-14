package com.datagami.rentaxis.core.service.aiformat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.poi.ss.SpreadsheetVersion;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.CreationHelper;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.ss.util.AreaReference;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.apache.poi.xssf.usermodel.XSSFRow;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.LocalDate;

/**
 * Synthetic building-handover ("cut-off") workbooks — every name, number, email and ID is
 * invented — with the shapes real previous-owner files have:
 *
 * <ul>
 *   <li>{@link #singleBuilding()}: a title row and a cut-off date row above the header
 *       (header on row 3), the unit rows as an Excel Table whose formula cells carry only
 *       cached values, a vacant unit, a TOTAL row and a notes block below the data; a PDC
 *       sheet with original and replacement cheques side by side (A:G and I:N) and
 *       formatting run out to column 16,000; two identical deposit lists; a summary
 *       sheet and a vendor-payments sheet that are not portfolio data;</li>
 *   <li>{@link #twoBuildings()}: two buildings in one file, each a calculation sheet with
 *       its header on row 9 or 7 below title rows and a PDC sheet, whose flat numbers
 *       collide (101 in both); a cheque-deposit summary and its copy; an empty sheet.</li>
 * </ul>
 *
 * Each comes with the plan a model should answer ({@link #singleBuildingPlan()},
 * {@link #twoBuildingsPlan()}) on {@link AcquisitionSchema}.
 */
final class CutoffFixture {

    static final String PROPERTY = "Palm Crest Residences";
    static final LocalDate CUTOFF = LocalDate.of(2026, 10, 6);
    static final String TOWER6 = "Sample Tower 6";
    static final String TOWER7 = "Sample Tower 7";
    static final LocalDate CUTOFF_TOWERS = LocalDate.of(2026, 8, 22);

    private static final ObjectMapper JSON = new ObjectMapper();

    private CutoffFixture() {
    }

    // ------------------------------------------------------------------ single building

    /** unit, tenant, from, to, rent, deposit, size, type, dewa, eid, email, phone. */
    static final Object[][] UNITS = {
            {"G01", "Tenant 001", "2026-08-02", "2027-08-01", 60000, 3000, 70, "1BHK", "600000001", "784199000000001",
                    "tenant001@example.com", "971500000001"},
            {"G02", "Tenant 002", "2026-03-01", "2027-02-28", 48000, 2400, 55, "STUDIO", "600000002", "784199000000002",
                    "tenant002@example.com", "0500000002"},
            {"G03", "Tenant 003", "2026-01-10", "2027-01-09", 45000, 2250, 56, "STUDIO", "600000003", "",
                    "tenant003@example.com", "+971 50 000 0003"},
            {"G04", "VACANT", "VACANT", null, null, null, 60, "1BHK", "600000004", "", "", ""},
            {"G05", "Tenant 005", "2026-05-01", "2027-04-30", 52000, 2600, 72, "1BHK", "600000005", "", "", ""},
            {"G06", "Tenant 006", "2026-09-15", "2027-09-14", 50000, 2500, 71, "2BHK", "600000006", "784199000000006",
                    "tenant006@example.com / alt006@example.com", "971500000006"},
    };

    static byte[] singleBuilding() throws IOException {
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            CreationHelper ch = wb.getCreationHelper();
            CellStyle dateStyle = wb.createCellStyle();
            dateStyle.setDataFormat(ch.createDataFormat().getFormat("dd-mmm-yy"));

            // Two identical deposit lists, as a sheet copied in Excel leaves them.
            for (String name : new String[]{"sec depo", "sec depo (2)"}) {
                XSSFSheet s = wb.createSheet(name);
                row(s, 0, "Column1", "Column2", "Column3", "Column4", "Column5");
                for (int i = 0; i < UNITS.length; i++) {
                    if (UNITS[i][5] == null) continue;
                    row(s, i + 1, String.valueOf(30 + i), UNITS[i][0], UNITS[i][1], UNITS[i][5], "");
                }
            }

            XSSFSheet cs = wb.createSheet("Cutoff Sheet");
            row(cs, 0, PROPERTY + " - cut-off calculation");
            XSSFRow r2 = cs.createRow(1);
            date(r2, 7, CUTOFF, dateStyle);
            r2.createCell(10).setCellValue(5);
            r2.createCell(12).setCellValue(4);
            String[] header = {"Unit", "Tenant", "Contract\nFrom", "Contract To", "Email", "Annual Rent", "Column2",
                    "No Of days", "Rent Receivable", "SEC DEPO", "PDC Verified", "Net Receivable", "REPLACED",
                    "Column1", "Not replaced & Due", "SIZE", "Type", "DEWA2", "TENANT NO ", "EMAIL ID", "PHONE NO"};
            row(cs, 2, (Object[]) header);
            for (int i = 0; i < UNITS.length; i++) {
                Object[] u = UNITS[i];
                int r = 3 + i;
                XSSFRow row = cs.createRow(r);
                row.createCell(0).setCellValue((String) u[0]);
                row.createCell(1).setCellValue((String) u[1]);
                if (u[3] == null) {
                    row.createCell(2).setCellValue((String) u[2]);
                } else {
                    date(row, 2, LocalDate.parse((String) u[2]), dateStyle);
                    date(row, 3, LocalDate.parse((String) u[3]), dateStyle);
                    // A formula with only its cached result, as Excel saves it: never evaluated.
                    XSSFCell notice = row.createCell(4);
                    notice.setCellFormula("IF(D" + (r + 1) + "<$H$2+120,\"Notice\",\"\")");
                    notice.setCellValue(i == 2 ? "Notice" : "");
                    row.createCell(5).setCellValue(((Number) u[4]).doubleValue());
                    XSSFCell term = row.createCell(6);
                    term.setCellFormula("D" + (r + 1) + "-C" + (r + 1) + "+1");
                    term.setCellValue(365);
                    row.createCell(7).setCellValue(200);
                    row.createCell(8).setCellValue(((Number) u[4]).doubleValue() * 200 / 365);
                    row.createCell(9).setCellValue(((Number) u[5]).doubleValue());
                }
                row.createCell(15).setCellValue(((Number) u[6]).doubleValue());
                row.createCell(16).setCellValue((String) u[7]);
                row.createCell(17).setCellValue(Double.parseDouble((String) u[8]));
                if (!((String) u[9]).isEmpty()) row.createCell(18).setCellValue(Double.parseDouble((String) u[9]));
                if (!((String) u[10]).isEmpty()) row.createCell(19).setCellValue((String) u[10]);
                if (!((String) u[11]).isEmpty()) row.createCell(20).setCellValue((String) u[11]);
            }
            cs.createTable(new AreaReference(new CellReference(2, 0), new CellReference(2 + UNITS.length, 20),
                    SpreadsheetVersion.EXCEL2007));
            XSSFRow total = cs.createRow(3 + UNITS.length + 1); // row 11
            total.createCell(1).setCellValue("TOTAL");
            total.createCell(5).setCellValue(255000);
            row(cs, 13, null, null, null, "Note");
            row(cs, 14, null, null, null, "G03", null, "Physical cheque returned to the tenant");

            XSSFSheet ps = wb.createSheet("old owner pdc");
            row(ps, 0, "Srl", "Unit", "Name", "Cheque No.", "CHEQUE Date", "Amount", "Bank", null,
                    "Unit", "Name", "Cheque No", "Date", "Amount", "Bank");
            CellStyle stray = wb.createCellStyle();
            stray.setFillForegroundColor(IndexedColors.LIGHT_YELLOW.getIndex());
            stray.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            int[] srl = {0};
            int[] r = {1};
            // G01: three cheques, each replaced by a new cheque of the same amount and date.
            for (int k = 0; k < 3; k++) {
                LocalDate d = LocalDate.of(2026, 12, 2).plusMonths(2L * k);
                pdc(ps, r[0]++, ++srl[0], "G01", "Tenant 001", "00010" + (k + 1), d, 10000, "Sample Bank",
                        "G01", "00020" + (k + 1), d, 10000, "Sample Bank", dateStyle, stray);
            }
            // G02: two cheques; the first was replaced by one dated a month later.
            pdc(ps, r[0]++, ++srl[0], "G02", "Tenant 002", "000301", LocalDate.of(2026, 11, 1), 12000, "Other Bank",
                    "G02", "000401", LocalDate.of(2026, 12, 1), 12000, "Other Bank", dateStyle, stray);
            pdc(ps, r[0]++, ++srl[0], "G02", "Tenant 002", "000302", LocalDate.of(2027, 1, 1), 12000, "Other Bank",
                    null, null, null, 0, null, dateStyle, stray);
            // G03: three cheques, all replaced by one transfer on the first row.
            pdc(ps, r[0]++, ++srl[0], "G03", "Tenant 003", "000501", LocalDate.of(2026, 11, 10), 5000, "Third Bank",
                    "G03", "TT-0001", LocalDate.of(2026, 11, 10), 15000, "TT", dateStyle, stray);
            pdc(ps, r[0]++, ++srl[0], "G03", "Tenant 003", "000502", LocalDate.of(2027, 1, 10), 5000, "Third Bank",
                    null, null, null, 0, null, dateStyle, stray);
            pdc(ps, r[0]++, ++srl[0], "G03", "Tenant 003", "000503", LocalDate.of(2027, 3, 10), 5000, "Third Bank",
                    null, null, null, 0, null, dateStyle, stray);
            // G06: two cheques, never replaced.
            pdc(ps, r[0]++, ++srl[0], "G06", "Tenant 006", "000601", LocalDate.of(2026, 12, 15), 10000, "Sample Bank",
                    null, null, null, 0, null, dateStyle, stray);
            pdc(ps, r[0]++, ++srl[0], "G06", "Tenant 006", "000602", LocalDate.of(2027, 3, 15), 10000, "Sample Bank",
                    null, null, null, 0, null, dateStyle, stray);

            XSSFSheet sum = wb.createSheet("Old Owner Payment Details");
            row(sum, 1, PROPERTY);
            row(sum, 3, "Receivable - AR");
            row(sum, 6, "Rent Receivable + deposit", null, 120000);
            row(sum, 7, "PDC handover", null, 94000);

            XSSFSheet vendor = wb.createSheet("Vendor payment ");
            row(vendor, 0, "Facility management");
            row(vendor, 1, null, "Service Type", "No of Visits", "Amount", null, "Buyer Calculation", "Date", "Comments");
            row(vendor, 2, 1, "General maintenance", "Monthly", 12000, null, 3000, null, "Service continues");
            row(vendor, 3, 2, "Elevator maintenance", "Quarterly", 9000, null, 2000, null, "");
            return bytes(wb);
        }
    }

    private static void pdc(XSSFSheet s, int r, int srl, String unit, String name, String no, LocalDate d, int amt,
                            String bank, String rUnit, String rNo, LocalDate rDate, int rAmt, String rBank,
                            CellStyle dateStyle, CellStyle stray) {
        XSSFRow row = s.createRow(r);
        row.createCell(0).setCellValue(srl);
        row.createCell(1).setCellValue(unit);
        row.createCell(2).setCellValue(name);
        row.createCell(3).setCellValue(no);
        date(row, 4, d, dateStyle);
        row.createCell(5).setCellValue(amt);
        row.createCell(6).setCellValue(bank);
        if (rUnit != null) {
            row.createCell(8).setCellValue(rUnit);
            row.createCell(9).setCellValue(name);
            row.createCell(10).setCellValue(rNo);
            date(row, 11, rDate, dateStyle);
            row.createCell(12).setCellValue(rAmt);
            row.createCell(13).setCellValue(rBank);
            row.createCell(14).setCellValue("submitted");
        }
        // Formatting run out to the far right, as real files have it (max column 16,000+).
        row.createCell(16000).setCellStyle(stray);
    }

    /** The plan a model should answer for {@link #singleBuilding()}. */
    static String singleBuildingPlan() {
        ObjectNode plan = plan(CUTOFF.toString());
        ArrayNode sources = (ArrayNode) plan.get("sources");
        sources.add(source("Cutoff Sheet", 3, 4, 9, "A"));
        sources.add(source("old owner pdc", 1, 2, 0));
        ArrayNode targets = (ArrayNode) plan.get("targets");
        targets.add(target("Properties", "Cutoff Sheet", new String[]{"PropertyName"},
                cons("PropertyName", PROPERTY), cons("Emirate", "DUBAI")));
        targets.add(target("Units", "Cutoff Sheet", new String[]{"PropertyName", "UnitNumber"},
                cons("PropertyName", PROPERTY), src("UnitNumber", "A"),
                enumCol("UnitType", "Q", "1BHK", "BHK1", "2BHK", "BHK2", "STUDIO", "STUDIO"),
                src("Size", "P"), cons("AreaUnit", "SQM"), amount("ExpectedRent", "F"), src("DewaPremiseNo", "R")));
        targets.add(target("Leases", "Cutoff Sheet", new String[]{},
                cons("PropertyName", PROPERTY), src("UnitNumber", "A"), src("TenantName", "B"),
                src("Email", "T"), src("Phone", "U"), src("EmiratesId", "S"),
                date("StartDate", "C"), date("EndDate", "D"), amount("AnnualRent", "F"), amount("Deposit", "J")));
        ObjectNode pdc = target("Instruments", "old owner pdc", new String[]{}, cons("PropertyName", PROPERTY));
        group(pdc, "replacement", src("UnitNumber", "I"), cons("Role", "REPLACEMENT"), src("ChequeNumber", "K"),
                date("ChequeDate", "L"), src("Bank", "N"), amount("Amount", "M"));
        group(pdc, "original", src("UnitNumber", "B"), cons("Role", "ORIGINAL"), src("ChequeNumber", "D"),
                date("ChequeDate", "E"), src("Bank", "G"), amount("Amount", "F"));
        targets.add(pdc);
        ((ArrayNode) plan.get("assumptions")).add("Ignored 'Vendor payment ': vendor costs");
        return plan.toString();
    }

    // ------------------------------------------------------------------ two buildings

    static byte[] twoBuildings() throws IOException {
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            CellStyle dateStyle = wb.createCellStyle();
            dateStyle.setDataFormat(wb.getCreationHelper().createDataFormat().getFormat("dd-mmm-yy"));
            calc(wb, "TOWER 6 Calculation", "SAMPLE AREA (TOWER 6)", 8, new Object[][]{
                    {1, 101, "1BHK", "MR. TENANT 601", "2025-09-01", "2026-08-31", 65000, 3250, "t601@example.com", 648000001, "+971 50 000 0601"},
                    {2, 102, "1BHK", "MR. TENANT 602", "2026-05-01", "2027-04-30", 48000, 2000, "t602@example.com", 648000002, "+971 56 000 0602"},
                    {3, 103, "2BHK", "vacant", null, null, null, null, "", 648000003, ""},
            }, dateStyle);
            towerPdc(wb, "Tower6 PDC- Old owner-", "TOWER 6", 1, new Object[][]{
                    {102, "Bank A", "000040", "2026-11-01", 12000, 102, "Bank A", "000042", "2026-11-01", 12000},
                    {102, "Bank A", "000041", "2027-02-01", 12000, null},
            }, dateStyle);
            calc(wb, "TOWER 7 Calculation", "SAMPLE AREA (TOWER 7)", 6, new Object[][]{
                    {1, 101, "1BHK", "MR. TENANT 701", "2026-01-15", "2027-01-14", 48000, 2100, "t701@example.com", 648100001, "971 56 000 0701"},
                    {2, 102, "2BHK", "MS. TENANT 702", "2026-03-01", "2027-02-28", 70000, 3500, "", 648100002, ""},
            }, dateStyle);
            towerPdc(wb, "Tower7 PDC- Old owner-", "TOWER 7 - FB103", 0, new Object[][]{
                    {101, "Bank B", "000025", "2026-10-15", 12000, 101, "Bank B", "000029", "2026-10-15", 12000},
                    {101, "Bank B", "000026", "2027-01-15", 12000, null},
                    {102, "Bank C", "269229", "2026-10-03", 35000, null},
            }, dateStyle);
            for (String name : new String[]{"chq and cash deposit summary", "chq and cash deposit summar (2)"}) {
                XSSFSheet s = wb.createSheet(name);
                row(s, 1, "TOWER 6 cheques deposited");
                row(s, 3, "Flat No.", "Bank", "Cheque No.", "Date", "Amount");
                row(s, 4, 106, "Bank A", "500087", "2026-09-01", 14250, "Deposited in the old owner's account");
            }
            wb.createSheet("Sheet4");
            return bytes(wb);
        }
    }

    /** A calculation sheet: titles, the cut-off date row, then the header on row {@code headerRow + 1}. */
    private static void calc(XSSFWorkbook wb, String name, String area, int headerRow, Object[][] flats,
                             CellStyle dateStyle) {
        XSSFSheet s = wb.createSheet(name);
        row(s, headerRow - 5, "G+P+10 RESIDENTIAL");
        row(s, headerRow - 4, area);
        XSSFRow cut = s.createRow(headerRow - 3);
        date(cut, 7, CUTOFF_TOWERS, dateStyle);
        cut.createCell(11).setCellValue(flats.length);
        row(s, headerRow - 1, null, null, null, null, null, null, null, null, null, null, null, "RENT AND SD RECEIVABLE");
        row(s, headerRow, "SL. NO.", "FLAT NO.", "TYPE", "TENANT", "Starts", "Ends", "Total Days", "Rent",
                "SECURITY DEPOSIT", " Rent Days", "Rent Receivable", "PDC IN HAND", "Payable+SEC Depo",
                "REPLACED CHQ", null, "Email Id", "DEWA", "CONTACT NUMBER");
        for (int i = 0; i < flats.length; i++) {
            Object[] f = flats[i];
            XSSFRow row = s.createRow(headerRow + 1 + i);
            row.createCell(0).setCellValue((Integer) f[0]);
            row.createCell(1).setCellValue((Integer) f[1]);
            row.createCell(2).setCellValue((String) f[2]);
            row.createCell(3).setCellValue((String) f[3]);
            if (f[4] != null) {
                date(row, 4, LocalDate.parse((String) f[4]), dateStyle);
                date(row, 5, LocalDate.parse((String) f[5]), dateStyle);
                row.createCell(6).setCellValue(365);
                row.createCell(7).setCellValue((Integer) f[6]);
                row.createCell(8).setCellValue((Integer) f[7]);
                row.createCell(10).setCellValue(((Integer) f[6]) * 0.5);
            }
            if (!((String) f[8]).isEmpty()) row.createCell(15).setCellValue((String) f[8]);
            row.createCell(16).setCellValue((Integer) f[9]);
            if (!((String) f[10]).isEmpty()) row.createCell(17).setCellValue((String) f[10]);
        }
        row(s, headerRow + flats.length + 2, null, null, null, "TOTAL", null, null, null, 183000);
    }

    /** Originals at {@code first}.., replacements 7 columns to the right; header on row 3. */
    private static void towerPdc(XSSFWorkbook wb, String name, String title, int first, Object[][] rows,
                                 CellStyle dateStyle) {
        XSSFSheet s = wb.createSheet(name);
        row(s, 0, title);
        XSSFRow r2 = s.createRow(1);
        r2.createCell(first).setCellValue("old handed over PDC");
        r2.createCell(first + 7).setCellValue("REPLACED PDC'S LIST");
        XSSFRow h = s.createRow(2);
        String[] hdr = {"Flat No.", "Bank", "Cheque No.", "Date", "Amount"};
        for (int c = 0; c < hdr.length; c++) {
            h.createCell(first + c).setCellValue(hdr[c]);
            h.createCell(first + 7 + c).setCellValue(hdr[c]);
        }
        for (int i = 0; i < rows.length; i++) {
            Object[] p = rows[i];
            XSSFRow row = s.createRow(3 + i);
            row.createCell(first).setCellValue((Integer) p[0]);
            row.createCell(first + 1).setCellValue((String) p[1]);
            row.createCell(first + 2).setCellValue((String) p[2]);
            date(row, first + 3, LocalDate.parse((String) p[3]), dateStyle);
            row.createCell(first + 4).setCellValue((Integer) p[4]);
            if (p[5] != null) {
                row.createCell(first + 7).setCellValue((Integer) p[5]);
                row.createCell(first + 8).setCellValue((String) p[6]);
                row.createCell(first + 9).setCellValue((String) p[7]);
                date(row, first + 10, LocalDate.parse((String) p[8]), dateStyle);
                row.createCell(first + 11).setCellValue((Integer) p[9]);
            }
        }
    }

    static String twoBuildingsPlan() {
        ObjectNode plan = plan(CUTOFF_TOWERS.toString());
        ArrayNode sources = (ArrayNode) plan.get("sources");
        sources.add(source("TOWER 6 Calculation", 9, 10, 12, "B"));
        sources.add(source("TOWER 7 Calculation", 7, 8, 9, "B"));
        sources.add(source("Tower6 PDC- Old owner-", 3, 4, 0));
        sources.add(source("Tower7 PDC- Old owner-", 3, 4, 0));
        ArrayNode targets = (ArrayNode) plan.get("targets");
        String[][] towers = {{"TOWER 6 Calculation", TOWER6, "Tower6 PDC- Old owner-"},
                {"TOWER 7 Calculation", TOWER7, "Tower7 PDC- Old owner-"}};
        for (String[] t : towers) {
            targets.add(target("Properties", t[0], new String[]{"PropertyName"},
                    cons("PropertyName", t[1]), cons("Emirate", "DUBAI")));
            targets.add(target("Units", t[0], new String[]{"PropertyName", "UnitNumber"},
                    cons("PropertyName", t[1]), src("UnitNumber", "B"),
                    enumCol("UnitType", "C", "1BHK", "BHK1", "2BHK", "BHK2"), amount("ExpectedRent", "H"),
                    src("DewaPremiseNo", "Q")));
            targets.add(target("Leases", t[0], new String[]{},
                    cons("PropertyName", t[1]), src("UnitNumber", "B"), src("TenantName", "D"),
                    src("Email", "P"), src("Phone", "R"), date("StartDate", "E"), date("EndDate", "F"),
                    amount("AnnualRent", "H"), amount("Deposit", "I")));
        }
        // Tower 6's blocks start in column B (I for replacements); Tower 7's in A (H).
        String[][] pdc = {{"Tower6 PDC- Old owner-", TOWER6, "B"}, {"Tower7 PDC- Old owner-", TOWER7, "A"}};
        for (String[] p : pdc) {
            int o = SourceTable.column(p[2]);
            ObjectNode t = target("Instruments", p[0], new String[]{}, cons("PropertyName", p[1]));
            group(t, "replacement", src("UnitNumber", l(o + 7)), cons("Role", "REPLACEMENT"), src("Bank", l(o + 8)),
                    src("ChequeNumber", l(o + 9)), date("ChequeDate", l(o + 10)), amount("Amount", l(o + 11)));
            group(t, "original", src("UnitNumber", l(o)), cons("Role", "ORIGINAL"), src("Bank", l(o + 1)),
                    src("ChequeNumber", l(o + 2)), date("ChequeDate", l(o + 3)), amount("Amount", l(o + 4)));
            targets.add(t);
        }
        return plan.toString();
    }

    // ------------------------------------------------------------------ plan JSON helpers

    private static String l(int col) {
        return SourceTable.letter(col);
    }

    static ObjectNode plan(String cutoff) {
        ObjectNode p = JSON.createObjectNode();
        p.put("canExpress", true);
        p.put("reason", "");
        p.putArray("sources");
        p.putArray("targets");
        p.putArray("assumptions");
        p.put("cutoffDate", cutoff);
        return p;
    }

    static ObjectNode source(String sheet, int header, int first, int last, String... skip) {
        ObjectNode s = JSON.createObjectNode();
        s.put("sheet", sheet);
        s.put("headerRow", header);
        s.put("firstDataRow", first);
        s.put("lastDataRow", last);
        ArrayNode sk = s.putArray("skipIfBlank");
        for (String k : skip) sk.add(k);
        return s;
    }

    static ObjectNode target(String sheet, String source, String[] dedupe, ObjectNode... columns) {
        ObjectNode t = JSON.createObjectNode();
        t.put("sheet", sheet);
        t.put("sourceSheet", source);
        ArrayNode d = t.putArray("dedupeBy");
        for (String k : dedupe) d.add(k);
        ArrayNode cols = t.putArray("columns");
        for (ObjectNode c : columns) cols.add(c);
        t.putArray("groups");
        return t;
    }

    static void group(ObjectNode target, String label, ObjectNode... columns) {
        ObjectNode g = ((ArrayNode) target.get("groups")).addObject();
        g.put("label", label);
        ArrayNode cols = g.putArray("columns");
        for (ObjectNode c : columns) cols.add(c);
    }

    private static ObjectNode col(String target, String from, String source, String constant, String transform,
                                  String confidence) {
        ObjectNode c = JSON.createObjectNode();
        c.put("target", target);
        c.put("from", from);
        c.put("source", source);
        c.put("constant", constant);
        c.put("transform", transform);
        c.put("dateOrder", "YMD");
        c.put("splitOn", "");
        c.put("splitPart", 0);
        c.putArray("enumMap");
        c.put("confidence", confidence);
        c.put("note", "");
        return c;
    }

    static ObjectNode src(String target, String letter) {
        return col(target, "SOURCE", letter, "", "NONE", "HIGH");
    }

    static ObjectNode cons(String target, String value) {
        return col(target, "CONSTANT", "", value, "NONE", "LOW");
    }

    static ObjectNode date(String target, String letter) {
        return col(target, "SOURCE", letter, "", "DATE", "HIGH");
    }

    static ObjectNode amount(String target, String letter) {
        return col(target, "SOURCE", letter, "", "AMOUNT", "HIGH");
    }

    static ObjectNode enumCol(String target, String letter, String... pairs) {
        ObjectNode c = col(target, "SOURCE", letter, "", "ENUM", "MEDIUM");
        ArrayNode m = (ArrayNode) c.get("enumMap");
        for (int i = 0; i + 1 < pairs.length; i += 2) m.addObject().put("from", pairs[i]).put("to", pairs[i + 1]);
        return c;
    }

    // ------------------------------------------------------------------ workbook helpers

    private static void row(XSSFSheet s, int r, Object... values) {
        XSSFRow row = s.getRow(r) == null ? s.createRow(r) : s.getRow(r);
        for (int c = 0; c < values.length; c++) {
            Object v = values[c];
            if (v == null) continue;
            if (v instanceof Number n) row.createCell(c).setCellValue(n.doubleValue());
            else row.createCell(c).setCellValue(String.valueOf(v));
        }
    }

    private static void date(XSSFRow row, int c, LocalDate d, CellStyle style) {
        XSSFCell cell = row.createCell(c);
        cell.setCellValue(d);
        cell.setCellStyle(style);
    }

    private static byte[] bytes(XSSFWorkbook wb) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        wb.write(out);
        return out.toByteArray();
    }
}
