package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.core.service.importpreview.ImportPlan;
import com.datagami.rentaxis.core.service.importpreview.ImportPreviewService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.ImportJob;
import com.datagami.rentaxis.domain.entity.ImportPreview;
import com.datagami.rentaxis.domain.entity.LandlordOrg;
import com.datagami.rentaxis.domain.repository.ImportJobRepository;
import com.datagami.rentaxis.domain.repository.ImportPreviewRepository;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import org.apache.poi.ss.usermodel.Workbook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.datagami.rentaxis.core.service.PortfolioImportServiceTest.buildLegacyWorkbook;
import static com.datagami.rentaxis.core.service.PortfolioImportServiceTest.writeRow;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Ruling 10 Dec 2026 for the v1 portfolio workbook: a preview first, and Approve imports
 * exactly the previewed plan — once, and only while the data it was planned against
 * still hold. The reuse rules themselves are #524's ({@code PortfolioImportExistingDataTest}).
 */
@SpringBootTest
class PortfolioImportPreviewIT extends AbstractPostgresIT {

    @Autowired PortfolioImportService importService;
    @Autowired ImportPreviewService previews;
    @Autowired ImportPreviewRepository previewRepo;
    @Autowired ImportJobRepository jobs;
    @Autowired LandlordOrgRepository orgs;
    @Autowired JdbcTemplate jdbc;
    @Autowired com.datagami.rentaxis.api.PortfolioImportController controller;

    UUID tenantId;
    final UUID userId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        LandlordOrg org = new LandlordOrg();
        org.setName("IT-PREVIEW-" + UUID.randomUUID());
        tenantId = orgs.save(org).getId();
        TenantContextHolder.setTenantId(tenantId);
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    private byte[] bytes(Workbook wb) throws Exception {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            wb.write(out);
            return out.toByteArray();
        }
    }

    private UUID preview(Workbook wb) throws Exception {
        ImportPreview p = previews.startWorkbook(ImportPreview.Kind.PORTFOLIO, "portfolio.xlsx", bytes(wb), userId);
        importService.previewAsync(p.getId(), tenantId);
        long deadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < deadline) {
            ImportPreview.Status s = previewRepo.findByIdAndTenantId(p.getId(), tenantId).orElseThrow().getStatus();
            if (s != ImportPreview.Status.PREVIEWING) {
                assertThat(s).isEqualTo(ImportPreview.Status.READY);
                assertThat(jobs.findById(p.getImportJobId()).orElseThrow().getStatus()).isEqualTo("PREVIEW_READY");
                return p.getId();
            }
            Thread.sleep(100);
        }
        throw new AssertionError("preview never finished");
    }

    private ImportJob approve(UUID previewId) throws Exception {
        ImportPreviewService.Approved a = previews.approveWorkbook(previewId, ImportPreview.Kind.PORTFOLIO, userId);
        if (a.started()) importService.applyPreviewAsync(previewId, tenantId, null);
        long deadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < deadline) {
            ImportJob job = jobs.findById(a.jobId()).orElseThrow();
            String s = job.getStatus();
            if ("COMPLETED".equals(s) || "VALIDATION_FAILED".equals(s) || "FAILED".equals(s)) return job;
            Thread.sleep(100);
        }
        throw new AssertionError("job never finished");
    }

    private ImportPlan.Preview plan(UUID previewId) {
        return previews.get(previewId, ImportPreview.Kind.PORTFOLIO).plan();
    }

    private Map<String, Long> counts() {
        Map<String, Long> out = new LinkedHashMap<>();
        for (String t : List.of("properties", "buildings", "units", "renters", "leases", "cheques",
                "journal_entries", "import_batches", "parking_spots")) {
            out.put(t, jdbc.queryForObject("select count(*) from " + t + " where tenant_id = ?", Long.class, tenantId));
        }
        return out;
    }

    /** The legacy workbook again, unit 101's rent typed differently, and a new unit 102. */
    private static Workbook second() {
        Workbook wb = buildLegacyWorkbook();
        PortfolioImportServiceTest.setCell(wb, "Units", 1, "ExpectedRent", "65000");
        writeRow(wb.getSheet("Units"), 2, "Marina Heights", "Tower A", "102", "STUDIO", "450", "40000");
        return wb;
    }

    @Test
    void previewThenApproveAndASecondWorkbookReusesWithoutDuplicating() throws Exception {
        Map<String, Long> empty = counts();
        UUID first = preview(buildLegacyWorkbook());
        assertThat(counts()).isEqualTo(empty);
        ImportPlan.Preview p1 = plan(first);
        assertThat(p1.canApprove()).isTrue();
        assertThat(p1.summary().get(ImportPlan.Kind.PROPERTY)).isEqualTo(new ImportPlan.Counts(1, 0, 0, 0));
        assertThat(p1.summary().get(ImportPlan.Kind.UNIT)).isEqualTo(new ImportPlan.Counts(1, 0, 0, 0));
        assertThat(p1.summary().get(ImportPlan.Kind.CONTRACT)).isEqualTo(new ImportPlan.Counts(1, 0, 0, 0));
        ImportJob job1 = approve(first);
        assertThat(job1.getStatus()).as(job1.getErrors()).isEqualTo("COMPLETED");
        Map<String, Long> afterFirst = counts();
        assertThat(afterFirst.get("properties")).isOne();
        assertThat(afterFirst.get("units")).isOne();
        assertThat(afterFirst.get("leases")).isOne();

        UUID secondId = preview(second());
        assertThat(counts()).isEqualTo(afterFirst);
        ImportPlan.Preview p2 = plan(secondId);
        assertThat(p2.canApprove()).isTrue();
        assertThat(p2.summary().get(ImportPlan.Kind.PROPERTY)).isEqualTo(new ImportPlan.Counts(0, 1, 0, 0));
        assertThat(p2.summary().get(ImportPlan.Kind.UNIT)).isEqualTo(new ImportPlan.Counts(1, 1, 0, 0));
        assertThat(p2.summary().get(ImportPlan.Kind.RENTER)).isEqualTo(new ImportPlan.Counts(0, 1, 0, 0));
        assertThat(p2.summary().get(ImportPlan.Kind.CONTRACT)).isEqualTo(new ImportPlan.Counts(0, 0, 1, 0));
        assertThat(p2.rows()).filteredOn(r -> r.kind() == ImportPlan.Kind.UNIT && r.action() == ImportPlan.Action.REUSE)
                .singleElement().satisfies(r -> assertThat(r.differences()).extracting(ImportPlan.Difference::field)
                        .containsExactly("ExpectedRent"));

        // 15 Dec 2026: what is reused is a WARNING, said once on its row, and never blocks.
        assertThat(p2.warnings()).isNotEmpty()
                .allSatisfy(w -> assertThat(w.getSeverity()).isEqualTo(com.datagami.rentaxis.api.dto.ImportErrorDTO.Severity.WARNING));
        assertThat(p2.rows()).filteredOn(r -> r.kind() == ImportPlan.Kind.PROPERTY)
                .singleElement().satisfies(r -> {
                    assertThat(r.action()).isEqualTo(ImportPlan.Action.REUSE);
                    assertThat(r.reason()).isEqualTo(ImportPlan.reusedProperty("Marina Heights"));
                    assertThat(r.warnings()).isEmpty();
                });

        ImportJob job2 = approve(secondId);
        assertThat(job2.getStatus()).as(job2.getErrors()).isEqualTo("COMPLETED");
        // The completed import's stored warnings: WARNING, as written, not re-stamped on read.
        assertThat(job2.getErrors()).contains("already exists, so it is used")
                .contains("\"WARNING\"").doesNotContain("\"ERROR\"");
        Map<String, Long> afterSecond = counts();
        assertThat(afterSecond.get("properties")).isOne();
        assertThat(afterSecond.get("buildings")).isEqualTo(afterFirst.get("buildings"));
        assertThat(afterSecond.get("units")).isEqualTo(2);
        assertThat(afterSecond.get("renters")).isOne();
        assertThat(afterSecond.get("leases")).isOne();
        assertThat(jdbc.queryForObject("select expected_rent from units where tenant_id = ? and unit_number = '101'",
                BigDecimal.class, tenantId)).isEqualByComparingTo("60000");
        // The file is not kept after the import.
        assertThat(previewRepo.findByIdAndTenantId(secondId, tenantId).orElseThrow().getFileBytes()).isNull();
    }

    /**
     * 15 Dec 2026, prod: an Excel error cell failed the whole preview with no message. It is
     * a row error, and (partial import, same day) its row is left out with what needs it.
     */
    @Test
    void excelErrorCellsMakeAReadyPreviewThatLeavesTheirRowsOut() throws Exception {
        Workbook wb = buildLegacyWorkbook();
        PortfolioImportServiceTest.addChequesSheet(wb);
        PortfolioImportServiceTest.addChequeRow(wb, 1, "Marina Heights", "101", "ahmed@email.com",
                "1", "2026-01-01", "2026-01-01", "C-1", "Emirates NBD", "60000", "CHEQUE");
        PortfolioImportErrorCellsTest.formulaErrorCell(wb, "Cheques", 1, "Amount", "1/0");
        PortfolioImportErrorCellsTest.errorCell(wb, "Units", 1, "ExpectedRent", org.apache.poi.ss.usermodel.FormulaError.REF);
        Map<String, Long> before = counts();

        UUID previewId = preview(wb);   // READY, not FAILED
        ImportPlan.Preview p = plan(previewId);
        assertThat(p.errors()).extracting(com.datagami.rentaxis.api.dto.ImportErrorDTO::getMessage).contains(
                "Cheques row 2, Amount: the cell shows an Excel error (#DIV/0!). Fix the formula or type the value.",
                "Units row 2, ExpectedRent: the cell shows an Excel error (#REF!). Fix the formula or type the value.");
        for (String sheet : List.of("Cheques", "Units", "Leases")) {
            assertThat(p.rows()).filteredOn(r -> sheet.equals(r.sheet()) && Integer.valueOf(2).equals(r.row()))
                    .as(sheet).isNotEmpty().allSatisfy(r -> assertThat(r.action()).isEqualTo(ImportPlan.Action.ERROR));
        }
        // The property and the tenant have no error: they can still be imported.
        assertThat(p.partial()).isTrue();
        assertThat(p.canApprove()).isTrue();
        assertThat(counts()).isEqualTo(before);
    }

    /** 15 Dec 2026, prod: "1BHK" was refused on 57 rows. The persist step reads it the same way. */
    @Test
    void aUnitTypedInAnotherSpellingIsImportedAsItsType() throws Exception {
        Workbook wb = buildLegacyWorkbook();
        PortfolioImportServiceTest.setCell(wb, "Units", 1, "UnitType", "1 Bedroom");
        UUID previewId = preview(wb);
        assertThat(plan(previewId).canApprove()).as(plan(previewId).errors().toString()).isTrue();
        ImportJob job = approve(previewId);
        assertThat(job.getStatus()).as(job.getErrors()).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("select type from units where tenant_id = ? and unit_number = '101'",
                String.class, tenantId)).isEqualTo("BHK1");
    }

    /**
     * 15 Dec 2026, prod: the property exists (an earlier import made it); the new
     * workbook blanks its Properties row so it is not made twice. Its Units and
     * Contracts rows used to fail "not found in Properties sheet"; now they use it.
     */
    @Test
    void anExistingPropertyLeftOffThePropertiesSheetIsUsed_notRefused_notDuplicated() throws Exception {
        ImportJob first = approve(preview(buildLegacyWorkbook()));
        assertThat(first.getStatus()).as(first.getErrors()).isEqualTo("COMPLETED");
        UUID propertyId = jdbc.queryForObject("select id from properties where tenant_id = ?", UUID.class, tenantId);

        Workbook wb = second();
        // The client's "blank" row: only non-breaking spaces, as pasted from a web page,
        // so it is skipped without a word; and the Units rows name the property with a
        // trailing one, which still matches.
        writeRow(wb.getSheet("Properties"), 1, "\u00A0", "", "\u00A0 ", "", "\u00A0", "");
        PortfolioImportServiceTest.setCell(wb, "Units", 1, "PropertyName", "Marina Heights\u00A0");
        PortfolioImportServiceTest.setCell(wb, "Units", 2, "PropertyName", "\u00A0Marina Heights");
        UUID previewId = preview(wb);
        ImportPlan.Preview p = plan(previewId);
        assertThat(p.errors()).isEmpty();
        assertThat(p.canApprove()).isTrue();
        assertThat(p.warnings()).anySatisfy(w -> {
            assertThat(w.getSheet()).isEqualTo("Units");
            assertThat(w.getMessage()).isEqualTo(ImportPlan.reusedProperty("Marina Heights"));
            assertThat(w.getSeverity()).isEqualTo(com.datagami.rentaxis.api.dto.ImportErrorDTO.Severity.WARNING);
        });
        assertThat(p.rows()).filteredOn(r -> r.kind() == ImportPlan.Kind.PROPERTY).singleElement()
                .satisfies(r -> {
                    assertThat(r.action()).isEqualTo(ImportPlan.Action.REUSE);
                    assertThat(r.target()).isEqualTo(propertyId.toString());
                });

        ImportJob job = approve(previewId);
        assertThat(job.getStatus()).as(job.getErrors()).isEqualTo("COMPLETED");
        assertThat(counts().get("properties")).isOne();
        assertThat(jdbc.queryForObject("select property_id from units where tenant_id = ? and unit_number = '102'",
                UUID.class, tenantId)).isEqualTo(propertyId);
        assertThat(counts().get("units")).isEqualTo(2);
    }

    /**
     * Changeset 227: an archived property is neither reused nor made again. Its rows
     * are errors; partial import leaves them out and imports the rest.
     */
    @Test
    void anArchivedPropertyIsRefused_notReused_notDuplicated() throws Exception {
        ImportJob first = approve(preview(buildLegacyWorkbook()));
        assertThat(first.getStatus()).as(first.getErrors()).isEqualTo("COMPLETED");
        jdbc.update("update properties set archived_at = now() where tenant_id = ?", tenantId);
        Map<String, Long> before = counts();

        UUID previewId = preview(second());
        ImportPlan.Preview p = plan(previewId);
        String why = "Property 'Marina Heights' is archived. Unarchive it first, or use another name.";
        assertThat(p.errors()).filteredOn(e -> why.equals(e.getMessage())).extracting(e -> e.getSheet())
                .contains("Properties", "Units");
        assertThat(p.rows()).filteredOn(r -> r.kind() == ImportPlan.Kind.PROPERTY || r.kind() == ImportPlan.Kind.UNIT)
                .isNotEmpty().allSatisfy(r -> assertThat(r.action()).isEqualTo(ImportPlan.Action.ERROR));

        // #555 review, minor 2: every good row is already there, so there is nothing to approve.
        assertThat(plan(previewId).canApprove()).isFalse();
        assertThatThrownBy(() -> approve(previewId))
                .isInstanceOf(ImportPreviewService.PreviewRefusedException.class);
        Map<String, Long> after = counts();
        assertThat(after.get("properties")).as("no duplicate property").isEqualTo(before.get("properties"));
        assertThat(after.get("buildings")).isEqualTo(before.get("buildings"));
        assertThat(after.get("units")).as("unit 102 not added to the archived property").isEqualTo(before.get("units"));
        assertThat(after.get("leases")).isEqualTo(before.get("leases"));
    }

    /** Changeset 227: the same for an archived building of a live property. */
    @Test
    void anArchivedBuildingIsRefused_notReused_notDuplicated() throws Exception {
        ImportJob first = approve(preview(buildLegacyWorkbook()));
        assertThat(first.getStatus()).as(first.getErrors()).isEqualTo("COMPLETED");
        jdbc.update("update buildings set archived_at = now() where tenant_id = ?", tenantId);
        Map<String, Long> before = counts();

        UUID previewId = preview(second());
        ImportPlan.Preview p = plan(previewId);
        String why = "Building 'Tower A' of 'Marina Heights' is archived. Unarchive it first, or use another name.";
        assertThat(p.errors()).filteredOn(e -> why.equals(e.getMessage())).extracting(e -> e.getRow())
                .contains(2, 3);
        assertThat(p.rows()).filteredOn(r -> r.kind() == ImportPlan.Kind.BUILDING).singleElement()
                .satisfies(r -> assertThat(r.action()).isEqualTo(ImportPlan.Action.ERROR));
        assertThat(p.rows()).filteredOn(r -> r.kind() == ImportPlan.Kind.PROPERTY).singleElement()
                .satisfies(r -> assertThat(r.action()).isEqualTo(ImportPlan.Action.REUSE));

        // #555 review, minor 2: every good row is already there, so there is nothing to approve.
        assertThat(plan(previewId).canApprove()).isFalse();
        assertThatThrownBy(() -> approve(previewId))
                .isInstanceOf(ImportPreviewService.PreviewRefusedException.class);
        Map<String, Long> after = counts();
        assertThat(after.get("buildings")).as("no second 'Tower A'").isEqualTo(before.get("buildings"));
        assertThat(after.get("units")).isEqualTo(before.get("units"));
    }

    /** P0: a property of the same name in another organisation is never used. */
    @Test
    void aPropertyOfAnotherOrganisationIsNeverUsed() throws Exception {
        LandlordOrg other = new LandlordOrg();
        other.setName("IT-PREVIEW-OTHER-" + UUID.randomUUID());
        UUID otherId = orgs.save(other).getId();
        // Written straight to the table, so the check depends on the import's own lookup only.
        jdbc.update("insert into properties (id, tenant_id, name_en, emirate, type) values (?, ?, 'Marina Heights', 'DUBAI', 'RESIDENTIAL')",
                UUID.randomUUID(), otherId);
        assertThat(jdbc.queryForObject("select count(*) from properties where tenant_id = ? and name_en = 'Marina Heights'",
                Long.class, otherId)).isOne();

        Workbook wb = buildLegacyWorkbook();
        wb.getSheet("Properties").removeRow(wb.getSheet("Properties").getRow(1));
        Map<String, Long> before = counts();
        UUID previewId = preview(wb);
        ImportPlan.Preview p = plan(previewId);
        assertThat(p.errors()).anySatisfy(e -> {
            assertThat(e.getSheet()).isEqualTo("Units");
            assertThat(e.getMessage()).isEqualTo(
                    "Property 'Marina Heights' is not on the Properties sheet and does not exist yet. Add it to the Properties sheet.");
        });
        assertThat(p.rows()).noneSatisfy(r -> assertThat(r.action()).isEqualTo(ImportPlan.Action.REUSE));
        assertThat(p.rows()).filteredOn(r -> r.kind() == ImportPlan.Kind.UNIT || r.kind() == ImportPlan.Kind.CONTRACT)
                .isNotEmpty().allSatisfy(r -> assertThat(r.action()).isEqualTo(ImportPlan.Action.ERROR));
        assertThat(counts()).isEqualTo(before);

        // Partial import (15 Dec 2026): only the tenant is imported; nothing lands on the
        // other organisation's property.
        ImportJob job = approve(previewId);
        assertThat(job.getStatus()).as(job.getErrors()).isEqualTo("COMPLETED");
        Map<String, Long> after = counts();
        assertThat(after.get("properties")).isZero();
        assertThat(after.get("units")).isZero();
        assertThat(after.get("leases")).isZero();
        assertThat(after.get("renters")).isOne();
        assertThat(jdbc.queryForObject("select count(*) from units where tenant_id = ?", Long.class, otherId)).isZero();
    }

    @Test
    void aUnitAddedAfterThePreviewMakesItStaleAndNothingIsImported() throws Exception {
        approve(preview(buildLegacyWorkbook()));
        UUID previewId = preview(second());
        UUID propertyId = jdbc.queryForObject("select id from properties where tenant_id = ?", UUID.class, tenantId);
        UUID buildingId = jdbc.queryForObject("select id from buildings where tenant_id = ?", UUID.class, tenantId);
        jdbc.update("insert into units (id, tenant_id, property_id, building_id, unit_number, type) values (?, ?, ?, ?, '102', 'BHK1')",
                UUID.randomUUID(), tenantId, propertyId, buildingId);
        Map<String, Long> before = counts();

        ImportJob job = approve(previewId);
        assertThat(job.getStatus()).isEqualTo("VALIDATION_FAILED");
        assertThat(job.getErrors()).contains(ImportPreviewService.STALE_MESSAGE).contains(ImportPreviewService.STALE_CODE);
        assertThat(counts()).isEqualTo(before);
        assertThatThrownBy(() -> previews.approveWorkbook(previewId, ImportPreview.Kind.PORTFOLIO, userId))
                .isInstanceOfSatisfying(ImportPreviewService.PreviewRefusedException.class,
                        e -> assertThat(e.code()).isEqualTo(ImportPreviewService.STALE_CODE));
    }

    @Test
    void anOverlappingLeaseIsLeftOut_andTheRestIsImported() throws Exception {
        approve(preview(buildLegacyWorkbook()));
        Workbook wb = buildLegacyWorkbook();
        writeRow(wb.getSheet("Renters"), 2, "Other Renter", "", "other@email.com", "+971501234568");
        PortfolioImportServiceTest.setCell(wb, "Leases", 1, "RenterEmail", "other@email.com");
        Map<String, Long> before = counts();
        UUID previewId = preview(wb);
        ImportPlan.Preview p = plan(previewId);
        assertThat(p.canApprove()).isTrue();
        assertThat(p.summary().get(ImportPlan.Kind.CONTRACT).error()).isOne();
        assertThat(p.summary().get(ImportPlan.Kind.RENTER)).isEqualTo(new ImportPlan.Counts(1, 1, 0, 0));

        ImportJob job = approve(previewId);
        assertThat(job.getStatus()).as(job.getErrors()).isEqualTo("COMPLETED");
        assertThat(job.getErrors()).contains("\"notAdded\"").contains("overlaps it");
        Map<String, Long> after = counts();
        assertThat(after.get("leases")).isEqualTo(before.get("leases"));
        assertThat(after.get("renters")).isEqualTo(before.get("renters") + 1);
        assertThat(after.get("units")).isEqualTo(before.get("units"));
    }

    // ---- partial import (ruling 15 Dec 2026) ----

    private byte[] downloadNotAdded(UUID previewId) {
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(userId.toString(), null,
                        List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_TENANT_ADMIN"))));
        try {
            org.springframework.http.ResponseEntity<?> r = controller.notAddedRows(previewId, null);
            assertThat(r.getStatusCode().value()).as(String.valueOf(r.getBody())).isEqualTo(200);
            return (byte[]) r.getBody();
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }

    /**
     * A unit of an unknown type, the contract on it, and a valid unit, tenant and
     * contract: Approve imports the valid ones; the rest are listed and downloadable;
     * the downloaded rows, fixed and uploaded, import with nothing created twice.
     */
    @Test
    void aMixedWorkbookImportsTheValidRows_listsTheRest_andTheFixedRowsImportWithoutDuplicates() throws Exception {
        Workbook wb = buildLegacyWorkbook();
        writeRow(wb.getSheet("Units"), 2, "Marina Heights", "Tower A", "102", "4BHK", "900", "70000");
        writeRow(wb.getSheet("Renters"), 2, "Test Tenant", "", "test@example.com", "+971501234568");
        writeRow(wb.getSheet("Leases"), 2, "Marina Heights", "Tower A", "102", "test@example.com",
                "2026-01-01", "2026-12-31", "70000", "5000", "12", "CHEQUE", "EJ-2026-002");
        Map<String, Long> before = counts();

        UUID previewId = preview(wb);
        ImportPlan.Preview p = plan(previewId);
        assertThat(p.partial()).isTrue();
        assertThat(p.canApprove()).isTrue();
        assertThat(p.summary().get(ImportPlan.Kind.UNIT)).isEqualTo(new ImportPlan.Counts(1, 0, 0, 1));
        assertThat(p.summary().get(ImportPlan.Kind.CONTRACT)).isEqualTo(new ImportPlan.Counts(1, 0, 0, 1));
        assertThat(p.summary().get(ImportPlan.Kind.RENTER)).isEqualTo(new ImportPlan.Counts(2, 0, 0, 0));
        assertThat(p.rows()).filteredOn(r -> "Leases".equals(r.sheet()) && Integer.valueOf(3).equals(r.row()))
                .singleElement().satisfies(r -> {
                    assertThat(r.action()).isEqualTo(ImportPlan.Action.ERROR);
                    assertThat(r.errors()).containsExactly("Not added: its unit (Units row 3) is not added.");
                });
        assertThat(counts()).isEqualTo(before);

        // Approve plans the same bytes again; the fingerprint matches, so it imports.
        ImportJob job = approve(previewId);
        assertThat(job.getStatus()).as(job.getErrors()).isEqualTo("COMPLETED");
        Map<String, Long> after = counts();
        assertThat(after.get("properties")).isOne();
        assertThat(after.get("units")).isOne();
        assertThat(after.get("renters")).isEqualTo(2);
        assertThat(after.get("leases")).isOne();
        com.datagami.rentaxis.api.dto.PortfolioImportJobDetailsDTO details = new com.fasterxml.jackson.databind.ObjectMapper()
                .readValue(job.getErrors(), com.datagami.rentaxis.api.dto.PortfolioImportJobDetailsDTO.class);
        assertThat(details.getNotAdded()).extracting(com.datagami.rentaxis.api.dto.ImportErrorDTO::getSheet,
                        com.datagami.rentaxis.api.dto.ImportErrorDTO::getRow)
                .containsExactlyInAnyOrder(org.assertj.core.groups.Tuple.tuple("Units", 3),
                        org.assertj.core.groups.Tuple.tuple("Leases", 3));
        assertThat(previewRepo.findByIdAndTenantId(previewId, tenantId).orElseThrow().getFileBytes())
                .as("kept for the download").isNotNull();

        byte[] file = downloadNotAdded(previewId);
        Workbook fixed = new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(file));
        assertThat(fixed.getSheet("Units").getLastRowNum()).isOne();
        assertThat(fixed.getSheet("Leases").getLastRowNum()).isOne();
        PortfolioImportServiceTest.setCell(fixed, "Units", 1, "UnitType", "2BHK");

        UUID again = preview(fixed);
        ImportPlan.Preview p2 = plan(again);
        assertThat(p2.errors()).isEmpty();
        assertThat(p2.summary().get(ImportPlan.Kind.PROPERTY)).isEqualTo(new ImportPlan.Counts(0, 1, 0, 0));
        assertThat(p2.summary().get(ImportPlan.Kind.UNIT)).isEqualTo(new ImportPlan.Counts(1, 0, 0, 0));
        assertThat(p2.summary().get(ImportPlan.Kind.RENTER)).isEqualTo(new ImportPlan.Counts(0, 1, 0, 0));
        assertThat(p2.summary().get(ImportPlan.Kind.CONTRACT)).isEqualTo(new ImportPlan.Counts(1, 0, 0, 0));
        ImportJob job2 = approve(again);
        assertThat(job2.getStatus()).as(job2.getErrors()).isEqualTo("COMPLETED");
        Map<String, Long> fixedUp = counts();
        assertThat(fixedUp.get("properties")).isOne();
        assertThat(fixedUp.get("units")).isEqualTo(2);
        assertThat(fixedUp.get("renters")).isEqualTo(2);
        assertThat(fixedUp.get("leases")).isEqualTo(2);

        // #555 review, minor 4: past its expiry the file is not served, swept or not.
        jdbc.update("update import_previews set expires_at = now() - interval '1 minute' where id = ?", previewId);
        assertThatThrownBy(() -> previews.fileAndPlan(previewId, ImportPreview.Kind.PORTFOLIO))
                .hasMessageContaining("no longer kept");
    }

    @Autowired com.datagami.rentaxis.domain.repository.PropertyRepository propertyRepository;

    /**
     * #555 review, minor 3: an existing property's name is matched as the sheet's
     * names are (SheetCells.nameKey): blanks of any kind trimmed at both ends, nothing
     * changed inside.
     */
    @Test
    void anExistingPropertyNameIsMatchedAsTheSheetsNamesAre() throws Exception {
        approve(preview(buildLegacyWorkbook()));
        jdbc.update("update properties set name_en = ? where tenant_id = ?",
                "\u2007\u00A0Marina Heights\u202F\u200B\t", tenantId);
        assertThat(propertyRepository.findByTenantIdAndNameEnLowerIn(tenantId, List.of("marina heights"))).hasSize(1);
        jdbc.update("update properties set name_en = ? where tenant_id = ?", "Marina\u00A0Heights", tenantId);
        assertThat(propertyRepository.findByTenantIdAndNameEnLowerIn(tenantId, List.of("marina heights"))).isEmpty();
        assertThat(propertyRepository.findByTenantIdAndNameEnLowerIn(tenantId,
                List.of(SheetCells.nameKey("Marina\u00A0Heights")))).hasSize(1);
    }

    @Test
    void aWholeFileProblemStillBlocksApprove() throws Exception {
        Workbook wb = buildLegacyWorkbook();
        wb.removeSheetAt(wb.getSheetIndex("Leases"));
        UUID previewId = preview(wb);
        ImportPlan.Preview p = plan(previewId);
        assertThat(p.canApprove()).isFalse();
        assertThatThrownBy(() -> previews.approveWorkbook(previewId, ImportPreview.Kind.PORTFOLIO, userId))
                .isInstanceOfSatisfying(ImportPreviewService.PreviewRefusedException.class,
                        e -> assertThat(e.code()).isEqualTo("import.previewHasErrors"));
    }

    @Test
    void nothingValidLeftBlocksApprove() throws Exception {
        Workbook wb = buildLegacyWorkbook();
        PortfolioImportServiceTest.setCell(wb, "Properties", 1, "Emirate", "ATLANTIS");
        PortfolioImportServiceTest.setCell(wb, "Renters", 1, "Phone", "");
        Map<String, Long> before = counts();
        UUID previewId = preview(wb);
        ImportPlan.Preview p = plan(previewId);
        assertThat(p.rows()).isNotEmpty().allSatisfy(r -> assertThat(r.action()).isEqualTo(ImportPlan.Action.ERROR));
        assertThat(p.canApprove()).isFalse();
        assertThatThrownBy(() -> previews.approveWorkbook(previewId, ImportPreview.Kind.PORTFOLIO, userId))
                .isInstanceOf(ImportPreviewService.PreviewRefusedException.class);
        assertThat(counts()).isEqualTo(before);
    }

    /** Client, 15 Dec 2026: a vacant unit's contract row (no tenant, no terms) is skipped, not refused. */
    @Test
    void aVacantUnitsContractRowIsSkipped_andTheUnitImported() throws Exception {
        Workbook wb = buildLegacyWorkbook();
        writeRow(wb.getSheet("Units"), 2, "Marina Heights", "Tower A", "102", "STUDIO", "450", "40000");
        writeRow(wb.getSheet("Leases"), 2, "Marina Heights", "Tower A", "102", "", "", "", "", "", "", "CHEQUE", "");
        UUID previewId = preview(wb);
        ImportPlan.Preview p = plan(previewId);
        assertThat(p.errors()).isEmpty();
        assertThat(p.rows()).filteredOn(r -> "Leases".equals(r.sheet()) && Integer.valueOf(3).equals(r.row()))
                .singleElement().satisfies(r -> {
                    assertThat(r.action()).isEqualTo(ImportPlan.Action.SKIP);
                    assertThat(r.reason()).isEqualTo(PortfolioSheets.VACANT_CONTRACT);
                });
        assertThat(p.warnings()).extracting(com.datagami.rentaxis.api.dto.ImportErrorDTO::getMessage)
                .contains(PortfolioSheets.VACANT_CONTRACT);
        ImportJob job = approve(previewId);
        assertThat(job.getStatus()).as(job.getErrors()).isEqualTo("COMPLETED");
        assertThat(counts().get("units")).isEqualTo(2);
        assertThat(counts().get("leases")).isOne();
        assertThat(jdbc.queryForObject("select status from units where tenant_id = ? and unit_number = '102'",
                String.class, tenantId)).isEqualTo("VACANT");
    }

    /** Re-uploading a batch: a contract and its cheques already imported are skipped, never refused. */
    @Test
    void aContractAndChequesAlreadyImportedAreSkippedOnTheNextUpload() throws Exception {
        java.util.function.Supplier<Workbook> withCheques = () -> {
            Workbook wb = buildLegacyWorkbook();
            PortfolioImportServiceTest.addChequesSheet(wb);
            PortfolioImportServiceTest.addChequeRow(wb, 1, "Marina Heights", "101", "ahmed@email.com",
                    "1", "2026-01-01", "2026-01-01", "C-1", "Emirates NBD", "30000", "CHEQUE");
            PortfolioImportServiceTest.addChequeRow(wb, 2, "Marina Heights", "101", "ahmed@email.com",
                    "2", "2026-07-01", "2026-07-01", "C-2", "Emirates NBD", "30000", "CHEQUE");
            return wb;
        };
        ImportJob first = approve(preview(withCheques.get()));
        assertThat(first.getStatus()).as(first.getErrors()).isEqualTo("COMPLETED");
        Map<String, Long> afterFirst = counts();
        assertThat(afterFirst.get("cheques")).isPositive();

        UUID again = preview(withCheques.get());
        ImportPlan.Preview p = plan(again);
        assertThat(p.errors()).isEmpty();
        assertThat(p.summary().get(ImportPlan.Kind.CONTRACT)).isEqualTo(new ImportPlan.Counts(0, 0, 1, 0));
        assertThat(p.summary().get(ImportPlan.Kind.CHEQUE)).isEqualTo(new ImportPlan.Counts(0, 0, 2, 0));
        ImportJob second = approve(again);
        assertThat(second.getStatus()).as(second.getErrors()).isEqualTo("COMPLETED");
        assertThat(counts()).isEqualTo(afterFirst);
    }

    @Test
    void approvingTwiceImportsOnce() throws Exception {
        UUID previewId = preview(buildLegacyWorkbook());
        ImportJob job = approve(previewId);
        assertThat(job.getStatus()).isEqualTo("COMPLETED");
        ImportPreviewService.Approved again = previews.approveWorkbook(previewId, ImportPreview.Kind.PORTFOLIO, userId);
        assertThat(again.started()).isFalse();
        assertThat(again.jobId()).isEqualTo(job.getId());
        assertThat(counts().get("leases")).isOne();
        assertThat(counts().get("properties")).isOne();
    }

    @Test
    void anotherOrganisationCannotSeeOrApproveThePreview() throws Exception {
        UUID previewId = preview(buildLegacyWorkbook());
        LandlordOrg other = new LandlordOrg();
        other.setName("IT-PREVIEW-OTHER-" + UUID.randomUUID());
        UUID otherId = orgs.save(other).getId();
        TenantContextHolder.setTenantId(otherId);
        assertThatThrownBy(() -> previews.get(previewId, ImportPreview.Kind.PORTFOLIO)).hasMessageContaining("not found");
        assertThatThrownBy(() -> previews.approveWorkbook(previewId, ImportPreview.Kind.PORTFOLIO, userId))
                .hasMessageContaining("not found");
        // The executor, handed another organisation's id, finds nothing either.
        assertThatThrownBy(() -> previews.load(previewId, otherId)).hasMessageContaining("not found");
        TenantContextHolder.setTenantId(tenantId);
        assertThat(counts().get("properties")).isZero();
    }
}
