package com.datagami.rentaxis.core.service.aiformat;

import com.datagami.rentaxis.core.service.PortfolioImportService;
import com.datagami.rentaxis.core.service.PortfolioTemplateService;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * The cut-over path end to end with a faked model: a synthetic building-handover file
 * and the plan a model should answer go in; the cut-over workbook comes out with the
 * accounting rules applied by code ({@link CutoverAssembler}).
 */
class CutoverFormatTest {

    private final PortfolioTemplateService templates = new PortfolioTemplateService();

    private AiImportFormatService service(String plan) {
        return new AiImportFormatService(templates, new AiImportFormatServiceTest.FakeClient(plan),
                mock(PortfolioImportService.class));
    }

    private static AiImportFormatService.Formatted cutover(AiImportFormatService s, byte[] file, LocalDate date)
            throws Exception {
        return s.formatUpload(() -> file, "handover.xlsx", PlanPrompt.Target.CUTOVER, date);
    }

    /** A sheet's rows as header -> value maps. */
    private static List<Map<String, String>> rows(XSSFWorkbook wb, String sheet) {
        Sheet s = wb.getSheet(sheet);
        Row h = s.getRow(0);
        List<Map<String, String>> out = new ArrayList<>();
        for (int r = 1; r <= s.getLastRowNum(); r++) {
            Row row = s.getRow(r);
            if (row == null) continue;
            Map<String, String> m = new LinkedHashMap<>();
            for (int c = 0; c < h.getLastCellNum(); c++) {
                Cell cell = row.getCell(c);
                m.put(h.getCell(c).getStringCellValue(), cell == null ? "" : cell.getStringCellValue());
            }
            out.add(m);
        }
        return out;
    }

    private static boolean yellow(XSSFWorkbook wb, String sheet, int row, String header) {
        Sheet s = wb.getSheet(sheet);
        Row h = s.getRow(0);
        for (int c = 0; c < h.getLastCellNum(); c++) {
            if (h.getCell(c).getStringCellValue().equals(header)) {
                Cell cell = s.getRow(row).getCell(c);
                return cell != null && cell.getCellStyle().getFillPattern() == FillPatternType.SOLID_FOREGROUND;
            }
        }
        throw new AssertionError("no column " + header);
    }

    private static BigDecimal sum(List<Map<String, String>> rows, String contract) {
        return rows.stream().filter(r -> r.get("ContractNumber").equals(contract))
                .map(r -> new BigDecimal(r.get("Amount"))).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    @Test
    void theSingleBuildingBecomesTheCutOverWorkbookWithEveryRuleApplied() throws Exception {
        var fake = new AiImportFormatServiceTest.FakeClient(CutoffFixture.singleBuildingPlan());
        var svc = new AiImportFormatService(templates, fake, mock(PortfolioImportService.class));
        var result = cutover(svc, CutoffFixture.singleBuilding(), null);

        assertThat(fake.system.get()).isEqualTo(PlanPrompt.systemPrompt(PlanPrompt.Target.CUTOVER));
        assertThat(result.cutoffDate()).as("read from the file").isEqualTo("2026-10-06");
        assertThat(result.rowsPerSheet()).containsEntry("Properties", 1).containsEntry("Units", 6)
                .containsEntry("Renters", 5).containsEntry("Contracts", 10).containsEntry("Cheques", 13);

        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(result.workbook()))) {
            assertThat(wb.getSheet("Notes")).isNotNull();
            assertThat(yellow(wb, "Properties", 1, "PropertyName")).as("a name the AI read from the title").isTrue();
            assertThat(rows(wb, "Properties").get(0)).containsEntry("Emirate", "DUBAI").containsEntry("Type", "RESIDENTIAL");
            assertThat(yellow(wb, "Properties", 1, "Type")).as("assumed, not read").isTrue();

            List<Map<String, String>> units = rows(wb, "Units");
            assertThat(units).extracting(u -> u.get("UnitNumber")).containsExactly("G01", "G02", "G03", "G04", "G05", "G06");
            assertThat(units.get(0)).containsEntry("UnitType", "BHK1").containsEntry("Size", "70")
                    .containsEntry("AreaUnit", "SQM").containsEntry("DewaPremiseNo", "600000001");

            List<Map<String, String>> contracts = rows(wb, "Contracts");
            assertThat(contracts).filteredOn(c -> c.get("LineNo").equals("1")).extracting(c -> c.get("ContractNumber"))
                    .as("one contract per let unit; the vacant G04 has none")
                    .containsExactly("PCR-G01", "PCR-G02", "PCR-G03", "PCR-G05", "PCR-G06");
            assertThat(contracts.get(0)).containsEntry("ChargeTypeCode", "RENT").containsEntry("GrossAmount", "60000.00")
                    .containsEntry("StartDate", "2026-08-02").containsEntry("EndDate", "2027-08-01")
                    .containsEntry("ContractDate", "2026-08-02").containsEntry("RenterEmail", "tenant001@example.com")
                    .containsEntry("PropertyName", CutoffFixture.PROPERTY);
            assertThat(contracts.get(1)).containsEntry("ContractNumber", "PCR-G01").containsEntry("LineNo", "2")
                    .containsEntry("ChargeTypeCode", "SECURITY_DEPOSIT").containsEntry("GrossAmount", "3000.00");

            List<Map<String, String>> renters = rows(wb, "Renters");
            assertThat(renters).extracting(r -> r.get("Email")).containsExactly("tenant001@example.com",
                    "tenant002@example.com", "tenant003@example.com", "pcr-g05@placeholder.invalid",
                    "tenant006@example.com");
            assertThat(renters).extracting(r -> r.get("Phone")).containsExactly("+971500000001", "+971500000002",
                    "+971500000003", CutoverAssembler.PLACEHOLDER_PHONE, "+971500000006");
            assertThat(yellow(wb, "Renters", 4, "Email")).as("placeholder email flagged").isTrue();
            assertThat(yellow(wb, "Renters", 4, "Phone")).as("placeholder phone flagged").isTrue();

            List<Map<String, String>> cheques = rows(wb, "Cheques");
            // G01: the three replacements, not the originals too.
            assertThat(cheques).filteredOn(c -> c.get("ContractNumber").equals("PCR-G01") && c.get("Mode").equals("PDC"))
                    .extracting(c -> c.get("ChequeNumber")).containsExactly("000201", "000202", "000203");
            // G02: row-aligned: the first row's replacement, the second row's original.
            assertThat(cheques).filteredOn(c -> c.get("ContractNumber").equals("PCR-G02") && c.get("Mode").equals("PDC"))
                    .extracting(c -> c.get("ChequeNumber")).containsExactly("000401", "000302");
            // G03: one transfer replacing three cheques of the same total.
            assertThat(cheques).filteredOn(c -> c.get("ContractNumber").equals("PCR-G03"))
                    .extracting(c -> c.get("Mode") + " " + c.get("Amount") + " " + c.get("Status"))
                    .containsExactly("TRANSFER 15000.00 REGISTERED", "TRANSFER 32250.00 CLEARED");
            // Every contract's instruments equal rent + deposit; the rest is one settlement row.
            Map<String, BigDecimal> value = new HashMap<>(Map.of("PCR-G01", new BigDecimal("63000"),
                    "PCR-G02", new BigDecimal("50400"), "PCR-G03", new BigDecimal("47250"),
                    "PCR-G05", new BigDecimal("54600"), "PCR-G06", new BigDecimal("52500")));
            value.forEach((cn, v) -> assertThat(sum(cheques, cn)).as(cn).isEqualByComparingTo(v));
            assertThat(cheques).filteredOn(c -> c.get("Narration").equals(CutoverAssembler.COLLECTED))
                    .hasSize(5).allSatisfy(c -> assertThat(c).containsEntry("Mode", "TRANSFER")
                            .containsEntry("Status", "CLEARED").containsEntry("ChequeDate", "2026-10-05")
                            .containsEntry("ClearedDate", "2026-10-05"));
            // PDCs: REGISTERED, routing/account blank and marked.
            assertThat(cheques).filteredOn(c -> c.get("Mode").equals("PDC")).hasSize(7)
                    .allSatisfy(c -> assertThat(c).containsEntry("Status", "REGISTERED")
                            .containsEntry("RoutingNo", "").containsEntry("AccountNo", ""));
            assertThat(yellow(wb, "Cheques", 1, "RoutingNo")).isTrue();
            assertThat(cheques.get(0)).containsEntry("SeqNo", "1").containsEntry("ChequeDate", "2026-12-02")
                    .containsEntry("PayeeBank", "Sample Bank").containsEntry("PostingDate", "2026-08-02");
        }

        List<String> notes = result.notes().stream().map(FormattedOutput.Note::detail).toList();
        assertThat(notes).anyMatch(n -> n.startsWith("Replaced cheques:") && n.contains("superseded"));
        assertThat(notes).anyMatch(n -> n.contains("Emirates ID of Tenant 001") && n.contains("784199000000001"));
        assertThat(result.notes()).filteredOn(n -> n.type() == FormattedOutput.NoteType.INFO
                        && n.detail().startsWith("Ignored"))
                .extracting(FormattedOutput.Note::sheet)
                .containsExactlyInAnyOrder("sec depo", "sec depo (2)", "Old Owner Payment Details", "Vendor payment ");
        assertThat(notes).anyMatch(n -> n.contains("vacant unit row"));
    }

    @Test
    void twoBuildingsKeepTheirUnitsAndChequesApartThoughFlatNumbersCollide() throws Exception {
        var result = cutover(service(CutoffFixture.twoBuildingsPlan()), CutoffFixture.twoBuildings(), null);

        assertThat(result.cutoffDate()).isEqualTo("2026-08-22");
        assertThat(result.rowsPerSheet()).containsEntry("Properties", 2).containsEntry("Units", 5)
                .containsEntry("Renters", 4).containsEntry("Contracts", 8).containsEntry("Cheques", 9);
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(result.workbook()))) {
            List<Map<String, String>> contracts = rows(wb, "Contracts");
            assertThat(contracts).filteredOn(c -> c.get("LineNo").equals("1"))
                    .extracting(c -> c.get("ContractNumber") + "@" + c.get("PropertyName") + "/" + c.get("UnitNumber"))
                    .containsExactly("ST6-101@Sample Tower 6/101", "ST6-102@Sample Tower 6/102",
                            "ST7-101@Sample Tower 7/101", "ST7-102@Sample Tower 7/102");
            List<Map<String, String>> cheques = rows(wb, "Cheques");
            assertThat(cheques).filteredOn(c -> c.get("Mode").equals("PDC"))
                    .extracting(c -> c.get("ContractNumber") + ":" + c.get("ChequeNumber"))
                    .containsExactly("ST6-102:000042", "ST6-102:000041", "ST7-101:000029", "ST7-101:000026",
                            "ST7-102:269229");
            assertThat(sum(cheques, "ST6-101")).isEqualByComparingTo("68250");
            assertThat(sum(cheques, "ST7-102")).isEqualByComparingTo("73500");
            assertThat(rows(wb, "Renters")).extracting(r -> r.get("Email")).contains("st7-102@placeholder.invalid");
        }
    }

    @Test
    void aTypedCutOffDateWinsAndNoDateAtAllIsASentence() throws Exception {
        var typed = cutover(service(CutoffFixture.singleBuildingPlan()), CutoffFixture.singleBuilding(),
                LocalDate.of(2026, 11, 1));
        assertThat(typed.cutoffDate()).isEqualTo("2026-11-01");

        String noDate = CutoffFixture.singleBuildingPlan().replace("\"cutoffDate\":\"2026-10-06\"", "\"cutoffDate\":\"\"");
        assertThatThrownBy(() -> cutover(service(noDate), CutoffFixture.singleBuilding(), null))
                .isInstanceOf(AiFormatException.class).hasMessageContaining("Enter the cut-off");

        // A date the model made up (no cell holds it) is not used.
        String madeUp = CutoffFixture.singleBuildingPlan().replace("2026-10-06\"", "2026-10-07\"");
        assertThatThrownBy(() -> cutover(service(madeUp), CutoffFixture.singleBuilding(), null))
                .isInstanceOf(AiFormatException.class).hasMessageContaining("Enter the cut-off");
    }

    @Test
    void aGrossDiscountAndNetRentBecomeAGrossLineWithItsDiscount() throws Exception {
        // The single-building plan, with column F read as the gross and a constant discount.
        String plan = CutoffFixture.singleBuildingPlan().replace(
                "{\"target\":\"Deposit\"",
                "{\"target\":\"Discount\",\"from\":\"CONSTANT\",\"source\":\"\",\"constant\":\"1000\","
                        + "\"transform\":\"AMOUNT\",\"dateOrder\":\"AUTO\",\"splitOn\":\"\",\"splitPart\":0,"
                        + "\"enumMap\":[],\"confidence\":\"LOW\",\"note\":\"\"},{\"target\":\"Deposit\"");
        var result = cutover(service(plan), CutoffFixture.singleBuilding(), null);
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(result.workbook()))) {
            Map<String, String> g01 = rows(wb, "Contracts").get(0);
            assertThat(g01).containsEntry("GrossAmount", "60000.00").containsEntry("DiscountAmount", "1000.00");
            assertThat(sum(rows(wb, "Cheques"), "PCR-G01")).isEqualByComparingTo("62000");
        }
    }

    @Test
    void howItWasPaidDecidesTheMode() {
        assertThat(CutoverAssembler.mode("", "000123", "Sample Bank")).isEqualTo("PDC");
        assertThat(CutoverAssembler.mode("", "TT-0001", "")).isEqualTo("TRANSFER");
        assertThat(CutoverAssembler.mode("", "", "TT")).isEqualTo("TRANSFER");
        assertThat(CutoverAssembler.mode("Bank transfer", "", "")).isEqualTo("TRANSFER");
        assertThat(CutoverAssembler.mode("", "DUE", "")).as("not yet paid, by transfer").isEqualTo("TRANSFER");
        assertThat(CutoverAssembler.mode("", "", "CASH")).isEqualTo("CASH");
        assertThat(CutoverAssembler.mode("Cash", "000123", "")).isEqualTo("CASH");
        assertThat(CutoverAssembler.mode("", "000123", "DUBAI ISLAMIC")).isEqualTo("PDC");
    }

    // ------------------------------------------------------------------ PR #541 review: the assembler's own cases

    private static final LocalDate CUTOFF = LocalDate.of(2026, 10, 1);

    /** One intermediate (AcquisitionSchema) row, as the applier would have produced it. */
    private static FormattedOutput.Row in(String sheet, String sourceSheet, int sourceRow, String... pairs) {
        TemplateSchema.SheetSpec spec = AcquisitionSchema.schema().sheet(sheet).orElseThrow();
        int width = spec.columns().stream().mapToInt(TemplateSchema.ColumnSpec::index).max().orElse(-1) + 1;
        String[] values = new String[width];
        java.util.Arrays.fill(values, "");
        for (int k = 0; k < pairs.length; k += 2) values[spec.column(pairs[k]).orElseThrow().index()] = pairs[k + 1];
        return new FormattedOutput.Row(values, new String[width], sourceSheet, sourceRow);
    }

    private static FormattedOutput.Row lease(int row, String property, String building, String unit, String start,
                                             String end, String rent, String deposit) {
        return in(AcquisitionSchema.LEASES, "Calc", row, "PropertyName", property, "BuildingName", building,
                "UnitNumber", unit, "TenantName", "Tenant " + row, "Email", "t" + row + "@example.com",
                "Phone", "+97150000" + (1000 + row), "StartDate", start, "EndDate", end, "AnnualRent", rent,
                "Deposit", deposit);
    }

    private static FormattedOutput.Row cheque(int row, String property, String building, String unit, String no,
                                              String date, String amount) {
        return in(AcquisitionSchema.INSTRUMENTS, "PDC", row, "PropertyName", property, "BuildingName", building,
                "UnitNumber", unit, "Role", AcquisitionSchema.ROLE_ORIGINAL, "ChequeNumber", no, "ChequeDate", date,
                "Bank", "Sample Bank", "Amount", amount);
    }

    private record Assembled(TemplateSchema schema, FormattedOutput out) {
        List<Map<String, String>> rows(String sheet) {
            TemplateSchema.SheetSpec spec = schema.sheet(sheet).orElseThrow();
            List<Map<String, String>> list = new ArrayList<>();
            for (FormattedOutput.Row r : out.rowsBySheet().get(sheet)) {
                Map<String, String> m = new LinkedHashMap<>();
                for (TemplateSchema.ColumnSpec c : spec.columns()) {
                    m.put(c.name(), r.values()[c.index()]);
                    String f = c.index() < r.flags().length ? r.flags()[c.index()] : null;
                    if (f != null) m.put(c.name() + "!", f);
                }
                list.add(m);
            }
            return list;
        }

        List<String> notes() {
            return out.notes().stream().map(FormattedOutput.Note::detail).toList();
        }
    }

    private Assembled assemble(List<FormattedOutput.Row> properties, List<FormattedOutput.Row> leases,
                               List<FormattedOutput.Row> instruments) throws Exception {
        TemplateSchema schema = TemplateSchema.fromTemplate(templates.generateCutOverTemplate());
        Map<String, List<FormattedOutput.Row>> rows = new LinkedHashMap<>();
        rows.put(AcquisitionSchema.PROPERTIES, properties);
        rows.put(AcquisitionSchema.UNITS, List.of());
        rows.put(AcquisitionSchema.LEASES, leases);
        rows.put(AcquisitionSchema.INSTRUMENTS, instruments);
        return new Assembled(schema, CutoverAssembler.assemble(new FormattedOutput(rows, List.of()), schema, CUTOFF,
                "as you entered it"));
    }

    private static List<Map<String, String>> of(List<Map<String, String>> rows, String contract) {
        return rows.stream().filter(r -> contract.equals(r.get("ContractNumber"))).toList();
    }

    private static Map<String, String> balancing(List<Map<String, String>> cheques, String contract) {
        List<Map<String, String>> b = of(cheques, contract).stream()
                .filter(r -> CutoverAssembler.COLLECTED.equals(r.get("Narration"))).toList();
        return b.isEmpty() ? null : b.get(0);
    }

    /**
     * PR #541 review item 7: fully collected, over-collected, an unreadable or zero rent,
     * a contract starting after the cut-off and one that ended before it.
     */
    @Test
    void eachCollectionStateGetsTheRowsAndFlagsItCalls() throws Exception {
        String p = "Sample Plaza";
        Assembled a = assemble(List.of(), List.of(
                        lease(1, p, "", "U1", "2026-06-01", "2027-05-31", "60000", "3000"),
                        lease(2, p, "", "U2", "2026-06-01", "2027-05-31", "40000", "2000"),
                        lease(3, p, "", "U3", "2026-06-01", "2027-05-31", "TBC", "1000"),
                        lease(4, p, "", "U4", "2026-06-01", "2027-05-31", "0", "1000"),
                        lease(5, p, "", "U5", "2026-11-01", "2027-10-31", "36000", "0"),
                        lease(6, p, "", "U6", "2025-09-01", "2026-08-31", "30000", "1500"),
                        lease(7, p, "", "U7", "2026-06-01", "2027-05-31", "24000", "0"),
                        lease(8, p, "", "U8", "2026-06-01", "2027-05-31", "30000", "0")),
                List.of(cheque(1, p, "", "U1", "000101", "2026-12-01", "31500"),
                        cheque(2, p, "", "U1", "000102", "2027-03-01", "31500"),
                        cheque(3, p, "", "U2", "000201", "2026-12-01", "50000"),
                        cheque(4, p, "", "U5", "000501", "2027-02-01", "18000"),
                        cheque(5, p, "", "U6", "000601", "2026-11-01", "15000"),
                        cheque(6, p, "", "U8", "000801", "2026-12-01", "10000")));
        List<Map<String, String>> contracts = a.rows("Contracts");
        List<Map<String, String>> cheques = a.rows("Cheques");

        assertThat(contracts).filteredOn(c -> "1".equals(c.get("LineNo"))).extracting(c -> c.get("UnitNumber"))
                .as("no contract for an unreadable rent, a zero rent, or a tenancy over before the cut-off")
                .containsExactly("U1", "U2", "U5", "U7", "U8");
        assertThat(a.notes()).anyMatch(n -> n.contains("(unit U3)") && n.contains("rent could not be read"))
                .anyMatch(n -> n.contains("(unit U4)") && n.contains("rent could not be read"))
                .anyMatch(n -> n.contains("(unit U6)") && n.contains("ended on 2026-08-31"))
                .anyMatch(n -> n.contains("for unit U6 were not imported") && n.contains("no running contract"));

        // Fully collected by the handed-over cheques: no balancing row.
        assertThat(balancing(cheques, "SP-U1")).isNull();
        assertThat(of(cheques, "SP-U1")).hasSize(2);
        // Over-collected: no balancing row, and a note that the import will refuse it.
        assertThat(balancing(cheques, "SP-U2")).isNull();
        assertThat(a.notes()).anyMatch(n -> n.startsWith("Contract SP-U2: the cheques (50000.00) are more than"
                + " rent + deposit (42000.00)"));
        // Starting after the cut-off: whatever the cheques leave is flagged CHECK FIRST.
        assertThat(balancing(cheques, "SP-U5")).containsEntry("Amount", "18000.00")
                .hasEntrySatisfying("Amount!", f -> assertThat(f).startsWith(TemplateWorkbookWriter.CHECK_FIRST)
                        .contains("starts on 2026-11-01"));
        // No cheque at all: the whole contract value, flagged CHECK FIRST.
        assertThat(balancing(cheques, "SP-U7")).containsEntry("Amount", "24000.00")
                .containsEntry("ChequeDate", "2026-09-30").containsEntry("Status", "CLEARED")
                .hasEntrySatisfying("Amount!", f -> assertThat(f).startsWith(TemplateWorkbookWriter.CHECK_FIRST)
                        .contains("no handed-over cheque covers any of this contract"));
        // Part collected: an ordinary flag, still on the cell.
        assertThat(balancing(cheques, "SP-U8")).containsEntry("Amount", "20000.00")
                .hasEntrySatisfying("Amount!", f -> assertThat(f).doesNotStartWith(TemplateWorkbookWriter.CHECK_FIRST)
                        .contains("less the handed-over cheques (10000.00)"));
    }

    /** PR #541 review item 4: two towers of one property, both with a flat 101. */
    @Test
    void twoTowersOfOnePropertyKeepTheirOwnFlat101AndItsCheques() throws Exception {
        String p = "Twin Towers";
        Assembled a = assemble(List.of(), List.of(
                        lease(1, p, "Tower A", "101", "2026-06-01", "2027-05-31", "50000", "0"),
                        lease(2, p, "Tower B", "101", "2026-07-01", "2027-06-30", "70000", "0"),
                        lease(3, p, "Tower A", "102", "2026-06-01", "2027-05-31", "40000", "0")),
                List.of(cheque(1, p, "Tower A", "101", "000001", "2026-12-01", "25000"),
                        cheque(2, p, "Tower B", "101", "000002", "2026-12-01", "35000"),
                        cheque(3, p, "", "101", "000003", "2027-01-01", "5000"),
                        cheque(4, p, "", "102", "000004", "2027-01-01", "40000")));
        List<Map<String, String>> contracts = a.rows("Contracts");
        assertThat(contracts).filteredOn(c -> "1".equals(c.get("LineNo")))
                .extracting(c -> c.get("ContractNumber") + "@" + c.get("BuildingName") + "/" + c.get("UnitNumber"))
                .as("both contracts kept, each naming its tower")
                .containsExactly("TT-TOWERA-101@Tower A/101", "TT-TOWERB-101@Tower B/101", "TT-102@Tower A/102");
        assertThat(a.rows("Units")).extracting(u -> u.get("BuildingName") + "/" + u.get("UnitNumber"))
                .containsExactlyInAnyOrder("Tower A/101", "Tower B/101", "Tower A/102");
        List<Map<String, String>> cheques = a.rows("Cheques");
        assertThat(of(cheques, "TT-TOWERA-101")).extracting(c -> c.get("ChequeNumber")).contains("000001")
                .doesNotContain("000002", "000003");
        assertThat(of(cheques, "TT-TOWERB-101")).extracting(c -> c.get("ChequeNumber")).contains("000002")
                .doesNotContain("000001", "000003");
        assertThat(balancing(cheques, "TT-TOWERB-101")).containsEntry("Amount", "35000.00");
        // A row naming no tower goes to the only flat of that number, never to a shared one.
        assertThat(of(cheques, "TT-102")).extracting(c -> c.get("ChequeNumber")).containsExactly("000004");
        assertThat(a.notes()).anyMatch(n -> n.contains("for unit 101 were not imported")
                && n.contains("more than one building of Twin Towers"));
    }

    /**
     * PR #541 follow-up: the cheque rows name a building, the contract row does not. The
     * only contract of that flat number in the property takes them instead of losing them.
     */
    @Test
    void chequesNamingABuildingFindTheOnlyContractOfThatFlat() throws Exception {
        String p = "Garden Court";
        Assembled a = assemble(List.of(), List.of(
                        lease(1, p, "", "201", "2026-06-01", "2027-05-31", "40000", "0"),
                        lease(2, p, "", "202", "2026-06-01", "2027-05-31", "30000", "0")),
                List.of(cheque(1, p, "Block C", "201", "000201", "2026-12-01", "20000"),
                        cheque(2, p, "Block C", "201", "000202", "2027-03-01", "20000")));
        List<Map<String, String>> cheques = a.rows("Cheques");
        assertThat(of(cheques, "GC-201")).extracting(c -> c.get("ChequeNumber"))
                .containsExactly("000201", "000202");
        assertThat(balancing(cheques, "GC-201")).as("fully covered").isNull();
        assertThat(a.notes()).noneMatch(n -> n.contains("were not imported"));
    }

    /** PR #541 review item 6: a commercial property's rent is flagged for VAT, the deposit is not. */
    @Test
    void aCommercialPropertysRentIsFlaggedForVat() throws Exception {
        Assembled a = assemble(
                List.of(in(AcquisitionSchema.PROPERTIES, "Calc", 1, "PropertyName", "Trade Point", "Emirate", "DUBAI",
                        "Type", "COMMERCIAL")),
                List.of(lease(2, "Trade Point", "", "S1", "2026-06-01", "2027-05-31", "90000", "9000")),
                List.of());
        List<Map<String, String>> lines = a.rows("Contracts");
        assertThat(lines.get(0)).containsEntry("ChargeTypeCode", "RENT").containsEntry("VatApplicable", "false")
                .hasEntrySatisfying("VatApplicable!", f -> assertThat(f).contains("commercial property")
                        .contains("5% VAT"));
        assertThat(lines.get(1)).containsEntry("ChargeTypeCode", "SECURITY_DEPOSIT").doesNotContainKey("VatApplicable!");
        assertThat(a.notes()).anyMatch(n -> n.startsWith("VAT: the file does not say whether the rent of Trade Point"));

        Assembled residential = assemble(List.of(), List.of(lease(2, "Home Court", "", "1", "2026-06-01",
                "2027-05-31", "50000", "0")), List.of());
        assertThat(residential.rows("Contracts").get(0)).doesNotContainKey("VatApplicable!");
    }

    /**
     * PR #541 review item 1: the workbook carries its cut-off date (Notes B2) for the
     * upload to put on the batch, and every highlighted cell says why; CHECK FIRST cells
     * are orange. 18 Dec 2026: the why is a Notes row naming the cell ("Cheques!H5", a
     * link to it), never a comment on the cell (a few hundred comments made the upload
     * refuse the workbook as a zip bomb).
     */
    @Test
    void theWorkbookCarriesItsCutOffDateAndEveryHighlightExplainsItself() throws Exception {
        var result = cutover(service(CutoffFixture.singleBuildingPlan()), CutoffFixture.singleBuilding(), null);
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(result.workbook()))) {
            assertThat(com.datagami.rentaxis.core.service.cutover.CutoverMarker.read(wb))
                    .contains(LocalDate.of(2026, 10, 6));
            assertThat(wb.getSheet("Notes").getRow(1).getCell(0).getStringCellValue())
                    .isEqualTo(com.datagami.rentaxis.core.service.cutover.CutoverMarker.LABEL);

            Sheet cheques = wb.getSheet("Cheques");
            Row h = cheques.getRow(0);
            int amount = -1, narration = -1;
            for (int c = 0; c < h.getLastCellNum(); c++) {
                if ("Amount".equals(h.getCell(c).getStringCellValue())) amount = c;
                if ("Narration".equals(h.getCell(c).getStringCellValue())) narration = c;
            }
            Map<String, String> whyByRef = new HashMap<>();
            Sheet notes = wb.getSheet("Notes");
            assertThat(notes.getRow(2).getCell(4).getStringCellValue()).isEqualTo("Cell");
            for (int r = 3; r <= notes.getLastRowNum(); r++) {
                Cell ref = notes.getRow(r).getCell(4);
                if (ref == null) continue;
                assertThat(ref.getHyperlink()).as("Notes row " + (r + 1) + " links to its cell").isNotNull();
                assertThat(ref.getHyperlink().getAddress()).isEqualTo(ref.getStringCellValue());
                whyByRef.put(ref.getStringCellValue(), notes.getRow(r).getCell(5).getStringCellValue());
            }
            int balancing = 0, orange = 0;
            for (int r = 1; r <= cheques.getLastRowNum(); r++) {
                Row row = cheques.getRow(r);
                if (!CutoverAssembler.COLLECTED.equals(row.getCell(narration).getStringCellValue())) continue;
                balancing++;
                Cell cell = row.getCell(amount);
                assertThat(cell.getCellStyle().getFillPattern()).isEqualTo(FillPatternType.SOLID_FOREGROUND);
                assertThat(cell.getCellComment()).as("row " + (r + 1) + ": no comment on the cell").isNull();
                String ref = new org.apache.poi.ss.util.CellReference("Cheques", r, amount, false, false).formatAsString();
                assertThat(whyByRef).as("the Notes sheet lists " + ref).containsKey(ref);
                String why = whyByRef.get(ref);
                if (why.startsWith(TemplateWorkbookWriter.CHECK_FIRST)) {
                    orange++;
                    assertThat(cell.getCellStyle().getFillForegroundColor())
                            .isEqualTo(org.apache.poi.ss.usermodel.IndexedColors.LIGHT_ORANGE.getIndex());
                } else {
                    assertThat(cell.getCellStyle().getFillForegroundColor())
                            .isEqualTo(org.apache.poi.ss.usermodel.IndexedColors.YELLOW.getIndex());
                }
            }
            assertThat(balancing).isEqualTo(5);
            assertThat(orange).as("G05 has no handed-over cheque").isPositive();
        }
    }

    /** Without a marker, a cut-over workbook reads as hand-made; a marker with a bad date is a sentence. */
    @Test
    void aWorkbookWithoutTheMarkerIsHandMadeAndABadDateIsRefused() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(templates.generateCutOverTemplate()))) {
            assertThat(com.datagami.rentaxis.core.service.cutover.CutoverMarker.read(wb)).isEmpty();
            assertThat(com.datagami.rentaxis.core.service.cutover.CutoverMarker.problem(wb)).isNull();
            Sheet notes = wb.createSheet("Notes");
            com.datagami.rentaxis.core.service.cutover.CutoverMarker.write(notes, LocalDate.of(2026, 10, 6));
            notes.getRow(1).getCell(1).setCellValue("6 Oct");
            assertThat(com.datagami.rentaxis.core.service.cutover.CutoverMarker.problem(wb))
                    .contains("Cell B2 of the Notes sheet").contains("'6 Oct'");
        }
    }
}
