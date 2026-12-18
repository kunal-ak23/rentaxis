package com.datagami.rentaxis.core.service.aiformat;

import com.datagami.rentaxis.api.dto.ImportErrorDTO;
import com.datagami.rentaxis.core.service.PortfolioImportService;
import com.datagami.rentaxis.core.service.PortfolioTemplateService;
import com.datagami.rentaxis.core.service.cutover.CutoverFixture;
import com.datagami.rentaxis.core.service.importpreview.ImportPlan;
import com.datagami.rentaxis.core.service.importpreview.ImportPreviewService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.ImportPreview;
import com.datagami.rentaxis.domain.repository.ImportPreviewRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.io.ByteArrayInputStream;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 18 Dec 2026: a client ran a building's file through "Let AI format it" (95 units, 60
 * renters, 56 contracts, 320 cheques, hundreds of highlighted cells) and uploaded the
 * workbook it gave back. The upload refused it as a zip bomb. Deleting the cell comments
 * the formatter had put on every highlighted cell made it upload. The formatter no longer
 * writes them; the guard's ratio is unchanged (PR #561 review).
 *
 * <p>This is that workbook at that size, written by the real {@link TemplateWorkbookWriter}
 * on the live cut-over template, uploaded through the same door the screen uses
 * (a staged preview, {@link PortfolioImportService#previewAsync}, which opens it through
 * {@code WorkbookGuard}): it must preview with every row counted and no error.</p>
 */
@SpringBootTest
class FormattedWorkbookUploadIT extends AbstractPostgresIT {

    static final int UNITS = 95;
    static final int RENTERS = 60;
    static final int CONTRACTS = 56;
    /** Contracts 1–40 carry six cheques (deposit and five rent), 41–56 five (deposit and four): 320. */
    static final int CHEQUES = 40 * 6 + 16 * 5;

    @Autowired CutoverFixture fixture;
    @Autowired PortfolioImportService importService;
    @Autowired PortfolioTemplateService templates;
    @Autowired ImportPreviewService previews;
    @Autowired ImportPreviewRepository previewRepo;

    UUID tenantId;
    UUID userId;

    @BeforeEach
    void setUp() {
        tenantId = fixture.newCutOverTenant("AI-FLAGS");
        userId = fixture.authenticateAsTenantAdmin();
    }

    @AfterEach
    void clear() {
        TenantContextHolder.clear();
        fixture.clearAuthentication();
    }

    @Test
    void theFormattersWorkbookWithHundredsOfHighlightedCellsUploadsAndPreviews() throws Exception {
        byte[] template = templates.generateCutOverTemplate();
        TemplateSchema schema = TemplateSchema.fromTemplate(template);
        FormattedOutput output = clientSizedOutput(schema);
        assertThat(output.flaggedCells()).as("hundreds of highlighted cells").isGreaterThan(300);

        byte[] formatted = TemplateWorkbookWriter.write(template, schema, output, "Formatted by AI (test)",
                LocalDate.of(2026, 10, 1));
        System.out.println("AI-format upload repro: " + formatted.length + " bytes, "
                + output.flaggedCells() + " flagged cells; tightest parts:\n" + tightestParts(formatted));

        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(formatted))) {
            for (String sheet : List.of("Units", "Contracts", "Cheques")) {
                for (int r = 1; r <= wb.getSheet(sheet).getLastRowNum(); r++) {
                    for (var cell : wb.getSheet(sheet).getRow(r)) {
                        assertThat(cell.getCellComment()).as(sheet + " row " + (r + 1) + ": no cell comment").isNull();
                    }
                }
            }
            // Every highlighted cell is a Notes row naming it, linked.
            var notes = wb.getSheet(TemplateWorkbookWriter.NOTES_SHEET);
            int linked = 0;
            for (int r = 3; r <= notes.getLastRowNum(); r++) {
                var ref = notes.getRow(r).getCell(4);
                if (ref != null && ref.getHyperlink() != null) linked++;
            }
            assertThat(linked).isEqualTo(output.flaggedCells());
        }

        assertPreviewsInFull(preview(formatted));
    }

    /**
     * The workbook an older "Let AI format it" download is (a comment on every highlighted
     * cell, as the client uploaded it). Its comment drawing (vmlDrawing3.vml, the Cheques
     * sheet's 320 comments) packs to 0.03, under the 0.05 ratio, and the ratio is not relaxed
     * for comments (PR #561 review): it is refused, but with the coded sentence that tells
     * the user to remove the comments, which is what made the client's file upload.
     */
    @Test
    void theOlderDownloadWithACommentOnEveryHighlightedCellIsRefusedWithAdvice() throws Exception {
        byte[] template = templates.generateCutOverTemplate();
        TemplateSchema schema = TemplateSchema.fromTemplate(template);
        FormattedOutput output = clientSizedOutput(schema);
        byte[] formatted = withCommentsOnHighlightedCells(schema, output,
                TemplateWorkbookWriter.write(template, schema, output, "Formatted by AI (test)", LocalDate.of(2026, 10, 1)));
        System.out.println("AI-format older download: " + formatted.length + " bytes; tightest parts:\n"
                + tightestParts(formatted));

        assertRefusedWithAdvice(preview(formatted));
    }

    /** A zip bomb through the same door: one file-level row, coded, that says what to do. */
    @Test
    void aZipBombIsRefusedWithTheCodedSentence() throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("xl/worksheets/sheet1.xml"));
            byte[] chunk = "<row><c><v>0</v></c></row>".repeat(4096).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            for (long written = 0; written < 50L * 1024 * 1024; written += chunk.length) zip.write(chunk);
            zip.closeEntry();
        }

        assertRefusedWithAdvice(preview(out.toByteArray()));
    }

    /**
     * PR #561 review B1, through the upload: a sheet hidden from the JDK-read pre-scan behind
     * a first entry whose data descriptor has 8-byte sizes is still refused, by POI's ratio.
     */
    @Test
    void aPartHiddenBehindADataDescriptorIsRefusedWithTheCodedSentence() throws Exception {
        byte[] bytes = com.datagami.rentaxis.core.service.WorkbookGuardTest.desynced("xl/worksheets/sheet1.xml",
                com.datagami.rentaxis.core.service.WorkbookGuardTest.noteLikeXml(4L * 1024 * 1024));
        assertRefusedWithAdvice(preview(bytes));
    }

    private static void assertRefusedWithAdvice(ImportPlan.Preview plan) {
        assertThat(plan.errors()).singleElement().satisfies(e -> {
            assertThat(e.getCode()).isEqualTo(com.datagami.rentaxis.core.service.WorkbookGuard.UNREADABLE_CODE);
            assertThat(e.getMessage()).isEqualTo(com.datagami.rentaxis.core.service.WorkbookGuard.UNREADABLE)
                    .doesNotContainIgnoringCase("zip bomb");
        });
    }

    private static void assertPreviewsInFull(ImportPlan.Preview plan) {
        assertThat(plan.errors())
                .as(plan.errors().stream().map(ImportErrorDTO::toString).collect(Collectors.joining("\n")))
                .isEmpty();
        assertThat(plan.summary().get(ImportPlan.Kind.UNIT).create()).isEqualTo(UNITS);
        assertThat(plan.summary().get(ImportPlan.Kind.RENTER).create()).isEqualTo(RENTERS);
        assertThat(plan.summary().get(ImportPlan.Kind.CONTRACT).create()).isEqualTo(CONTRACTS);
        assertThat(plan.summary().get(ImportPlan.Kind.CHEQUE).create()).isEqualTo(CHEQUES);
    }

    /** A comment on every highlighted cell, the way the writer put them before 18 Dec 2026. */
    static byte[] withCommentsOnHighlightedCells(TemplateSchema schema, FormattedOutput output, byte[] workbook)
            throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(workbook))) {
            var factory = wb.getCreationHelper();
            for (TemplateSchema.SheetSpec s : schema.sheets()) {
                var sheet = wb.getSheet(s.name());
                var drawing = sheet.createDrawingPatriarch();
                List<FormattedOutput.Row> rows = output.rowsBySheet().get(s.name());
                for (int i = 0; i < rows.size(); i++) {
                    for (int c = 0; c < rows.get(i).flags().length; c++) {
                        String flag = rows.get(i).flags()[c];
                        if (flag == null) continue;
                        var anchor = factory.createClientAnchor();
                        anchor.setCol1(c + 1);
                        anchor.setCol2(c + 5);
                        anchor.setRow1(i + 1);
                        anchor.setRow2(i + 5);
                        var comment = drawing.createCellComment(anchor);
                        comment.setString(factory.createRichTextString(flag));
                        comment.setAuthor("Miftah AI format");
                        sheet.getRow(i + 1).getCell(c).setCellComment(comment);
                    }
                }
            }
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            wb.write(out);
            return out.toByteArray();
        }
    }

    // ------------------------------------------------------------------ the workbook

    /**
     * What the cut-over assembler hands the writer for a file of the client's size: one
     * property, 95 units (56 let), 60 renters, 56 contracts of two lines, 320 cheques; every
     * unit type, every cheque date and every rent highlighted with a reason, the way the
     * formatter flags a guessed type, a day-first date and a rent it balanced.
     */
    static FormattedOutput clientSizedOutput(TemplateSchema schema) {
        Map<String, List<FormattedOutput.Row>> rows = new LinkedHashMap<>();
        for (TemplateSchema.SheetSpec s : schema.sheets()) rows.put(s.name(), new ArrayList<>());

        String property = "Tower A";
        Map<String, String> p = new LinkedHashMap<>();
        p.put("PropertyName", property);
        p.put("Emirate", "DUBAI");
        p.put("Address", "Plot 1, Sample District");
        p.put("Type", "RESIDENTIAL");
        for (int i = 0; i < CutoverFixture.SAMPLE_ACCOUNTS.size(); i++) {
            p.put(schema.sheet("Properties").orElseThrow().columns().get(CutoverFixture.FIRST_ACCOUNT_COLUMN + i).name(),
                    CutoverFixture.SAMPLE_ACCOUNTS.get(i));
        }
        rows.get("Properties").add(row(schema, "Properties", p, Map.of(), 4));

        for (int u = 1; u <= UNITS; u++) {
            rows.get("Units").add(row(schema, "Units",
                    Map.of("PropertyName", property, "UnitNumber", unit(u), "UnitType", "BHK1",
                            "SizeSqft", "850", "ExpectedRent", "48000"),
                    Map.of("UnitType", "Unit type read as BHK1 from \"1 B/R hall\"; check it"), 5 + u));
        }
        for (int r = 1; r <= RENTERS; r++) {
            rows.get("Renters").add(row(schema, "Renters",
                    Map.of("Name", "Test Renter " + r, "Email", email(r), "Phone", "+97150000" + String.format("%04d", r)),
                    Map.of(), 5 + r));
        }
        for (int c = 1; c <= CONTRACTS; c++) {
            String number = "TA-" + String.format("%04d", c);
            Map<String, String> rent = new LinkedHashMap<>();
            rent.put("ContractNumber", number);
            rent.put("PropertyName", property);
            rent.put("UnitNumber", unit(c));
            rent.put("RenterEmail", email(c));
            rent.put("ContractDate", "2026-08-20");
            rent.put("StartDate", "2026-09-01");
            rent.put("EndDate", "2027-08-31");
            rent.put("LineNo", "1");
            rent.put("ChargeTypeCode", "RENT");
            rent.put("GrossAmount", "40000.00");
            rent.put("DiscountAmount", "0");
            rent.put("VatApplicable", "false");
            rent.put("Narration", "Annual rent");
            String rentFlag = (c % 4 == 0 ? TemplateWorkbookWriter.CHECK_FIRST : "")
                    + "Annual rent 40,000 read from the cut-off sheet; it does not match the unit's expected rent 48,000";
            rows.get("Contracts").add(row(schema, "Contracts", rent, Map.of("GrossAmount", rentFlag), 5 + c));
            rows.get("Contracts").add(row(schema, "Contracts",
                    Map.of("ContractNumber", number, "LineNo", "2", "ChargeTypeCode", "SECURITY_DEPOSIT",
                            "GrossAmount", "2000.00", "DiscountAmount", "0", "VatApplicable", "false",
                            "Narration", "Security deposit"),
                    Map.of(), 5 + c));

            int rentCheques = c <= 40 ? 5 : 4;
            String each = c <= 40 ? "8000.00" : "10000.00";
            cheque(schema, rows, number, 1, "2026-08-20", "2000.00", "Deposit", c * 10);
            for (int k = 1; k <= rentCheques; k++) {
                cheque(schema, rows, number, k + 1, LocalDate.of(2026, 9, 1).plusMonths((k - 1) * 2L).toString(),
                        each, "Rent " + k + "/" + rentCheques, c * 10 + k);
            }
        }

        List<FormattedOutput.Note> notes = new ArrayList<>();
        notes.add(new FormattedOutput.Note(FormattedOutput.NoteType.ASSUMPTION, null, null, null,
                "Contracts: one per let unit; line 1 RENT is the annual rent"));
        // The CHECK_CELL notes the assembler adds, one per highlighted cell (CutoverAssembler).
        for (TemplateSchema.SheetSpec s : schema.sheets()) {
            List<FormattedOutput.Row> rs = rows.get(s.name());
            for (int r = 0; r < rs.size(); r++) {
                for (TemplateSchema.ColumnSpec col : s.columns()) {
                    String f = rs.get(r).flags()[col.index()];
                    if (f != null) {
                        notes.add(new FormattedOutput.Note(FormattedOutput.NoteType.CHECK_CELL, s.name(), r + 2,
                                col.name(), f + " (from '" + rs.get(r).sourceSheet() + "' row "
                                + rs.get(r).sourceRow() + ")"));
                    }
                }
            }
        }
        return new FormattedOutput(rows, notes);
    }

    private static void cheque(TemplateSchema schema, Map<String, List<FormattedOutput.Row>> rows, String contract,
                               int seq, String date, String amount, String narration, int source) {
        Map<String, String> v = new LinkedHashMap<>();
        v.put("ContractNumber", contract);
        v.put("SeqNo", String.valueOf(seq));
        v.put("PostingDate", "2026-08-20");
        v.put("ChequeNumber", String.valueOf(700000 + rows.get("Cheques").size()));
        v.put("ChequeDate", date);
        v.put("PayeeBank", "Sample Bank");
        v.put("Amount", amount);
        v.put("Narration", narration);
        v.put("Mode", "PDC");
        v.put("Status", "REGISTERED");
        v.put("RoutingNo", "302620122");
        v.put("AccountNo", "0101234567001");
        rows.get("Cheques").add(row(schema, "Cheques", v,
                Map.of("ChequeDate", "Cheque date read day-first from \"" + date.substring(8) + "/" + date.substring(5, 7)
                        + "/" + date.substring(0, 4) + "\"; check it against the cheque"),
                source));
    }

    private static FormattedOutput.Row row(TemplateSchema schema, String sheet, Map<String, String> values,
                                           Map<String, String> flags, int sourceRow) {
        TemplateSchema.SheetSpec spec = schema.sheet(sheet).orElseThrow();
        int width = spec.columns().stream().mapToInt(TemplateSchema.ColumnSpec::index).max().orElse(0) + 1;
        String[] v = new String[width];
        String[] f = new String[width];
        java.util.Arrays.fill(v, "");
        values.forEach((k, val) -> spec.column(k).ifPresent(c -> v[c.index()] = val));
        flags.forEach((k, val) -> spec.column(k).ifPresent(c -> f[c.index()] = val));
        return new FormattedOutput.Row(v, f, "Cut-off Sheet", sourceRow);
    }

    private static String unit(int u) {
        return String.valueOf(100 * (1 + (u - 1) / 20) + 1 + (u - 1) % 20);
    }

    private static String email(int r) {
        return "renter" + r + "@example.com";
    }

    // ------------------------------------------------------------------ the upload

    private ImportPlan.Preview preview(byte[] bytes) throws Exception {
        ImportPreview p = previews.startWorkbook(ImportPreview.Kind.CUTOVER, "formatted.xlsx", bytes, userId);
        importService.previewAsync(p.getId(), tenantId);
        long deadline = System.currentTimeMillis() + 120_000;
        while (System.currentTimeMillis() < deadline) {
            ImportPreview.Status s = previewRepo.findByIdAndTenantId(p.getId(), tenantId).orElseThrow().getStatus();
            if (s != ImportPreview.Status.PREVIEWING) {
                assertThat(s).isEqualTo(ImportPreview.Status.READY);
                return previews.get(p.getId(), ImportPreview.Kind.CUTOVER).plan();
            }
            Thread.sleep(100);
        }
        throw new AssertionError("preview never finished");
    }

    /** Each part of the archive with its packed/unpacked ratio, tightest first: what a ratio check sees. */
    static String tightestParts(byte[] xlsx) throws Exception {
        record Part(String name, long packed, long unpacked) {
            double ratio() { return unpacked == 0 ? 1 : (double) packed / unpacked; }
        }
        List<Part> parts = new ArrayList<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(xlsx))) {
            ZipEntry e;
            while ((e = zip.getNextEntry()) != null) {
                long unpacked = zip.readAllBytes().length;
                parts.add(new Part(e.getName(), e.getCompressedSize(), unpacked));
            }
        }
        return parts.stream().sorted(java.util.Comparator.comparingDouble(Part::ratio)).limit(8)
                .map(x -> String.format("  %-40s packed %9d  unpacked %10d  ratio %.4f", x.name(), x.packed(),
                        x.unpacked(), x.ratio()))
                .collect(Collectors.joining("\n"));
    }
}
