package com.datagami.rentaxis.core.service.aiformat;

import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFRow;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

/**
 * A synthetic "client-style" rent roll — every name, number and address is invented.
 * One row per contract, cheques spread across repeated columns, day-first two-digit
 * dates, an Arabic name column, TT / Cheque / Cash modes, "Tower A - G01" unit strings,
 * one bank per contract (the import needs it on cheque and transfer rows)
 * with its MICR routing (9 digits) and account number (every cheque row needs both),
 * a merged title row above the headers and a totals row at the bottom.
 */
final class ClientStyleFixture {

    static final String SHEET = "Tenancy List";

    static final String[] HEADERS = {
            "S.No", "Tenant Name", "اسم المستأجر", "Unit", "Mobile", "Email",
            "Start", "End", "Annual Rent", "Mode",
            "Chq1 No", "Chq1 Date", "Chq1 Amt", "Chq2 No", "Chq2 Date", "Chq2 Amt", "Remarks", "Bank", "Routing", "Acct"};

    static final String[][] ROWS = {
            {"1", "Omar Haddad", "عمر حداد", "Tower A - G01", "050 111 2233", "Omar@Example.com",
                    "01/03/25", "28/02/26", "AED 60,000", "Cheque",
                    "000101", "01/03/25", "30,000", "000102", "01/09/25", "30,000", "corner unit", "Emirates NBD", "302620122", "1012345678901"},
            {"2", "Lina Saeed", "لينا سعيد", "Tower A - G02", "+971 50 222 3344", "lina@example.com",
                    "15/04/25", "14/04/26", "48000", "TT",
                    "TT-REF-1", "15/04/25", "48,000", "", "", "", "", "ADCB", "302620122", "1012345678902"},
            {"3", "Karim Nassar", "كريم نصار", "Tower B / 101", "٠٥٥٣٣٣٤٤٥٥", "karim@example.com",
                    "1/6/2025", "31/5/2026", "36,500.00", "Cash",
                    "", "01/06/25", "36,500", "", "", "", "", "", "302620122", "1012345678903"},
            {"4", "Omar Haddad", "عمر حداد", "Tower A - G03", "050 111 2233", "omar@example.com",
                    "01/03/25", "28/02/26", "AED 20,000", "Cheque",
                    "000201", "01/03/25", "20,000", "", "", "", "", "Emirates NBD", "302620122", "1012345678901"},
    };

    private ClientStyleFixture() {
    }

    /** The workbook: title row 1 (merged), headers row 2, data rows 3-6, totals row 7. */
    static byte[] workbook() throws IOException {
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            XSSFSheet s = wb.createSheet(SHEET);
            s.createRow(0).createCell(0).setCellValue("Palm Crest Residences - rent roll (synthetic)");
            s.addMergedRegion(new CellRangeAddress(0, 0, 0, 5));
            XSSFRow h = s.createRow(1);
            for (int c = 0; c < HEADERS.length; c++) h.createCell(c).setCellValue(HEADERS[c]);
            for (int r = 0; r < ROWS.length; r++) {
                XSSFRow row = s.createRow(r + 2);
                for (int c = 0; c < ROWS[r].length; c++) {
                    if (!ROWS[r][c].isEmpty()) row.createCell(c).setCellValue(ROWS[r][c]);
                }
            }
            XSSFRow total = s.createRow(ROWS.length + 2);
            total.createCell(0).setCellValue("Total");
            total.createCell(8).setCellValue(164500);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            wb.write(out);
            return out.toByteArray();
        }
    }

    /** One column mapping as the model would write it. */
    static String col(String target, String from, String source, String constant, String transform,
                      String dateOrder, String splitOn, int splitPart, String enumMap, String confidence) {
        return """
                {"target":"%s","from":"%s","source":"%s","constant":"%s","transform":"%s","dateOrder":"%s",
                 "splitOn":"%s","splitPart":%d,"enumMap":%s,"confidence":"%s","note":""}"""
                .formatted(target, from, source, constant, transform, dateOrder, splitOn, splitPart,
                        enumMap, confidence);
    }

    static String src(String target, String letter) {
        return col(target, "SOURCE", letter, "", "NONE", "AUTO", "", 0, "[]", "HIGH");
    }

    static String constant(String target, String value, String confidence) {
        return col(target, "CONSTANT", "", value, "NONE", "AUTO", "", 0, "[]", confidence);
    }

    static final String MODES = """
            [{"from":"TT","to":"BANK_TRANSFER"},{"from":"Cheque","to":"CHEQUE"},{"from":"Cash","to":"CASH"}]""";

    /** The plan a model should give for {@link #workbook()} — plus one bad column and one bad sheet to repair. */
    static String plan() {
        String property = constant("PropertyName", "Palm Crest Residences", "MEDIUM");
        String building = col("BuildingName", "SOURCE", "D", "", "NONE", "AUTO", "-", 1, "[]", "HIGH");
        String unit = col("UnitNumber", "SOURCE", "D", "", "NONE", "AUTO", "-", -1, "[]", "HIGH");
        String email = col("RenterEmail", "SOURCE", "F", "", "EMAIL", "AUTO", "", 0, "[]", "HIGH");
        String mode = col("PaymentMethod", "SOURCE", "J", "", "ENUM", "AUTO", "", 0, MODES, "HIGH");
        return """
                {"canExpress":true,"reason":"",
                 "sources":[{"sheet":"Tenancy List","headerRow":2,"firstDataRow":3,"lastDataRow":6,"skipIfBlank":["B"]}],
                 "targets":[
                  {"sheet":"Properties","sourceSheet":"Tenancy List","dedupeBy":["PropertyName"],"groups":[],
                   "columns":[%s,%s,%s]},
                  {"sheet":"Units","sourceSheet":"Tenancy List","dedupeBy":["PropertyName","BuildingName","UnitNumber"],
                   "groups":[],"columns":[%s,%s,%s,%s]},
                  {"sheet":"Tenants","sourceSheet":"Tenancy List","dedupeBy":["Email"],"groups":[],
                   "columns":[%s,%s,%s,%s]},
                  {"sheet":"Tenancy Contracts","sourceSheet":"Tenancy List","dedupeBy":[],"groups":[],
                   "columns":[%s,%s,%s,%s,%s,%s,%s,%s]},
                  {"sheet":"Cheques","sourceSheet":"Tenancy List","dedupeBy":[],
                   "columns":[%s,%s,%s,%s,%s,%s,%s,%s],
                   "groups":[
                    {"label":"Cheque 1","columns":[%s,%s,%s,%s]},
                    {"label":"Cheque 2","columns":[%s,%s,%s,%s]}]},
                  {"sheet":"Imaginary","sourceSheet":"Tenancy List","dedupeBy":[],"groups":[],"columns":[%s]}
                 ],
                 "assumptions":["Dates are day/month/year","All units are in Palm Crest Residences"]}
                """.formatted(
                property, constant("Emirate", "Dubai", "LOW"), constant("Type", "RESIDENTIAL", "MEDIUM"),
                property, building, unit, col("Bogus", "SOURCE", "Q", "", "NONE", "AUTO", "", 0, "[]", "HIGH"),
                src("Name", "B"), src("NameAr", "C"),
                col("Email", "SOURCE", "F", "", "EMAIL", "AUTO", "", 0, "[]", "HIGH"),
                col("Phone", "SOURCE", "E", "", "PHONE", "AUTO", "", 0, "[]", "HIGH"),
                property, building, unit, email,
                col("StartDate", "SOURCE", "G", "", "DATE", "DMY", "", 0, "[]", "HIGH"),
                col("EndDate", "SOURCE", "H", "", "DATE", "DMY", "", 0, "[]", "HIGH"),
                col("RentAmount", "SOURCE", "I", "", "AMOUNT", "AUTO", "", 0, "[]", "HIGH"),
                mode,
                property, unit, email, col("Method", "SOURCE", "J", "", "ENUM", "AUTO", "", 0, MODES, "HIGH"),
                col("InstallmentNo", "GROUP_NUMBER", "", "", "NONE", "AUTO", "", 0, "[]", "HIGH"),
                src("Bank", "R"),
                src("RoutingNo", "S"),
                src("AccountNo", "T"),
                src("UniqueId", "K"),
                col("DueDate", "SOURCE", "L", "", "DATE", "DMY", "", 0, "[]", "HIGH"),
                col("ChequeOrPaymentDate", "SOURCE", "L", "", "DATE", "DMY", "", 0, "[]", "HIGH"),
                col("Amount", "SOURCE", "M", "", "AMOUNT", "AUTO", "", 0, "[]", "HIGH"),
                src("UniqueId", "N"),
                col("DueDate", "SOURCE", "O", "", "DATE", "DMY", "", 0, "[]", "HIGH"),
                col("ChequeOrPaymentDate", "SOURCE", "O", "", "DATE", "DMY", "", 0, "[]", "HIGH"),
                col("Amount", "SOURCE", "P", "", "AMOUNT", "AUTO", "", 0, "[]", "HIGH"),
                src("Whatever", "A"));
    }
}
