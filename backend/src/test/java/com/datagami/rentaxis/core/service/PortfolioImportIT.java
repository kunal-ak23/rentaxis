package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.PortfolioImportJobDetailsDTO;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.datagami.rentaxis.domain.entity.ImportJob;
import com.datagami.rentaxis.domain.entity.LandlordOrg;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.testsupport.LeaseTestFixtures;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import com.datagami.rentaxis.domain.entity.LeaseLine;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.entity.enums.UnitStatus;
import com.datagami.rentaxis.domain.repository.ImportJobRepository;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.LeaseLineRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.poi.ss.usermodel.Workbook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.io.ByteArrayOutputStream;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end integration test for bulk-portfolio import.
 *
 * <p>Stands up a real PostgreSQL via Testcontainers, runs Liquibase migrations,
 * and drives the async {@link PortfolioImportService#processImportAsync} through
 * to a {@code COMPLETED} job. Asserts on persisted entities (read back via the
 * tenant-filtered repositories) and on the JSONB {@code import_jobs.errors}
 * roundtrip — the four wiring layers the existing mock-based end-to-end test
 * cannot exercise: orchestrator, {@code @Transactional} boundary, JSONB
 * serialization, and tenant filter activation under the {@code TenantAspect}.</p>
 *
 * <p>Requires Docker on the host. Skipping it cleanly without Docker would
 * require a {@code @DisabledIf} probe; for now we let it fail loudly in that
 * case so missing infra is obvious.</p>
 */
@SpringBootTest
class PortfolioImportIT extends AbstractPostgresIT {

    @Autowired PortfolioImportService importService;
    @Autowired ImportJobRepository importJobRepository;
    @Autowired LeaseRepository leaseRepository;
    @Autowired LeaseLineRepository leaseLineRepository;
    @Autowired com.datagami.rentaxis.domain.repository.ChequeRepository chequeRepository;
    @Autowired com.datagami.rentaxis.core.service.cheque.ChequeQueryService chequeQueryService;
    @Autowired LandlordOrgRepository landlordOrgRepository;
    @Autowired UnitRepository unitRepository;
    @Autowired com.datagami.rentaxis.domain.repository.PropertyRepository propertyRepository;
    @Autowired RenterRepository renterRepository;

    private UUID tenantId;

    @BeforeEach
    void setUp() {
        // Each test gets its own tenant, and every read-back below is scoped to it
        // explicitly: these reads run outside a transaction, where TenantAspect has
        // not enabled the Hibernate tenant filter, so a bare findAll() would see
        // every organisation in the shared test database.
        LandlordOrg org = new LandlordOrg();
        org.setName("IT-Tenant-" + UUID.randomUUID());
        org = landlordOrgRepository.save(org);
        this.tenantId = org.getId();
        TenantContextHolder.setTenantId(tenantId);
    }

    private List<Lease> leasesOfThisTenant() {
        return leaseRepository.findAll().stream().filter(l -> tenantId.equals(l.getTenantId())).toList();
    }

    private UUID renterOfThisTenant(String email) {
        return renterRepository.findByEmailIn(List.of(email)).stream()
                .filter(r -> tenantId.equals(r.getTenantId())).findFirst().orElseThrow().getId();
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    @Test
    void uploadWorkbookWithAllNewFields_persistsCorrectly() throws Exception {
        Workbook wb = PortfolioImportPersistEndToEndTest.buildFiveScenarioWorkbook();
        byte[] fileBytes;
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            wb.write(baos);
            fileBytes = baos.toByteArray();
        }
        wb.close();

        ImportJob job = new ImportJob();
        job.setStatus("VALIDATING");
        job.setFileName("five-scenarios.xlsx");
        job.setCreatedBy(UUID.randomUUID());
        ImportJob saved = importJobRepository.save(job);

        importService.processImportAsync(fileBytes, saved, tenantId);

        ImportJob completed = pollUntilCompleted(saved.getId());

        // Job summary counters
        assertThat(completed.getStatus()).isEqualTo("COMPLETED");
        assertThat(completed.getLeasesCreated()).isEqualTo(5);
        assertThat(completed.getRentersCreated()).isEqualTo(5);
        assertThat(completed.getPropertiesCreated()).isEqualTo(1);

        // JSONB roundtrip — counters wrapped in PortfolioImportJobDetailsDTO,
        // discriminator is the leading '{' character.
        assertThat(completed.getErrors()).startsWith("{");
        PortfolioImportJobDetailsDTO details = new ObjectMapper()
                .readValue(completed.getErrors(), PortfolioImportJobDetailsDTO.class);
        assertThat(details.getChequesFromSheet()).isEqualTo(4);
        assertThat(details.getBookingDepositsCreated()).isEqualTo(1);

        // The Cheques sheet and the booking-deposit columns land on the register
        // now, so neither is dropped and neither is warned about.
        assertThat(details.getWarnings() == null
                ? java.util.List.<com.datagami.rentaxis.api.dto.ImportErrorDTO>of()
                : details.getWarnings())
                .extracting(com.datagami.rentaxis.api.dto.ImportErrorDTO::getMessage)
                .noneSatisfy(m -> assertThat(m).contains("not imported"));
        assertThat(details.getErrors()).isNullOrEmpty();

        // Persisted leases — read back via tenant-filtered repository.
        // Lease.unit and Lease.renter are LAZY @ManyToOne; the persistence context
        // closed when the async @Transactional ended, so we resolve associations
        // explicitly via repos instead of traversing proxies.
        List<Lease> leases = leasesOfThisTenant();
        assertThat(leases).hasSize(5);

        UUID tenant5RenterId = renterOfThisTenant("tenant5@email.com");
        UUID tenant2RenterId = renterOfThisTenant("tenant2@email.com");

        // Scenario 3: Status=DRAFT must leave its unit VACANT.
        Lease draft = leases.stream()
                .filter(l -> l.getStatus() == LeaseStatus.DRAFT)
                .findFirst().orElseThrow();
        UnitStatus draftUnitStatus = unitRepository.findById(draft.getUnit().getId())
                .orElseThrow().getStatus();
        assertThat(draftUnitStatus).isEqualTo(UnitStatus.VACANT);

        // Scenario 5: MonthlyRent=5000 over a 1-year (Jan 1 → Dec 31) lease →
        // totalRent = 60,000 under the end-date-inclusive convention.
        Lease scenario5 = leases.stream()
                .filter(l -> tenant5RenterId.equals(l.getRenter().getId()))
                .findFirst().orElseThrow();
        assertThat(scenario5.getRentAmount()).isEqualByComparingTo("60000");

        // The sheet's money columns land as charge lines, and rentAmount /
        // depositAmount on the lease are the derived mirrors of them. This
        // replaces the old assertions on security-deposit and one-time-charge
        // payment-schedule rows: those are lines now, and the table they lived in
        // no longer exists (changeset 84).
        List<LeaseLine> scenario5Lines = leaseLineRepository
                .findByLease_IdOrderBySeqNoAsc(scenario5.getId());
        assertThat(scenario5Lines).extracting(l -> l.getChargeType().getCode())
                .startsWith("RENT").contains("SECURITY_DEPOSIT");
        assertThat(scenario5Lines.get(0).getNetAmount()).isEqualByComparingTo("60000");
        assertThat(scenario5Lines.get(0).getPeriodStart()).isEqualTo(scenario5.getStartDate());
        assertThat(scenario5.getDepositAmount()).isEqualByComparingTo(
                scenario5Lines.stream()
                        .filter(l -> "SECURITY_DEPOSIT".equals(l.getChargeType().getCode()))
                        .findFirst().orElseThrow().getNetAmount());
        // Derived from the term, not from the sheet.
        assertThat(scenario5.getTotalDays()).isEqualTo(365);
        assertThat(scenario5.getChainId()).isEqualTo(scenario5.getId());

        // Scenario 2's Cheques sheet fixes the instalment count, and its four rows
        // are the lease's register: written as typed, not regenerated.
        Lease tenant2Lease = leases.stream()
                .filter(l -> tenant2RenterId.equals(l.getRenter().getId()))
                .findFirst().orElseThrow();
        assertThat(tenant2Lease.getPaymentTerms()).isEqualTo(4);

        // The sheet has no grace column, so every lease takes its property's
        // default and is marked as inheriting it: a renewal re-reads the policy
        // instead of copying the number (gap #65). None of these properties has a
        // collection policy, so the default is no grace.
        assertThat(leases).allSatisfy(l -> {
            assertThat(l.isGracePeriodOverridden()).isFalse();
            assertThat(l.getGracePeriodDays()).isZero();
        });

        // Every imported lease now carries instruments, and the job's counter says
        // how many. The import used to create none at all.
        assertThat(completed.getSchedulesCreated()).isPositive();

        // They are DRAFT rows: the lease's *grid*, not its register. This tenant has
        // no chart of accounts and the upload carries no user, so nothing can post:
        // every ACTIVE row stays DRAFT and is listed as such (gap #83) — the posting
        // path itself is PortfolioImportPostingIT's subject. The sheet's four rent
        // cheques are joined by a row for the 5,000 deposit, so the grid covers the
        // whole contract. Changeset 210: the three ACTIVE rows with no Cheques-sheet rows
        // never reach the post — their generated cheques have no cheque, routing or account
        // numbers — and say so; scenario 2 (its sheet rows complete) is refused by the post.
        assertThat(details.getWarnings())
                .extracting(com.datagami.rentaxis.api.dto.ImportErrorDTO::getMessage)
                .filteredOn(m -> m.startsWith("Imported as draft: "))
                .hasSize(1);
        assertThat(details.getWarnings())
                .extracting(com.datagami.rentaxis.api.dto.ImportErrorDTO::getMessage)
                .filteredOn(m -> m.equals("Cheques sheet has no rows for this contract; it was created as a draft."
                        + " Enter cheque number, routing number and account number on the contract, then post."))
                .hasSize(3);
        assertThat(leases).allSatisfy(l -> assertThat(l.getStatus()).isEqualTo(LeaseStatus.DRAFT));
        assertThat(chequeRepository.findByLease_IdOrderBySeqNoAsc(tenant2Lease.getId()))
                .hasSize(5)
                .allSatisfy(c -> {
                    assertThat(c.getStatus()).isEqualTo(ChequeStatus.DRAFT);
                    assertThat(c.getPdrJournalId()).isNull();
                });
        // A lease with no Cheques sheet gets the grid generated from its own lines
        // and payment terms, exactly as the draft wizard would.
        assertThat(leases).allSatisfy(l ->
                assertThat(chequeRepository.findByLease_IdOrderBySeqNoAsc(l.getId())).isNotEmpty());

        // And none of it reaches the register — not the list, not a tile, not the
        // per-lease stats.
        LeaseTestFixtures.authenticateAsTenantAdmin();
        assertThat(chequeQueryService.search(null, null, null, null, null, null,
                org.springframework.data.domain.PageRequest.of(0, 100)).getContent()).isEmpty();
        assertThat(chequeQueryService.summary(null, LocalDate.now()).registeredCount()).isZero();
        assertThat(chequeQueryService.statsByLeases(
                leases.stream().map(Lease::getId).toList(), LocalDate.now())).isEmpty();
    }

    @Test
    void invalidWorkbook_marksJobValidationFailed_andPersistsNoEntities() throws Exception {
        // Workbook references a renter email that does NOT exist in the Renters sheet —
        // Phase 1 validation should reject before any DB writes occur.
        Workbook wb = PortfolioImportPersistEndToEndTest.buildFiveScenarioWorkbook();
        // Corrupt one Leases row's RenterEmail to break cross-sheet validation.
        wb.getSheet("Leases").getRow(1).getCell(3).setCellValue("nonexistent@example.com");

        byte[] fileBytes;
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            wb.write(baos);
            fileBytes = baos.toByteArray();
        }
        wb.close();

        ImportJob job = new ImportJob();
        job.setStatus("VALIDATING");
        job.setFileName("invalid.xlsx");
        job.setCreatedBy(UUID.randomUUID());
        ImportJob saved = importJobRepository.save(job);

        importService.processImportAsync(fileBytes, saved, tenantId);

        ImportJob terminal = pollUntilTerminal(saved.getId());
        assertThat(terminal.getStatus()).isEqualTo("VALIDATION_FAILED");
        // Phase 2 never ran → no persisted leases for this tenant.
        assertThat(leasesOfThisTenant()).isEmpty();
        // Errors persisted in legacy array form (leading '[').
        assertThat(terminal.getErrors()).startsWith("[");
    }

    @Test
    void unitsSheetColumn6_dewaPremiseNo_isPersistedDigitsOnly() throws Exception {
        Workbook wb = PortfolioImportServiceTest.buildLegacyWorkbook();
        PortfolioImportServiceTest.setCell(wb, "Units", 1, "DewaPremiseNo", "123 456 789");
        byte[] bytes;
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            wb.write(baos);
            bytes = baos.toByteArray();
        }
        wb.close();
        ImportJob job = new ImportJob();
        job.setStatus("VALIDATING");
        job.setFileName("dewa.xlsx");
        job.setCreatedBy(UUID.randomUUID());
        ImportJob saved = importJobRepository.save(job);

        importService.processImportAsync(bytes, saved, tenantId);
        pollUntilCompleted(saved.getId());

        assertThat(unitRepository.findAll().stream().filter(u -> tenantId.equals(u.getTenantId())).toList())
                .extracting(com.datagami.rentaxis.domain.entity.Unit::getDewaPremiseNumber)
                .containsExactly("123456789");
    }

    @Test
    void unitsSheetDewaPremiseNo_alreadyOnAnExistingUnit_isARowErrorAndNothingIsPersisted() throws Exception {
        com.datagami.rentaxis.domain.entity.Property held = new com.datagami.rentaxis.domain.entity.Property();
        held.setNameEn("Existing Tower " + UUID.randomUUID());
        held.setEmirate(com.datagami.rentaxis.domain.entity.enums.Emirate.DUBAI);
        held.setTenantId(tenantId);
        held = propertyRepository.save(held);
        com.datagami.rentaxis.domain.entity.Unit existing = new com.datagami.rentaxis.domain.entity.Unit();
        existing.setProperty(held);
        existing.setUnitNumber("E-1");
        existing.setTenantId(tenantId);
        existing.setDewaPremiseNumber("123456789");
        unitRepository.save(existing);

        Workbook wb = PortfolioImportServiceTest.buildLegacyWorkbook();
        PortfolioImportServiceTest.setCell(wb, "Units", 1, "DewaPremiseNo", "123456789");
        byte[] bytes;
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            wb.write(baos);
            bytes = baos.toByteArray();
        }
        wb.close();
        ImportJob job = new ImportJob();
        job.setStatus("VALIDATING");
        job.setFileName("dewa-taken.xlsx");
        job.setCreatedBy(UUID.randomUUID());
        ImportJob saved = importJobRepository.save(job);

        importService.processImportAsync(bytes, saved, tenantId);
        ImportJob terminal = pollUntilTerminal(saved.getId());

        assertThat(terminal.getStatus()).isEqualTo("VALIDATION_FAILED");
        assertThat(terminal.getErrors()).contains("DewaPremiseNo").contains("already on unit E-1");
        assertThat(unitRepository.findAll().stream().filter(u -> tenantId.equals(u.getTenantId())).toList()).hasSize(1);
    }

    /** Polls the job up to 30s, asserting it lands in COMPLETED. */
    private ImportJob pollUntilCompleted(UUID jobId) throws InterruptedException {
        return pollUntil(jobId, "COMPLETED");
    }

    /** Polls the job up to 30s, returning whichever terminal status it reaches. */
    private ImportJob pollUntilTerminal(UUID jobId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline) {
            ImportJob current = importJobRepository.findById(jobId).orElseThrow();
            String s = current.getStatus();
            if ("COMPLETED".equals(s) || "VALIDATION_FAILED".equals(s) || "FAILED".equals(s)) {
                return current;
            }
            Thread.sleep(250);
        }
        throw new AssertionError("Job " + jobId + " did not reach a terminal status within 30s");
    }

    private ImportJob pollUntil(UUID jobId, String expected) throws InterruptedException {
        ImportJob current = pollUntilTerminal(jobId);
        if (!expected.equals(current.getStatus())) {
            throw new AssertionError("Expected status " + expected + " but got " + current.getStatus()
                    + " (errors=" + current.getErrors() + ")");
        }
        return current;
    }
}
