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
}
