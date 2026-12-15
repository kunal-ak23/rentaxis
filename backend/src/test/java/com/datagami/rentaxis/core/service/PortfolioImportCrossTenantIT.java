package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.ImportErrorDTO;
import com.datagami.rentaxis.api.dto.PortfolioImportJobDetailsDTO;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.ImportJob;
import com.datagami.rentaxis.domain.entity.LandlordOrg;
import com.datagami.rentaxis.domain.repository.ImportJobRepository;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.poi.ss.usermodel.Workbook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PR #524 review: the v1 portfolio import now reuses an organisation's existing
 * property, unit and renter and refuses a contract that overlaps an open lease. Every
 * one of those lookups runs on the import executor's thread, outside a transaction.
 * Two layers keep them inside one organisation: the executor sets the tenant context, so
 * {@code TenantAspect} opens a filtered transaction per call, and each query also names
 * {@code tenantId} itself. Removing one clause alone does not fail these tests (checked
 * by mutation, 10 Dec): they pin the combined behaviour end to end.
 *
 * <p>The unit tests mock the repositories with {@code any()} for the tenant, so they
 * cannot see a missing clause; these run the real queries against Postgres with two
 * organisations holding the same names, emails and dates. Read-backs are by explicit
 * {@code tenant_id} (JDBC), never through the filter.</p>
 */
@SpringBootTest
class PortfolioImportCrossTenantIT extends AbstractPostgresIT {

    @Autowired PortfolioImportService importService;
    @Autowired ImportJobRepository importJobRepository;
    @Autowired LandlordOrgRepository landlordOrgRepository;
    @Autowired JdbcTemplate jdbc;

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    private UUID newTenant(String label) {
        LandlordOrg org = new LandlordOrg();
        org.setName("IT-" + label + "-" + UUID.randomUUID());
        return landlordOrgRepository.save(org).getId();
    }

    private ImportJob upload(UUID tenantId, Workbook wb, String name) throws Exception {
        TenantContextHolder.setTenantId(tenantId);
        byte[] bytes;
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            wb.write(baos);
            bytes = baos.toByteArray();
        }
        ImportJob job = new ImportJob();
        job.setStatus("VALIDATING");
        job.setFileName(name);
        job.setCreatedBy(UUID.randomUUID());
        ImportJob saved = importJobRepository.save(job);
        importService.processImportAsync(bytes, saved, tenantId);
        long deadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < deadline) {
            ImportJob current = importJobRepository.findById(saved.getId()).orElseThrow();
            String s = current.getStatus();
            if ("COMPLETED".equals(s) || "VALIDATION_FAILED".equals(s) || "FAILED".equals(s)) return current;
            Thread.sleep(250);
        }
        throw new AssertionError("Job " + saved.getId() + " did not finish within 60s");
    }

    private static List<String> warnings(ImportJob job) throws Exception {
        if (job.getErrors() == null || !job.getErrors().startsWith("{")) return List.of();
        PortfolioImportJobDetailsDTO d = new ObjectMapper().readValue(job.getErrors(), PortfolioImportJobDetailsDTO.class);
        return d.getWarnings() == null ? List.of() : d.getWarnings().stream().map(ImportErrorDTO::getMessage).toList();
    }

    /** Every row the organisation holds in the four tables, as text, for an "untouched" comparison. */
    private List<Map<String, Object>> rowsOf(UUID tenantId) {
        return jdbc.queryForList("""
                select 'property' as kind, id, name_en as a, null as b, null as c, null as d from properties where tenant_id = ?
                union all select 'unit', id, unit_number, cast(property_id as text), status, cast(size_sqft as text)
                  from units where tenant_id = ?
                union all select 'renter', id, email, name_en, null, null from renters where tenant_id = ?
                union all select 'lease', id, cast(unit_id as text), cast(renter_id as text), status,
                  start_date || '..' || end_date from leases where tenant_id = ?
                order by 1, 2""", tenantId, tenantId, tenantId, tenantId);
    }

    private long count(String table, UUID tenantId) {
        return jdbc.queryForObject("select count(*) from " + table + " where tenant_id = ?", Long.class, tenantId);
    }

    /**
     * Organisation B holds "Marina Heights", unit 101 of Tower A, renter ahmed@email.com
     * and an ACTIVE lease on that unit for 2026. Organisation A then uploads a workbook
     * naming exactly the same property, unit, renter email and dates. A gets its own new
     * property, unit, renter and lease, with no "uses existing" warning and no clash; B's
     * rows are exactly as they were.
     */
    @Test
    void anotherOrganisationsSameNamedPropertyRenterAndOverlappingLeaseAreInvisible() throws Exception {
        UUID tenantB = newTenant("B");
        ImportJob seeded = upload(tenantB, PortfolioImportServiceTest.buildLegacyWorkbook(), "b.xlsx");
        assertThat(seeded.getStatus()).as(seeded.getErrors()).isEqualTo("COMPLETED");
        jdbc.update("update leases set status = 'ACTIVE' where tenant_id = ?", tenantB);
        assertThat(jdbc.queryForList("select status from leases where tenant_id = ?", String.class, tenantB))
                .containsExactly("ACTIVE");
        List<Map<String, Object>> bBefore = rowsOf(tenantB);

        UUID tenantA = newTenant("A");
        ImportJob a = upload(tenantA, PortfolioImportServiceTest.buildLegacyWorkbook(), "a.xlsx");

        assertThat(a.getStatus()).as(a.getErrors()).isEqualTo("COMPLETED");
        assertThat(a.getPropertiesCreated()).isEqualTo(1);
        assertThat(a.getUnitsCreated()).isEqualTo(1);
        assertThat(a.getRentersCreated()).isEqualTo(1);
        assertThat(a.getLeasesCreated()).isEqualTo(1);
        assertThat(warnings(a)).noneSatisfy(m -> assertThat(m)
                .containsAnyOf("already exists", "already has a contract", "is marked"));
        assertThat(count("properties", tenantA)).isEqualTo(1);
        assertThat(count("renters", tenantA)).isEqualTo(1);
        assertThat(count("leases", tenantA)).isEqualTo(1);
        // A's lease is on A's unit, for A's renter.
        assertThat(jdbc.queryForObject("""
                select count(*) from leases l join units u on u.id = l.unit_id join renters r on r.id = l.renter_id
                where l.tenant_id = ? and u.tenant_id = ? and r.tenant_id = ?""", Long.class, tenantA, tenantA, tenantA))
                .isEqualTo(1);

        assertThat(rowsOf(tenantB)).isEqualTo(bBefore);
    }

    /**
     * Belt and braces for the unit and lease queries: their property-id and unit-id keys
     * already come from this organisation, so the scenario above cannot tell whether the
     * tenant clause is there. Here organisation B's rows are made to point at A's
     * property and unit (a row no screen can make), and A's upload must still not see
     * them: B's unit is not reused as A's unit 102, and B's lease on A's unit 101 is
     * neither a clash nor "the same contract".
     */
    @Test
    void anotherOrganisationsUnitOrLeasePointingAtThisOrganisationsRowsIsStillInvisible() throws Exception {
        UUID tenantB = newTenant("B");
        assertThat(upload(tenantB, PortfolioImportServiceTest.buildLegacyWorkbook(), "b.xlsx").getStatus())
                .isEqualTo("COMPLETED");
        UUID tenantA = newTenant("A");
        assertThat(upload(tenantA, PortfolioImportServiceTest.buildLegacyWorkbook(), "a.xlsx").getStatus())
                .isEqualTo("COMPLETED");
        UUID propertyA = jdbc.queryForObject("select id from properties where tenant_id = ?", UUID.class, tenantA);
        UUID unitA = jdbc.queryForObject("select id from units where tenant_id = ?", UUID.class, tenantA);
        UUID unitB = jdbc.queryForObject("select id from units where tenant_id = ?", UUID.class, tenantB);
        UUID leaseB = jdbc.queryForObject("select id from leases where tenant_id = ?", UUID.class, tenantB);
        UUID buildingA = jdbc.queryForObject("select building_id from units where id = ?", UUID.class, unitA);
        jdbc.update("update units set property_id = ?, building_id = ?, unit_number = '102' where id = ?",
                propertyA, buildingA, unitB);
        jdbc.update("update leases set unit_id = ?, status = 'ACTIVE', start_date = date '2027-01-01',"
                + " end_date = date '2027-12-31' where id = ?", unitA, leaseB);

        // A: unit 101 let again for 2027 to the same email, and a new unit 102.
        Workbook wb = PortfolioImportServiceTest.buildLegacyWorkbook();
        PortfolioImportServiceTest.writeRow(wb.getSheet("Units"), 2, "Marina Heights", "Tower A", "102", "BHK1", "900", "61000");
        PortfolioImportServiceTest.setCell(wb, "Leases", 1, "StartDate", "01/01/2027");
        PortfolioImportServiceTest.setCell(wb, "Leases", 1, "EndDate", "31/12/2027");
        ImportJob a = upload(tenantA, wb, "a2.xlsx");

        assertThat(a.getStatus()).as(a.getErrors()).isEqualTo("COMPLETED");
        assertThat(a.getUnitsCreated()).as("B's unit is not A's unit 102").isEqualTo(1);
        assertThat(a.getLeasesCreated()).as("B's lease is not on A's books").isEqualTo(1);
        assertThat(warnings(a)).noneSatisfy(m -> assertThat(m).containsAnyOf("Unit 102 already exists",
                "already has a contract from 01/01/2027"));
        assertThat(count("units", tenantA)).isEqualTo(2);
        assertThat(count("leases", tenantA)).isEqualTo(2);
        assertThat(jdbc.queryForObject("select tenant_id from units where id = ?", UUID.class, unitB)).isEqualTo(tenantB);
        assertThat(jdbc.queryForObject("select tenant_id from leases where id = ?", UUID.class, leaseB)).isEqualTo(tenantB);
    }

    /** PR #524 review: a stored name with a trailing space still matches ("Marina Heights " is "marina heights"). */
    @Test
    void aStoredPropertyNameWithSpacesAroundItStillMatches() throws Exception {
        UUID tenantA = newTenant("A");
        assertThat(upload(tenantA, PortfolioImportServiceTest.buildLegacyWorkbook(), "a.xlsx").getStatus())
                .isEqualTo("COMPLETED");
        UUID propertyA = jdbc.queryForObject("select id from properties where tenant_id = ?", UUID.class, tenantA);
        jdbc.update("update properties set name_en = 'Marina Heights ' where id = ?", propertyA);

        Workbook wb = PortfolioImportServiceTest.buildLegacyWorkbook();
        PortfolioImportServiceTest.setCell(wb, "Properties", 1, "PropertyName", "marina heights");
        PortfolioImportServiceTest.setCell(wb, "Units", 1, "PropertyName", "marina heights");
        PortfolioImportServiceTest.setCell(wb, "Units", 1, "UnitNumber", "102");
        PortfolioImportServiceTest.setCell(wb, "Leases", 1, "PropertyName", "marina heights");
        PortfolioImportServiceTest.setCell(wb, "Leases", 1, "UnitNumber", "102");
        ImportJob again = upload(tenantA, wb, "again.xlsx");

        assertThat(again.getStatus()).as(again.getErrors()).isEqualTo("COMPLETED");
        assertThat(again.getPropertiesCreated()).isZero();
        assertThat(again.getUnitsCreated()).isEqualTo(1);
        assertThat(warnings(again)).anySatisfy(m -> assertThat(m).contains("Property 'Marina Heights ' already exists"));
        assertThat(count("properties", tenantA)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select property_id from units where tenant_id = ? and unit_number = '102'",
                UUID.class, tenantA)).isEqualTo(propertyA);
    }
}
