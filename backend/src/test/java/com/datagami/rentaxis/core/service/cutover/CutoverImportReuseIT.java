package com.datagami.rentaxis.core.service.cutover;

import com.datagami.rentaxis.core.service.PortfolioImportService;
import com.datagami.rentaxis.core.service.importpreview.ImportPlan;
import com.datagami.rentaxis.core.service.importpreview.ImportPreviewService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.ImportJob;
import com.datagami.rentaxis.domain.entity.ImportPreview;
import com.datagami.rentaxis.domain.entity.enums.ImportBatchStatus;
import com.datagami.rentaxis.domain.repository.ImportJobRepository;
import com.datagami.rentaxis.domain.repository.ImportPreviewRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Ruling 10 Dec 2026 for the cut-over import: reuse, don't refuse — and a dry run first.
 *
 * <p>Workbook 1 is the shipped template plus a unit (A-104) and a renter (Sample Renter
 * Three) that no contract names. Workbook 2 lists the same property, units and renters
 * again, one unit (A-102) with a different rent, one new unit (A-103), and one new
 * contract (SAMPLE-0003) that puts Renter Three in A-104. Its two template contracts are
 * the same contracts workbook 1 made, so they are skipped with their cheques.</p>
 *
 * <p>The point the ruling turns on: discarding or reversing workbook 2's batch never
 * deletes or alters anything it did not create. A-104 and Renter Three are the
 * mutation-check targets — nothing else refers to them, so if the persist linked a
 * reused row to the batch, the discard would delete it.</p>
 */
@SpringBootTest
class CutoverImportReuseIT extends AbstractPostgresIT {

    @Autowired CutoverFixture fixture;
    @Autowired PortfolioImportService importService;
    @Autowired ImportPreviewService previews;
    @Autowired ImportPreviewRepository previewRepo;
    @Autowired ImportJobRepository jobs;
    @Autowired ContractImportPostService postService;
    @Autowired ImportBatchDiscardService discardService;
    @Autowired ImportBatchService batches;
    @Autowired JdbcTemplate jdbc;

    UUID tenantId;
    UUID userId;

    @BeforeEach
    void setUp() {
        tenantId = fixture.newCutOverTenant("REUSE");
        userId = fixture.authenticateAsTenantAdmin();
    }

    @AfterEach
    void clear() {
        TenantContextHolder.clear();
        fixture.clearAuthentication();
    }

    // ------------------------------------------------------------------
    // the workbooks
    // ------------------------------------------------------------------

    private static void row(Sheet s, int r, String... values) {
        Row row = s.createRow(r);
        for (int c = 0; c < values.length; c++) row.createCell(c).setCellValue(values[c]);
    }

    /** The template, plus A-104 and Renter Three, which no contract of this workbook names. */
    private Workbook workbook1() throws Exception {
        Workbook wb = fixture.template();
        row(wb.getSheet("Units"), 3, "Sample Tower", "", "A-104", "STUDIO", "400", "SQFT", "30000", "");
        row(wb.getSheet("Renters"), 3, "Sample Renter Three", "", "sample.renter.three@example.com", "+971500000003");
        return wb;
    }

    /**
     * Workbook 1 again, A-102's rent typed differently, a new unit A-103, and a new
     * contract SAMPLE-0003 (Renter Three in A-104) with its one cheque.
     */
    private Workbook workbook2() throws Exception {
        Workbook wb = workbook1();
        CutoverFixture.set(wb, "Units", 2, 6, "25000");
        row(wb.getSheet("Units"), 4, "Sample Tower", "", "A-103", "BHK2", "1200", "SQFT", "70000", "");
        row(wb.getSheet("Contracts"), 4, "SAMPLE-0003", "EJ-2026-0003", "Sample Tower", "", "A-104",
                "sample.renter.three@example.com", "2026-09-11", "2026-09-15", "2027-09-14", "",
                "1", "RENT", "", "30000.00", "0", "false", "Annual rent");
        row(wb.getSheet("Cheques"), 4, "SAMPLE-0003", "1", "2026-09-11", "100004", "2026-09-15", "Sample Bank", "",
                "30000.00", "Rent", "PDC", "REGISTERED", "", "", "", "302620122", "1012345678901");
        return wb;
    }

    // ------------------------------------------------------------------
    // preview → approve, the way the screen drives it
    // ------------------------------------------------------------------

    private UUID preview(Workbook wb) throws Exception {
        ImportPreview p = previews.startWorkbook(ImportPreview.Kind.CUTOVER, "cutover.xlsx", fixture.bytesOf(wb), userId);
        importService.previewAsync(p.getId(), tenantId);
        long deadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < deadline) {
            ImportPreview.Status s = previewRepo.findByIdAndTenantId(p.getId(), tenantId).orElseThrow().getStatus();
            if (s != ImportPreview.Status.PREVIEWING) {
                assertThat(s).isEqualTo(ImportPreview.Status.READY);
                return p.getId();
            }
            Thread.sleep(100);
        }
        throw new AssertionError("preview never finished");
    }

    private ImportPlan.Preview plan(UUID previewId) {
        return previews.get(previewId, ImportPreview.Kind.CUTOVER).plan();
    }

    private ImportJob approve(UUID previewId) throws Exception {
        ImportPreviewService.Approved a = previews.approveWorkbook(previewId, ImportPreview.Kind.CUTOVER, userId);
        if (a.started()) importService.applyPreviewAsync(previewId, tenantId, null);
        return awaitTerminal(a.jobId());
    }

    private ImportJob awaitTerminal(UUID jobId) throws Exception {
        long deadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < deadline) {
            ImportJob job = jobs.findById(jobId).orElseThrow();
            String s = job.getStatus();
            if ("COMPLETED".equals(s) || "VALIDATION_FAILED".equals(s) || "FAILED".equals(s)) return job;
            Thread.sleep(100);
        }
        throw new AssertionError("job " + jobId + " never finished");
    }

    private UUID importApproved(Workbook wb) throws Exception {
        ImportJob job = approve(preview(wb));
        assertThat(job.getStatus()).as(job.getErrors()).isEqualTo("COMPLETED");
        return job.getImportBatchId();
    }

    /** Every table an import writes, counted for this organisation. */
    private Map<String, Long> counts() {
        Map<String, Long> out = new LinkedHashMap<>();
        for (String t : List.of("properties", "buildings", "units", "renters", "leases", "cheques",
                "journal_entries", "import_batches", "parking_spots", "property_account_mappings")) {
            out.put(t, jdbc.queryForObject("select count(*) from " + t + " where tenant_id = ?", Long.class, tenantId));
        }
        return out;
    }

    private long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    private UUID unitId(String number) {
        return jdbc.queryForObject("select id from units where tenant_id = ? and unit_number = ?", UUID.class,
                tenantId, number);
    }

    private static List<ImportPlan.Row> rows(ImportPlan.Preview p, ImportPlan.Kind kind, ImportPlan.Action action) {
        return p.rows().stream().filter(r -> r.kind() == kind && r.action() == action).toList();
    }

    // ------------------------------------------------------------------
    // the tests
    // ------------------------------------------------------------------

    @Test
    void theSecondWorkbookReusesWhatTheFirstMadeAndListsTheDifferences() throws Exception {
        importApproved(workbook1());
        Map<String, Long> before = counts();
        BigDecimal rentBefore = jdbc.queryForObject("select expected_rent from units where id = ?", BigDecimal.class,
                unitId("A-102"));

        UUID previewId;
        try (Workbook wb = workbook2()) {
            previewId = preview(wb);
        }
        // The preview writes nothing.
        assertThat(counts()).isEqualTo(before);

        ImportPlan.Preview p = plan(previewId);
        assertThat(p.canApprove()).isTrue();
        assertThat(p.summary().get(ImportPlan.Kind.PROPERTY)).isEqualTo(new ImportPlan.Counts(0, 1, 0, 0));
        assertThat(p.summary().get(ImportPlan.Kind.UNIT)).isEqualTo(new ImportPlan.Counts(1, 3, 0, 0));
        assertThat(p.summary().get(ImportPlan.Kind.RENTER)).isEqualTo(new ImportPlan.Counts(0, 3, 0, 0));
        assertThat(p.summary().get(ImportPlan.Kind.CONTRACT)).isEqualTo(new ImportPlan.Counts(1, 0, 2, 0));
        assertThat(p.summary().get(ImportPlan.Kind.CHEQUE)).isEqualTo(new ImportPlan.Counts(1, 0, 3, 0));
        assertThat(rows(p, ImportPlan.Kind.UNIT, ImportPlan.Action.REUSE))
                .filteredOn(r -> r.label().endsWith("A-102")).singleElement()
                .satisfies(r -> assertThat(r.differences()).singleElement().satisfies(d -> {
                    assertThat(d.field()).isEqualTo("ExpectedRent");
                    assertThat(d.sheetValue()).isEqualTo("25,000.00");
                    assertThat(d.storedValue()).isEqualTo("21,000.00");
                }));
        assertThat(p.warnings()).filteredOn(w -> w.getMessage().contains("not imported again")).hasSize(2);

        ImportJob job = approve(previewId);
        assertThat(job.getStatus()).as(job.getErrors()).isEqualTo("COMPLETED");
        Map<String, Long> after = counts();
        // Approve applied exactly what the preview listed: one unit, one contract, one cheque, one batch.
        assertThat(after.get("properties")).isEqualTo(before.get("properties"));
        assertThat(after.get("buildings")).isEqualTo(before.get("buildings"));
        assertThat(after.get("units")).isEqualTo(before.get("units") + 1);
        assertThat(after.get("renters")).isEqualTo(before.get("renters"));
        assertThat(after.get("leases")).isEqualTo(before.get("leases") + 1);
        assertThat(after.get("cheques")).isEqualTo(before.get("cheques") + 1);
        assertThat(after.get("import_batches")).isEqualTo(before.get("import_batches") + 1);
        assertThat(after.get("parking_spots")).isEqualTo(before.get("parking_spots"));
        // No remap: the existing property's ledger mappings are untouched.
        assertThat(after.get("property_account_mappings")).isEqualTo(before.get("property_account_mappings"));
        assertThat(jdbc.queryForObject("select expected_rent from units where id = ?", BigDecimal.class,
                unitId("A-102"))).isEqualByComparingTo(rentBefore);
        assertThat(job.getUnitsCreated()).isEqualTo(1);
        assertThat(job.getPropertiesCreated()).isZero();
        assertThat(job.getRentersCreated()).isZero();
    }

    /** The one correctness point the ruling turns on, for discard. */
    @Test
    void discardingTheSecondBatchLeavesEverythingItReusedIntact() throws Exception {
        UUID batch1 = importApproved(workbook1());
        Map<String, Long> afterFirst = counts();
        UUID a104 = unitId("A-104");
        UUID renterThree = jdbc.queryForObject("select id from renters where tenant_id = ? and email = ?",
                UUID.class, tenantId, "sample.renter.three@example.com");

        UUID batch2;
        try (Workbook wb = workbook2()) {
            batch2 = importApproved(wb);
        }
        List<String> linked = batches.createdEntities(batch2).stream().map(e -> e.getEntityType().name()).toList();

        var result = discardService.discard(batch2);
        // The unit and the renter nothing else refers to — what a wrong link would delete.
        assertThat(count("select count(*) from units where id = ?", a104)).isOne();
        assertThat(count("select count(*) from renters where id = ?", renterThree)).isOne();
        assertThat(result.kept()).isEmpty();
        Map<String, Long> afterDiscard = counts();
        // The discarded batch's own row stays (DISCARDED); everything else is as batch 1 left it.
        assertThat(afterDiscard.remove("import_batches")).isEqualTo(afterFirst.remove("import_batches") + 1);
        assertThat(afterDiscard).isEqualTo(afterFirst);
        assertThat(batches.get(batch2).getStatus()).isEqualTo(ImportBatchStatus.DISCARDED);
        assertThat(count("select count(*) from units where id = ?", a104)).isOne();
        assertThat(count("select count(*) from renters where id = ?", renterThree)).isOne();
        assertThat(count("select count(*) from units where tenant_id = ? and unit_number = 'A-103'", tenantId)).isZero();
        assertThat(batches.get(batch1).getStatus()).isEqualTo(ImportBatchStatus.DRAFT);
        assertThat(count("select count(*) from leases where tenant_id = ? and external_contract_ref in ('SAMPLE-0001','SAMPLE-0002')",
                tenantId)).isEqualTo(2);
        // Why: only what batch 2 created was linked to it.
        assertThat(linked).containsExactly("UNIT");
    }

    /** …and for reverse: batch 2's contract goes, the reused unit, renter and batch 1's contracts stay. */
    @Test
    void reversingTheSecondBatchLeavesWhatItReusedIntact() throws Exception {
        UUID batch1 = importApproved(workbook1());
        postService.post(batch1);
        UUID batch2;
        try (Workbook wb = workbook2()) {
            batch2 = importApproved(wb);
        }
        postService.post(batch2);
        Map<String, Long> posted = counts();

        batches.reverse(batch2, "wrong rent");
        assertThat(batches.get(batch2).getStatus()).isEqualTo(ImportBatchStatus.REVERSED);
        assertThat(batches.get(batch1).getStatus()).isEqualTo(ImportBatchStatus.POSTED);
        Map<String, Long> reversed = counts();
        for (String t : List.of("properties", "buildings", "units", "renters", "parking_spots", "property_account_mappings")) {
            assertThat(reversed.get(t)).as(t).isEqualTo(posted.get(t));
        }
        // Batch 1's contracts are as they were.
        assertThat(jdbc.queryForList("select status from leases where tenant_id = ? and external_contract_ref in ('SAMPLE-0001','SAMPLE-0002')",
                String.class, tenantId)).hasSize(2).doesNotContain("TERMINATED", "CANCELLED", "DRAFT");
        assertThat(count("select count(*) from renters where tenant_id = ? and email = 'sample.renter.three@example.com'", tenantId))
                .isOne();
    }

    @Test
    void aDifferentLeafForAnExistingPropertyIsRefusedAndNothingIsRemapped() throws Exception {
        importApproved(workbook1());
        Map<String, Long> before = counts();
        try (Workbook wb = workbook2()) {
            // RentalReceivableAccount: another ASSET leaf than the one the property uses.
            CutoverFixture.set(wb, "Properties", 1, CutoverFixture.FIRST_ACCOUNT_COLUMN + 1, "Sample Bank - ST1");
            UUID previewId = preview(wb);
            ImportPlan.Preview p = plan(previewId);
            assertThat(p.canApprove()).isFalse();
            assertThat(p.errors()).singleElement().satisfies(e -> assertThat(e.getMessage())
                    .contains("already maps RENT_RECEIVABLE to 'Rent Receivable - ST1'").contains("never remaps"));
            assertThat(rows(p, ImportPlan.Kind.PROPERTY, ImportPlan.Action.ERROR)).hasSize(1);
            // Errors block Approve.
            assertThatThrownBy(() -> previews.approveWorkbook(previewId, ImportPreview.Kind.CUTOVER, userId))
                    .isInstanceOfSatisfying(ImportPreviewService.PreviewRefusedException.class,
                            e -> assertThat(e.code()).isEqualTo("import.previewHasErrors"));
        }
        assertThat(counts()).isEqualTo(before);
    }

    @Test
    void anOverlappingDifferentContractOnAnExistingUnitIsAnError() throws Exception {
        importApproved(workbook1());
        try (Workbook wb = workbook2()) {
            // SAMPLE-0003 on A-101, which SAMPLE-0001 (another renter) already holds over those dates.
            CutoverFixture.set(wb, "Contracts", 4, 4, "A-101");
            ImportPlan.Preview p = plan(preview(wb));
            assertThat(p.canApprove()).isFalse();
            assertThat(rows(p, ImportPlan.Kind.CONTRACT, ImportPlan.Action.ERROR)).singleElement()
                    .satisfies(r -> assertThat(String.join(" ", r.errors())).contains("overlaps"));
        }
    }

    @Test
    void aPreviewTheDataMovedUnderIsRefusedAsStaleAndWritesNothing() throws Exception {
        importApproved(workbook1());
        UUID previewId;
        try (Workbook wb = workbook2()) {
            previewId = preview(wb);
        }
        // Somebody adds A-103 by hand between the preview and the approve.
        UUID propertyId = jdbc.queryForObject("select id from properties where tenant_id = ?", UUID.class, tenantId);
        jdbc.update("insert into units (id, tenant_id, property_id, unit_number, type) values (?, ?, ?, 'A-103', 'BHK1')",
                UUID.randomUUID(), tenantId, propertyId);
        Map<String, Long> before = counts();

        ImportJob job = approve(previewId);
        assertThat(job.getStatus()).isEqualTo("VALIDATION_FAILED");
        assertThat(job.getErrors()).contains(ImportPreviewService.STALE_MESSAGE);
        assertThat(counts()).isEqualTo(before);
        assertThat(previewRepo.findByIdAndTenantId(previewId, tenantId).orElseThrow().getStatus())
                .isEqualTo(ImportPreview.Status.STALE);
        assertThatThrownBy(() -> previews.approveWorkbook(previewId, ImportPreview.Kind.CUTOVER, userId))
                .isInstanceOfSatisfying(ImportPreviewService.PreviewRefusedException.class,
                        e -> assertThat(e.code()).isEqualTo(ImportPreviewService.STALE_CODE));
    }

    // ------------------------------------------------------------------
    // review of #528, I1: the Parking sheet keeps an existing bay as it is
    // ------------------------------------------------------------------

    /** Parking sheet columns: 3 Level, 4 Covered, 5 AttachedUnitNumber, 8 EvCharging; rows 1 (P-001), 2 (P-002). */
    private static void parking(Workbook wb, int row, int col, String value) {
        CutoverFixture.set(wb, "Parking", row, col, value);
    }

    private Map<String, Object> bay(String number) {
        return jdbc.queryForMap("select level, covered, handicap, visitor, ev_charging, attached_unit_id"
                + " from parking_spots where tenant_id = ? and spot_number = ?", tenantId, number);
    }

    private ImportPlan.Row parkingRow(ImportPlan.Preview p, String bay) {
        return p.rows().stream().filter(r -> r.kind() == ImportPlan.Kind.PARKING && r.label().contains(bay))
                .findFirst().orElseThrow(() -> new AssertionError("no Parking row for " + bay));
    }

    @Test
    void anExistingBayAttachedToAnotherUnitIsAnErrorAndNothingIsImported() throws Exception {
        importApproved(workbook1());
        // P-002 came free from workbook 1; somebody attaches it to A-104 by hand.
        jdbc.update("update parking_spots set attached_unit_id = ? where tenant_id = ? and spot_number = 'P-002'",
                unitId("A-104"), tenantId);
        Map<String, Long> before = counts();
        UUID previewId;
        try (Workbook wb = workbook2()) {
            parking(wb, 2, 5, "A-102");
            previewId = preview(wb);
        }
        ImportPlan.Preview p = plan(previewId);
        assertThat(p.canApprove()).isFalse();
        ImportPlan.Row row = parkingRow(p, "P-002");
        assertThat(row.action()).isEqualTo(ImportPlan.Action.ERROR);
        assertThat(row.errors()).singleElement().asString().contains("already attached to another unit");
        assertThat(counts()).isEqualTo(before);
        assertThatThrownBy(() -> previews.approveWorkbook(previewId, ImportPreview.Kind.CUTOVER, userId))
                .isInstanceOfSatisfying(ImportPreviewService.PreviewRefusedException.class,
                        e -> assertThat(e.code()).isEqualTo("import.previewHasErrors"));
        assertThat(bay("P-002").get("attached_unit_id")).isEqualTo(unitId("A-104"));
    }

    @Test
    void anExistingBaysOwnDetailsAreKeptAndAFreeOneIsOnlyAttached() throws Exception {
        importApproved(workbook1());
        Map<String, Object> p001 = bay("P-001");
        Map<String, Object> p002 = bay("P-002");
        UUID previewId;
        try (Workbook wb = workbook2()) {
            parking(wb, 1, 3, "B9");      // P-001: a new level,
            parking(wb, 1, 4, "FALSE");   // uncovered,
            parking(wb, 1, 8, "FALSE");   // no EV charging; still A-101's
            parking(wb, 2, 3, "B7");      // P-002: a new level, and attached to A-104
            parking(wb, 2, 5, "A-104");
            previewId = preview(wb);
        }
        ImportPlan.Preview p = plan(previewId);
        assertThat(p.canApprove()).isTrue();
        ImportPlan.Row first = parkingRow(p, "P-001");
        assertThat(first.action()).isEqualTo(ImportPlan.Action.SKIP);
        assertThat(first.differences()).extracting(ImportPlan.Difference::field)
                .containsExactlyInAnyOrder("Level", "Covered", "EvCharging");
        assertThat(first.differences()).filteredOn(d -> d.field().equals("Level")).singleElement()
                .satisfies(d -> {
                    assertThat(d.sheetValue()).isEqualTo("B9");
                    assertThat(d.storedValue()).isEqualTo("B1");
                    assertThat(d.changed()).isFalse();
                });
        ImportPlan.Row second = parkingRow(p, "P-002");
        assertThat(second.action()).isEqualTo(ImportPlan.Action.REUSE);
        assertThat(second.differences()).extracting(ImportPlan.Difference::field).containsExactly("Level");

        ImportJob job = approve(previewId);
        assertThat(job.getStatus()).as(job.getErrors()).isEqualTo("COMPLETED");
        // Nothing of either bay changed but P-002's unit.
        assertThat(bay("P-001")).isEqualTo(p001);
        Map<String, Object> expected = new LinkedHashMap<>(p002);
        expected.put("attached_unit_id", unitId("A-104"));
        assertThat(bay("P-002")).isEqualTo(expected);
    }

    @Test
    void aBayAttachedBetweenThePreviewAndTheApproveMakesItStale() throws Exception {
        importApproved(workbook1());
        UUID previewId;
        try (Workbook wb = workbook2()) {
            parking(wb, 2, 5, "A-104");
            previewId = preview(wb);
        }
        assertThat(parkingRow(plan(previewId), "P-002").action()).isEqualTo(ImportPlan.Action.REUSE);
        // Somebody attaches P-002 to A-102 meanwhile.
        jdbc.update("update parking_spots set attached_unit_id = ? where tenant_id = ? and spot_number = 'P-002'",
                unitId("A-102"), tenantId);
        Map<String, Long> before = counts();

        ImportJob job = approve(previewId);
        assertThat(job.getStatus()).isEqualTo("VALIDATION_FAILED");
        assertThat(job.getErrors()).contains(ImportPreviewService.STALE_MESSAGE);
        assertThat(counts()).isEqualTo(before);
        assertThat(bay("P-002").get("attached_unit_id")).isEqualTo(unitId("A-102"));
    }

    /** Review of #528 (M6): the one field a re-import writes on an existing tenant is shown as a change. */
    @Test
    void aBlankPhoneFilledFromTheSheetIsListedAsAChange() throws Exception {
        importApproved(workbook1());
        jdbc.update("update renters set phone = null where tenant_id = ? and email = 'sample.renter.three@example.com'",
                tenantId);
        UUID previewId;
        try (Workbook wb = workbook2()) {
            previewId = preview(wb);
        }
        ImportPlan.Row three = plan(previewId).rows().stream()
                .filter(r -> r.kind() == ImportPlan.Kind.RENTER && r.sheet().equals("Renters")
                        && r.label().equals("sample.renter.three@example.com"))
                .findFirst().orElseThrow();
        assertThat(three.action()).isEqualTo(ImportPlan.Action.REUSE);
        assertThat(three.reason()).contains("filled in from the sheet").doesNotContain("not changed");
        assertThat(three.differences()).singleElement().satisfies(d -> {
            assertThat(d.field()).isEqualTo("Phone");
            assertThat(d.changed()).isTrue();
        });
        // The others still say their details are not changed.
        assertThat(plan(previewId).rows()).filteredOn(r -> r.kind() == ImportPlan.Kind.RENTER
                        && r.sheet().equals("Renters") && !r.label().equals("sample.renter.three@example.com"))
                .allSatisfy(r -> assertThat(r.reason()).contains("Uses existing tenant").contains("not changed"));
        ImportJob job = approve(previewId);
        assertThat(job.getStatus()).as(job.getErrors()).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("select phone from renters where tenant_id = ? and email = ?", String.class,
                tenantId, "sample.renter.three@example.com")).isNotBlank();
    }

    @Test
    void approvingTwiceImportsOnce() throws Exception {
        UUID previewId;
        try (Workbook wb = workbook1()) {
            previewId = preview(wb);
        }
        // Two clicks at once: one of them starts the import, the other gets the same job.
        ExecutorService pool = Executors.newFixedThreadPool(2);
        Callable<ImportPreviewService.Approved> click = () -> {
            TenantContextHolder.setTenantId(tenantId);
            try {
                return previews.approveWorkbook(previewId, ImportPreview.Kind.CUTOVER, userId);
            } finally {
                TenantContextHolder.clear();
            }
        };
        Future<ImportPreviewService.Approved> a = pool.submit(click);
        Future<ImportPreviewService.Approved> b = pool.submit(click);
        ImportPreviewService.Approved first = a.get();
        ImportPreviewService.Approved second = b.get();
        pool.shutdown();
        assertThat(List.of(first.started(), second.started())).containsExactlyInAnyOrder(true, false);
        assertThat(first.jobId()).isEqualTo(second.jobId());
        importService.applyPreviewAsync(previewId, tenantId, null);
        assertThat(awaitTerminal(first.jobId()).getStatus()).isEqualTo("COMPLETED");
        // And a third, after it finished.
        assertThat(previews.approveWorkbook(previewId, ImportPreview.Kind.CUTOVER, userId).started()).isFalse();
        assertThat(counts().get("import_batches")).isOne();
        assertThat(counts().get("leases")).isEqualTo(2);
    }

    @Test
    void anotherOrganisationCannotReadApproveOrCancelThePreview() throws Exception {
        UUID previewId;
        try (Workbook wb = workbook1()) {
            previewId = preview(wb);
        }
        UUID other = fixture.newTenant("OTHER");
        TenantContextHolder.setTenantId(other);
        assertThatThrownBy(() -> previews.get(previewId, ImportPreview.Kind.CUTOVER))
                .hasMessageContaining("not found");
        assertThatThrownBy(() -> previews.approveWorkbook(previewId, ImportPreview.Kind.CUTOVER, userId))
                .hasMessageContaining("not found");
        assertThatThrownBy(() -> previews.cancel(previewId, ImportPreview.Kind.CUTOVER))
                .hasMessageContaining("not found");
        // Nor through the other import's endpoints, in its own organisation.
        TenantContextHolder.setTenantId(tenantId);
        assertThatThrownBy(() -> previews.get(previewId, ImportPreview.Kind.PORTFOLIO))
                .hasMessageContaining("not found");
        // A cancelled preview cannot be approved.
        previews.cancel(previewId, ImportPreview.Kind.CUTOVER);
        assertThatThrownBy(() -> previews.approveWorkbook(previewId, ImportPreview.Kind.CUTOVER, userId))
                .isInstanceOfSatisfying(ImportPreviewService.PreviewRefusedException.class,
                        e -> assertThat(e.code()).isEqualTo("import.previewCancelled"));
        assertThat(counts().get("import_batches")).isZero();
    }
}
