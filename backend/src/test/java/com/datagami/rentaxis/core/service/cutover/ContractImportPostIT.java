package com.datagami.rentaxis.core.service.cutover;

import com.datagami.rentaxis.api.dto.cheque.ChequeActionRequest;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.core.email.event.EmailEvent;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.cheque.ChequeService;
import com.datagami.rentaxis.core.service.ledger.PostingRequest;
import com.datagami.rentaxis.core.service.ledger.PostingService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.service.cutover.ContractImportPostService.BulkPostResult;
import com.datagami.rentaxis.core.service.cutover.ContractImportPostService.LeaseOutcome;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.JournalEntry;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.LandlordOrgFineSettings;
import com.datagami.rentaxis.domain.entity.TenantFiscalSettings;
import com.datagami.rentaxis.domain.entity.enums.AccountRole;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import com.datagami.rentaxis.domain.entity.enums.ImportBatchStatus;
import com.datagami.rentaxis.domain.entity.enums.JournalDocType;
import com.datagami.rentaxis.domain.entity.enums.JournalSourceType;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.entity.enums.RecognitionStatus;
import com.datagami.rentaxis.domain.entity.enums.UnitStatus;
import com.datagami.rentaxis.domain.entity.enums.VatTiming;
import com.datagami.rentaxis.domain.repository.AccountRepository;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import com.datagami.rentaxis.domain.repository.JournalEntryRepository;
import com.datagami.rentaxis.domain.repository.LandlordOrgFineSettingsRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.NotificationRepository;
import com.datagami.rentaxis.domain.repository.PenaltyAssessmentRepository;
import com.datagami.rentaxis.domain.repository.RecognitionEntryRepository;
import com.datagami.rentaxis.domain.repository.TenantDefaultAccountMappingRepository;
import com.datagami.rentaxis.domain.repository.TenantFiscalSettingsRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import org.apache.poi.ss.usermodel.Workbook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.context.event.EventListener;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Step 1 of the cut-over (spec §10.3): a DRAFT import batch becomes a posted
 * portfolio — contracts on the books at their own contract dates, cheques replayed
 * to the statuses and days PACT recorded, and recognition caught up to the day
 * before the client's books open.
 *
 * <p><b>Every date in this scenario is inside the locked period, and that is the
 * point.</b> The fixture locks the books through 2026-09-30 and every journal the
 * bulk post writes is dated on or before it. They are accepted only because they
 * carry the batch id ({@code PostingService} ~:54), which is also what lets the
 * whole run be reversed later — so "the id is on every journal" is not tidiness,
 * it is the precondition for both.</p>
 */
@SpringBootTest
@Import({ContractImportPostIT.EmailRecorder.class, com.datagami.rentaxis.testsupport.LaterBusinessDayConfig.class})
class ContractImportPostIT extends AbstractPostgresIT {

    /**
     * Every renter-facing email the run publishes, recorded in the thread that
     * publishes it.
     *
     * <p>A plain {@code @EventListener} rather than {@code @RecordApplicationEvents}:
     * the recorder has to work when the publisher is the import executor's thread,
     * and the framework's recorder is bound to the test's own.</p>
     */
    static class EmailRecorder {
        final List<EmailEvent> events = new CopyOnWriteArrayList<>();

        @EventListener
        void on(EmailEvent e) {
            events.add(e);
        }
    }

    @Autowired CutoverFixture fixture;
    @Autowired AccountService accountService;
    @Autowired PropertyAccountService propertyAccounts;
    @Autowired TenantFiscalSettingsRepository fiscalRepo;
    @Autowired AccountRepository accountRepo;
    @Autowired PostingService posting;
    @Autowired ContractImportPersistService contractPersist;
    @Autowired ContractImportValidator contractValidator;
    @Autowired com.datagami.rentaxis.domain.repository.RenterRepository renterRepo;
    @Autowired ContractImportPostService postService;
    @Autowired ImportBatchService batches;
    @Autowired ChequeService chequeService;
    @Autowired LeaseRepository leaseRepo;
    @Autowired ChequeRepository chequeRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired JournalEntryRepository entries;
    @Autowired RecognitionEntryRepository recognitionEntries;
    @Autowired PenaltyAssessmentRepository penalties;
    @Autowired NotificationRepository notifications;
    @Autowired LandlordOrgFineSettingsRepository fineSettings;
    @Autowired TenantDefaultAccountMappingRepository defaultMappings;
    @Autowired EmailRecorder emails;
    @Autowired TransactionTemplate tx;
    @Autowired ImportBatchDiscardService discardService;

    UUID tenantId;

    @BeforeEach
    void setUp() {
        tenantId = fixture.newCutOverTenant("POST");
        fixture.authenticateAsTenantAdmin();
        emails.events.clear();
    }

    @AfterEach
    void clear() {
        TenantContextHolder.clear();
        fixture.clearAuthentication();
    }

    // ------------------------------------------------------------------
    // plumbing
    // ------------------------------------------------------------------

    private UUID importTheTemplate() throws Exception {
        try (Workbook wb = fixture.template()) {
            return contractPersist.persist(wb, fixture.newJob()).batchId();
        }
    }

    private Lease leaseOf(String externalContractRef) {
        return leaseRepo.findAll().stream()
                .filter(l -> externalContractRef.equals(l.getExternalContractRef()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("No lease with externalContractRef " + externalContractRef));
    }

    private UUID leaseIdOf(String ref) {
        return tx.execute(s -> leaseOf(ref).getId());
    }

    private List<JournalEntry> batchJournals(UUID batchId) {
        return tx.execute(s -> entries.findByImportBatchIdOrderByCreatedAtAsc(batchId));
    }

    private static JournalEntry only(List<JournalEntry> all, JournalDocType type, UUID leaseId) {
        List<JournalEntry> hits = all.stream()
                .filter(e -> e.getDocType() == type && leaseId.equals(e.getLeaseId())).toList();
        assertThat(hits).as("%s entries on lease %s", type, leaseId).hasSize(1);
        return hits.get(0);
    }

    // ------------------------------------------------------------------
    // the happy path
    // ------------------------------------------------------------------

    @Test
    void bulkPostWritesEveryJournalIntoTheBatchAndCatchesRecognitionUpToTheCutOver() throws Exception {
        UUID batchId = importTheTemplate();

        BulkPostResult result = postService.post(batchId);

        assertThat(result.leasesPosted()).isEqualTo(2);
        assertThat(result.leasesFailed()).isZero();
        assertThat(result.failures()).isEmpty();
        assertThat(result.chequesCleared()).isEqualTo(1);
        assertThat(result.chequesBounced()).isZero();
        assertThat(result.recognitionEntriesPosted()).isEqualTo(1);

        UUID first = leaseIdOf("SAMPLE-0001");
        tx.executeWithoutResult(s ->
                assertThat(leaseRepo.findById(first).orElseThrow().getStatus()).isEqualTo(LeaseStatus.ACTIVE));
        tx.executeWithoutResult(s -> assertThat(unitRepo.findAll())
                .allSatisfy(u -> assertThat(u.getStatus()).isEqualTo(UnitStatus.OCCUPIED)));

        List<JournalEntry> journals = batchJournals(batchId);
        assertThat(journals).isNotEmpty()
                .allSatisfy(e -> assertThat(e.getImportBatchId()).isEqualTo(batchId));
        assertThat(journals).extracting(JournalEntry::getDocType)
                .contains(JournalDocType.TCO, JournalDocType.PDR, JournalDocType.CRT, JournalDocType.CIL);

        // The TCO is dated the contract date, not the day of the import.
        assertThat(only(journals, JournalDocType.TCO, first).getEntryDate())
                .isEqualTo(LocalDate.of(2026, 9, 11));
        // The CRT is dated the day PACT says the money actually reached the bank.
        assertThat(only(journals, JournalDocType.CRT, first).getEntryDate())
                .isEqualTo(LocalDate.of(2026, 9, 25));

        // journalsPosted is derived from what was written, never from the caller.
        assertThat(result.journalsPosted()).isEqualTo(journals.size());
        assertThat(batches.get(batchId).getStatus()).isEqualTo(ImportBatchStatus.POSTED);
        assertThat(batches.get(batchId).getJournalsPosted()).isEqualTo(journals.size());
    }

    /** No CIL may be dated on or after the cut-over: the client's live books start there. */
    @Test
    void recognitionCatchUpStopsTheDayBeforeTheBooksOpen() throws Exception {
        UUID batchId = importTheTemplate();
        postService.post(batchId);

        assertThat(batchJournals(batchId))
                .filteredOn(e -> e.getDocType() == JournalDocType.CIL)
                .isNotEmpty()
                .allSatisfy(e -> assertThat(e.getEntryDate()).isBefore(CutoverFixture.BOOKS_START));

        // SAMPLE-0001 runs 2026-09-24 – 2027-09-23: exactly one period ends before the
        // books open, 24–30 Sep, and 51,000 / 365 × 7 = 978.08.
        UUID first = leaseIdOf("SAMPLE-0001");
        tx.executeWithoutResult(s -> {
            var schedule = recognitionEntries.findByLease_IdOrderByPeriodStartAsc(first);
            assertThat(schedule).filteredOn(e -> e.getStatus() == RecognitionStatus.POSTED)
                    .singleElement()
                    .satisfies(e -> {
                        assertThat(e.getPeriodStart()).isEqualTo(LocalDate.of(2026, 9, 24));
                        assertThat(e.getPeriodEnd()).isEqualTo(LocalDate.of(2026, 9, 30));
                        assertThat(e.getAmount()).isEqualByComparingTo("978.08");
                    });
            // The rest of the year stays PLANNED for the ordinary month-end close.
            assertThat(schedule).filteredOn(e -> e.getStatus() == RecognitionStatus.PLANNED).isNotEmpty();
        });

        // SAMPLE-0002's term starts on the day the books open, so it has nothing to
        // catch up and must not have been given a CIL anyway.
        UUID second = leaseIdOf("SAMPLE-0002");
        assertThat(batchJournals(batchId))
                .filteredOn(e -> e.getDocType() == JournalDocType.CIL && second.equals(e.getLeaseId()))
                .isEmpty();
    }

    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired com.datagami.rentaxis.core.service.lease.LeaseTerminationService termination;

    /** The template, with SAMPLE-0002's one VAT-bearing cheque re-dated / re-stated. */
    private UUID importWithSample2Cheque(String chequeDate, String status, String clearedDate) throws Exception {
        try (Workbook wb = fixture.template()) {
            var sheet = wb.getSheet("Cheques");
            var row = sheet.getRow(3);
            assertThat(row.getCell(0).getStringCellValue()).isEqualTo("SAMPLE-0002");
            row.getCell(4).setCellValue(chequeDate);
            row.getCell(10).setCellValue(status);
            if (clearedDate != null) {
                row.getCell(11, org.apache.poi.ss.usermodel.Row.MissingCellPolicy.CREATE_NULL_AS_BLANK).setCellValue(clearedDate);
                row.getCell(12, org.apache.poi.ss.usermodel.Row.MissingCellPolicy.CREATE_NULL_AS_BLANK).setCellValue(clearedDate);
            }
            return contractPersist.persist(wb, fixture.newJob()).batchId();
        }
    }

    /**
     * Spec 2026-09-24 §1, cut-over ruling: PACT already declared a cut-over
     * contract's VAT on its contract date, so the import posts it on the CONTRACT
     * model. SAMPLE-0002 charges 1,050 of VAT on 21,000 of rent: its TCO credits
     * Output VAT with the whole 1,050 and Output VAT – not yet due with nothing, and
     * there is no tax point, no VTP and no tax invoice of ours — not in the batch and
     * not waiting for the live books either (its one instalment is dated 1 Oct, the
     * day the books open).
     */
    @Test
    void aCutOverContractIsPostedOnTheContractVatModel() throws Exception {
        UUID batchId = importTheTemplate();
        tx.executeWithoutResult(s -> assertThat(leaseOf("SAMPLE-0002").getVatTiming())
                .as("the draft the import writes").isEqualTo(VatTiming.CONTRACT));

        assertThat(postService.post(batchId).leasesFailed()).isZero();

        UUID second = leaseIdOf("SAMPLE-0002");
        tx.executeWithoutResult(s -> assertThat(leaseOf("SAMPLE-0002").getVatTiming()).isEqualTo(VatTiming.CONTRACT));
        JournalEntry tco = only(batchJournals(batchId), JournalDocType.TCO, second);
        assertThat(creditOnRole(tco.getId(), AccountRole.OUTPUT_VAT)).isEqualByComparingTo("1050.00");
        assertThat(creditOnRole(tco.getId(), AccountRole.OUTPUT_VAT_DEFERRED)).isEqualByComparingTo("0.00");
        assertNoInstalmentVat(batchId, second);
    }

    /**
     * An instalment PACT says was received early changes nothing either: a CONTRACT
     * lease has no tax point for the replayed clearance to move.
     */
    @Test
    void anEarlyReceiptReplayedByTheImportDeclaresNothingAgain() throws Exception {
        UUID batchId = importWithSample2Cheque("2026-10-01", "CLEARED", "2026-09-15");
        assertThat(postService.post(batchId).leasesFailed()).isZero();

        assertNoInstalmentVat(batchId, leaseIdOf("SAMPLE-0002"));
    }

    /**
     * R1 P2-6: PACT's history is authoritative. A receipt PACT recorded before the
     * row's posting date (advance cash taken before PACT booked it) replays as it
     * is; the "not before it was booked" rule guards live actions only.
     */
    @Test
    void aReceiptPactRecordedBeforeTheRowWasBookedStillReplays() throws Exception {
        UUID batchId;
        try (org.apache.poi.ss.usermodel.Workbook wb = fixture.template()) {
            var sheet = wb.getSheet("Cheques");
            var header = sheet.getRow(0);
            int posting = -1;
            for (int c = 0; c < header.getLastCellNum(); c++) {
                if ("PostingDate".equals(header.getCell(c).getStringCellValue().trim())) posting = c;
            }
            assertThat(posting).as("the PostingDate column").isNotNegative();
            var row = sheet.getRow(3);
            assertThat(row.getCell(0).getStringCellValue()).isEqualTo("SAMPLE-0002");
            row.getCell(posting, org.apache.poi.ss.usermodel.Row.MissingCellPolicy.CREATE_NULL_AS_BLANK)
                    .setCellValue("2026-09-20");
            row.getCell(4).setCellValue("2026-10-01");
            row.getCell(10).setCellValue("CLEARED");
            row.getCell(11, org.apache.poi.ss.usermodel.Row.MissingCellPolicy.CREATE_NULL_AS_BLANK).setCellValue("2026-09-15");
            row.getCell(12, org.apache.poi.ss.usermodel.Row.MissingCellPolicy.CREATE_NULL_AS_BLANK).setCellValue("2026-09-15");
            batchId = contractPersist.persist(wb, fixture.newJob()).batchId();
        }
        assertThat(postService.post(batchId).leasesFailed()).isZero();
        UUID leaseId = leaseIdOf("SAMPLE-0002");
        assertThat(jdbc.queryForObject("""
                select count(*) from journal_entries je join cheques c on c.crt_journal_id = je.id
                where c.lease_id = ? and je.entry_date = date '2026-09-15'""", Long.class, leaseId))
                .as("the clearance replayed on PACT's date").isEqualTo(1L);
    }

    /**
     * A draft written before changeset 108 was defaulted to INSTALMENT; the bulk post
     * puts it on the CONTRACT model all the same, because the rule is about where the
     * contract came from, not about what its draft says.
     */
    @Test
    void aCutOverDraftStillMarkedInstalmentIsPostedOnTheContractModel() throws Exception {
        UUID batchId = importWithSample2Cheque("2026-09-20", "REGISTERED", null);
        UUID second = leaseIdOf("SAMPLE-0002");
        jdbc.update("update leases set vat_timing = 'INSTALMENT' where id = ?", second);

        assertThat(postService.post(batchId).leasesFailed()).isZero();

        tx.executeWithoutResult(s -> assertThat(leaseRepo.findById(second).orElseThrow().getVatTiming())
                .isEqualTo(VatTiming.CONTRACT));
        JournalEntry tco = only(batchJournals(batchId), JournalDocType.TCO, second);
        assertThat(creditOnRole(tco.getId(), AccountRole.OUTPUT_VAT)).isEqualByComparingTo("1050.00");
        assertNoInstalmentVat(batchId, second);
    }

    /**
     * F14-18: a cut-over replays PACT, which booked every fee as income on the
     * contract date — so a periodic fee is not deferred, whatever the draft says.
     */
    @Test
    void aCutOverContractKeepsItsPeriodicFeesAsIncomeAtPosting() throws Exception {
        UUID batchId;
        try (Workbook wb = fixture.template()) {
            var row = wb.getSheet("Contracts").getRow(2);
            assertThat(row.getCell(11).getStringCellValue()).isEqualTo("SECURITY_DEPOSIT");
            row.getCell(11).setCellValue("PARKING_FEE");
            row.getCell(16).setCellValue("Annual parking");
            batchId = contractPersist.persist(wb, fixture.newJob()).batchId();
        }
        UUID first = leaseIdOf("SAMPLE-0001");
        // Even a draft that somehow says OVER_TERM is posted on the old model.
        jdbc.update("update leases set fee_timing = 'OVER_TERM' where id = ?", first);

        assertThat(postService.post(batchId).leasesFailed()).isZero();

        tx.executeWithoutResult(s -> assertThat(leaseRepo.findById(first).orElseThrow().getFeeTiming())
                .isEqualTo(com.datagami.rentaxis.domain.entity.enums.FeeTiming.AT_POSTING));
        JournalEntry tco = only(batchJournals(batchId), JournalDocType.TCO, first);
        assertThat(creditOnRole(tco.getId(), AccountRole.UNEARNED_CHARGES)).isEqualByComparingTo("0");
        assertThat(jdbc.queryForObject("select count(*) from rent_segments where lease_id = ? and income_account_id is not null",
                Long.class, first)).isZero();
        assertThat(jdbc.queryForObject("select coalesce(sum(l.credit), 0) from journal_lines l join accounts a on a.id = l.account_id"
                + " where l.journal_entry_id = ? and a.account_type = 'INCOME'", BigDecimal.class, tco.getId()))
                .isEqualByComparingTo("5000.00");
    }

    /**
     * S16-10: a cut-over split into two workbooks. The second one's contracts name
     * both renters the first (posted) one created — renter one listed again on its
     * Renters sheet, renter two only on Contracts. Both are matched by email to the
     * existing records: no validation error, no second renter, one ledger per person.
     */
    @Test
    void aSecondWorkbookAttachesContractsToRentersTheFirstOneCreated() throws Exception {
        UUID first = importTheTemplate();
        UUID renterOne = tx.execute(s -> leaseOf("SAMPLE-0001").getRenter().getId());
        UUID renterTwo = tx.execute(s -> leaseOf("SAMPLE-0002").getRenter().getId());
        // Review of #454: renter one has no mobile on record (an older tenant); the second
        // workbook lists them again with one, which the matched record takes up.
        tx.executeWithoutResult(s -> renterRepo.findById(renterOne).ifPresent(r -> {
            r.setPhone(null);
            renterRepo.save(r);
        }));

        try (Workbook wb = secondWorkbook()) {
            wb.getSheet("Renters").getRow(1).getCell(3, org.apache.poi.ss.usermodel.Row.MissingCellPolicy.CREATE_NULL_AS_BLANK)
                    .setCellValue("٠٥٠ ٧٧٧ ١٢٣٤");
            // Ruling 10 Dec 2026 (#528): a renter a DRAFT batch made is reused too. Discarding
            // that batch keeps them while a lease names them — see
            // discardingTheFirstDraftBatchKeepsTheRentersTheSecondReused.
            var early = tx.execute(s -> contractValidator.validate(wb));
            assertThat(early.errors()).as("validation errors while the first batch is a DRAFT").isEmpty();
            assertThat(postService.post(first).leasesFailed()).isZero();

            var outcome = tx.execute(s -> contractValidator.validate(wb));
            assertThat(outcome.errors()).as("validation errors").isEmpty();
            UUID second = contractPersist.persist(wb, fixture.newJob()).batchId();
            assertThat(postService.post(second).leasesFailed()).isZero();
        }
        long renterCount = tx.execute(s -> renterRepo.findAll().stream()
                .filter(r -> tenantId.equals(r.getTenantId())).count());
        assertThat(renterCount).as("no duplicate renters").isEqualTo(2);
        UUID wb2One = tx.execute(s -> leaseOf("WB2-0001").getRenter().getId());
        UUID wb2Two = tx.execute(s -> leaseOf("WB2-0002").getRenter().getId());
        assertThat(wb2One).isEqualTo(renterOne);
        assertThat(wb2Two).isEqualTo(renterTwo);
        String phoneNow = tx.execute(s -> renterRepo.findById(renterOne).orElseThrow().getPhone());
        assertThat(phoneNow).as("the matched tenant takes the sheet's mobile, normalized").isEqualTo("050 777 1234");
    }

    /**
     * #528: the second workbook reuses the renters a first batch made while that batch is
     * still a DRAFT. Discarding the first batch must not pull them away from the second:
     * the reusing batch never links them as its own, and the discard keeps a renter a
     * lease still names. The second batch then posts as if nothing happened.
     */
    @Test
    void discardingTheFirstDraftBatchKeepsTheRentersTheSecondReused() throws Exception {
        UUID first = importTheTemplate();
        UUID renterOne = tx.execute(s -> leaseOf("SAMPLE-0001").getRenter().getId());
        UUID renterTwo = tx.execute(s -> leaseOf("SAMPLE-0002").getRenter().getId());
        UUID second;
        try (Workbook wb = secondWorkbook()) {
            assertThat(tx.execute(s -> contractValidator.validate(wb)).errors()).isEmpty();
            second = contractPersist.persist(wb, fixture.newJob()).batchId();
        }
        assertThat(batches.createdEntities(second)).extracting(e -> e.getEntityType().name())
                .doesNotContain("RENTER");

        var result = discardService.discard(first);

        assertThat(result.rentersDeleted()).isZero();
        assertThat(result.kept()).filteredOn(k -> "RENTER".equals(k.type()))
                .extracting(ImportBatchDiscardService.Kept::id).containsExactlyInAnyOrder(renterOne, renterTwo);
        assertThat(result.kept()).filteredOn(k -> "RENTER".equals(k.type()))
                .allSatisfy(k -> assertThat(k.reason()).contains("lease(s) still belong to this renter"));
        assertThat(renterRepo.existsById(renterOne)).isTrue();
        assertThat(renterRepo.existsById(renterTwo)).isTrue();
        UUID wb2One = tx.execute(s -> leaseOf("WB2-0001").getRenter().getId());
        UUID wb2Two = tx.execute(s -> leaseOf("WB2-0002").getRenter().getId());
        assertThat(wb2One).isEqualTo(renterOne);
        assertThat(wb2Two).isEqualTo(renterTwo);
        assertThat(postService.post(second).leasesFailed()).isZero();
    }

    /**
     * The template as a second workbook: its own property, contracts and cheques;
     * renter one listed again (email in another case — matched case-insensitively),
     * renter two only on Contracts, named by the optional RenterName column.
     */
    private Workbook secondWorkbook() throws Exception {
        Workbook wb = fixture.template();
        for (org.apache.poi.ss.usermodel.Sheet sheet : wb) {
            for (org.apache.poi.ss.usermodel.Row row : sheet) {
                for (org.apache.poi.ss.usermodel.Cell cell : row) {
                    if (cell.getCellType() != org.apache.poi.ss.usermodel.CellType.STRING) continue;
                    String v = cell.getStringCellValue();
                    String w = v.replace("Sample Tower", "Second Tower").replace("SAMPLE-000", "WB2-000")
                            .replace("EJ-2026-", "EJ2-2026-").replace("10000", "20000");
                    if (!w.equals(v)) cell.setCellValue(w);
                }
            }
        }
        org.apache.poi.ss.usermodel.Sheet renters = wb.getSheet("Renters");
        renters.getRow(1).getCell(2).setCellValue("Sample.Renter.ONE@example.com");
        renters.removeRow(renters.getRow(2));
        org.apache.poi.ss.usermodel.Sheet contracts = wb.getSheet("Contracts");
        contracts.getRow(0).createCell(17).setCellValue("RenterName");
        contracts.getRow(3).createCell(17).setCellValue("sample renter two");
        return wb;
    }

    /**
     * R1 P2-2: renters.email is not unique. When two renters of the organisation share
     * the email a later workbook names, the contract is refused — never attached to
     * whichever row the database returns first.
     */
    @Test
    void aSharedEmailIsRefusedRatherThanGuessed() throws Exception {
        UUID first = importTheTemplate();
        assertThat(postService.post(first).leasesFailed()).isZero();
        tx.executeWithoutResult(s -> {
            com.datagami.rentaxis.domain.entity.Renter twin = new com.datagami.rentaxis.domain.entity.Renter();
            twin.setNameEn("Sample Renter Two Holdings");
            twin.setEmail("SAMPLE.renter.two@example.com ");
            renterRepo.save(twin);
        });
        try (Workbook wb = secondWorkbook()) {
            var outcome = tx.execute(s -> contractValidator.validate(wb));
            assertThat(outcome.errors()).anySatisfy(e -> {
                assertThat(e.getField()).isEqualTo("RenterEmail");
                assertThat(e.getMessage()).contains("2 tenants").contains("Sample Renter Two Holdings");
            });
        }
    }

    /**
     * #369 R1 nit: if the organisation's renters change between validation and persist
     * (here: a second renter takes the email after the workbook validated), persist
     * refuses that row as a row error — never attaches to a guess, never fails the job
     * with a stack trace.
     */
    @Test
    void aMatchThatChangedSinceValidationIsThatRowsError() throws Exception {
        UUID first = importTheTemplate();
        assertThat(postService.post(first).leasesFailed()).isZero();
        try (Workbook wb = secondWorkbook()) {
            assertThat(tx.execute(s -> contractValidator.validate(wb)).errors()).isEmpty();
            tx.executeWithoutResult(s -> {
                com.datagami.rentaxis.domain.entity.Renter twin = new com.datagami.rentaxis.domain.entity.Renter();
                twin.setNameEn("Sample Renter Two Holdings");
                twin.setEmail("sample.renter.two@example.com");
                renterRepo.save(twin);
            });
            assertThatThrownBy(() -> contractPersist.persist(wb, fixture.newJob()))
                    .isInstanceOfSatisfying(ImportRowRefusedException.class, e -> {
                        assertThat(e.row().getSheet()).isEqualTo("Contracts");
                        assertThat(e.row().getField()).isEqualTo("RenterEmail");
                        assertThat(e.row().getRow()).isEqualTo(4);
                        assertThat(e.row().getMessage()).contains("2 tenants");
                    });
        }
    }

    /**
     * And terminating it later takes the legacy path: the TCR credits the VAT on the
     * unearned rent straight back out of Output VAT, with no deferred-VAT settlement
     * and no instalment tax points. S16-04: the VAT handed back carries its tax credit
     * note (the one TERMINATION_ADJUSTMENT point), naming the previous system's
     * contract invoice — undocumented, it broke the VAT return's output check.
     */
    @Test
    void aCutOverVatContractTerminatesOnTheLegacyPath() throws Exception {
        UUID batchId = importTheTemplate();
        assertThat(postService.post(batchId).leasesFailed()).isZero();
        UUID second = leaseIdOf("SAMPLE-0002");
        LocalDate t = LocalDate.of(2027, 1, 15);

        var preview = termination.preview(second, t);
        assertThat(preview.unearnedRent()).isPositive();
        assertThat(preview.unearnedVat()).isEqualByComparingTo(
                preview.unearnedRent().multiply(new BigDecimal("0.05")).setScale(2, java.math.RoundingMode.HALF_UP));
        assertThat(preview.vatSettlement().pendingCancelled()).isEqualByComparingTo("0");
        assertThat(preview.vatSettlement().declaredAtTermination()).isEqualByComparingTo("0");
        assertThat(preview.vatSettlement().creditedBack()).isEqualByComparingTo("0");

        termination.terminate(second, new com.datagami.rentaxis.api.dto.lease.TerminateLeaseRequest(t, null, null, null), null);

        UUID tcr = tx.execute(s -> leaseRepo.findById(second).orElseThrow().getTerminationJournalId());
        assertThat(tcr).isNotNull();
        assertThat(debitOnRole(tcr, AccountRole.OUTPUT_VAT)).isEqualByComparingTo(preview.unearnedVat());
        assertThat(debitOnRole(tcr, AccountRole.OUTPUT_VAT_DEFERRED)).isEqualByComparingTo("0.00");
        assertThat(batchJournals(batchId)).noneMatch(e -> e.getDocType() == JournalDocType.VTP);
        assertThat(jdbc.queryForList("select kind from vat_tax_points where lease_id = ?", String.class, second))
                .containsExactly("TERMINATION_ADJUSTMENT");
        assertThat(jdbc.queryForList("select kind || ' ' || vat_amount || ' ' || issue_date from tax_invoices where lease_id = ?",
                String.class, second)).containsExactly("CREDIT_NOTE " + preview.unearnedVat().setScale(2) + " " + t);
    }

    private void assertNoInstalmentVat(UUID batchId, UUID leaseId) {
        assertThat(batchJournals(batchId)).noneMatch(e -> e.getDocType() == JournalDocType.VTP);
        assertThat(jdbc.queryForObject("select count(*) from journal_entries where lease_id = ? and doc_type = 'VTP'",
                Long.class, leaseId)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from vat_tax_points where lease_id = ?", Long.class, leaseId))
                .as("no VAT schedule").isZero();
        assertThat(jdbc.queryForObject("select count(*) from tax_invoices where lease_id = ?", Long.class, leaseId))
                .as("no tax invoice or credit note").isZero();
    }

    /** Σ credit on the journal's lines whose account the tenant's default mapping for {@code role} points at. */
    private BigDecimal creditOnRole(UUID journalId, AccountRole role) {
        return sumOnRole(journalId, role, "credit");
    }

    private BigDecimal debitOnRole(UUID journalId, AccountRole role) {
        return sumOnRole(journalId, role, "debit");
    }

    private BigDecimal sumOnRole(UUID journalId, AccountRole role, String side) {
        return jdbc.queryForObject("select coalesce(sum(l." + side + "), 0) from journal_lines l"
                + " join tenant_default_account_mappings m on m.account_id = l.account_id and m.role = ?"
                + " where l.journal_entry_id = ?", BigDecimal.class, role.name(), journalId);
    }

    /**
     * R4, the other half: an ordinary transition on the very same lease, after the
     * cut-over, must NOT land in the batch — otherwise "reverse the batch" would
     * take a payment the renter really made back off the books.
     */
    @Test
    void aTransitionMadeAfterTheCutOverCarriesNoBatchId() throws Exception {
        UUID batchId = importTheTemplate();
        postService.post(batchId);
        int imported = batchJournals(batchId).size();

        // The imported row keeps its own cheque date, and a post-dated cheque may
        // not be banked before it — so the date the clerk would actually use is
        // the cheque's own, not a fixed one.
        Cheque row = tx.execute(s -> chequeRepo
                .findByLease_IdOrderBySeqNoAsc(leaseOf("SAMPLE-0001").getId()).stream()
                .filter(c -> "100002".equals(c.getChequeNumber())).findFirst().orElseThrow());
        UUID registered = row.getId();
        LocalDate payableOn = row.getChequeDate();

        chequeService.deposit(registered, ChequeActionRequest.on(payableOn));
        chequeService.clear(registered, ChequeActionRequest.on(payableOn.plusDays(1)));

        assertThat(batchJournals(batchId)).hasSize(imported);
        tx.executeWithoutResult(s -> assertThat(entries.findAll())
                .filteredOn(e -> e.getDocType() == JournalDocType.CRT
                        && e.getEntryDate().isEqual(payableOn.plusDays(1)))
                .singleElement()
                .satisfies(e -> assertThat(e.getImportBatchId()).isNull()));
    }

    // ------------------------------------------------------------------
    // owner ruling 14 Dec 2026: blank MICR on a cut-over cheque row
    // ------------------------------------------------------------------

    @Autowired com.datagami.rentaxis.core.service.cheque.ChequeDetailsService chequeDetails;

    /** The template with SAMPLE-0001's cheque rows' RoutingNo and AccountNo left blank. */
    private Workbook templateWithSample1MicrBlank() throws Exception {
        Workbook wb = fixture.template();
        var sheet = wb.getSheet("Cheques");
        var hi = new com.datagami.rentaxis.core.service.SheetCells.HeaderIndex(sheet);
        int routing = hi.col("RoutingNo");
        int account = hi.col("AccountNo");
        assertThat(routing).isNotNegative();
        assertThat(account).isNotNegative();
        int blanked = 0;
        for (int i = 1; i <= sheet.getLastRowNum(); i++) {
            var row = sheet.getRow(i);
            if (row == null || row.getCell(0) == null || !"SAMPLE-0001".equals(row.getCell(0).getStringCellValue())) continue;
            row.getCell(routing, org.apache.poi.ss.usermodel.Row.MissingCellPolicy.CREATE_NULL_AS_BLANK).setBlank();
            row.getCell(account, org.apache.poi.ss.usermodel.Row.MissingCellPolicy.CREATE_NULL_AS_BLANK).setBlank();
            blanked++;
        }
        assertThat(blanked).isEqualTo(2);
        return wb;
    }

    @Test
    void aChequeImportedWithoutItsMicrNumbersPostsButIsDepositedOnlyOnceTheyAreFilledIn() throws Exception {
        UUID batchId;
        try (Workbook wb = templateWithSample1MicrBlank()) {
            // The dry run: no error, one warning per cheque row that is missing them.
            var outcome = tx.execute(s -> contractValidator.validate(wb));
            assertThat(outcome.errors()).isEmpty();
            assertThat(outcome.warnings()).filteredOn(w -> w.getMessage().contains("routing/account missing"))
                    .hasSize(2)
                    .allSatisfy(w -> {
                        assertThat(w.getSheet()).isEqualTo("Cheques");
                        assertThat(w.getMessage()).startsWith("RoutingNo and AccountNo are blank.")
                                .contains("before it is deposited");
                    });
            batchId = contractPersist.persist(wb, fixture.newJob()).batchId();
        }

        // Persisted with the mark, and without inventing numbers.
        UUID first = leaseIdOf("SAMPLE-0001");
        UUID second = leaseIdOf("SAMPLE-0002");
        tx.executeWithoutResult(s -> {
            List<Cheque> rows = chequeRepo.findByLease_IdOrderBySeqNoAsc(first);
            assertThat(rows).hasSize(2).allSatisfy(c -> {
                assertThat(c.getRoutingNumber()).isNull();
                assertThat(c.getDraweeAccountNo()).isNull();
            });
            // PR #541 review: only the cheque imported REGISTERED is marked. The one the
            // sheet says the previous owner cleared is past its deposit and can never be
            // edited, so a mark on it could never be released.
            assertThat(rows).filteredOn(c -> "100002".equals(c.getChequeNumber())).singleElement()
                    .satisfies(c -> assertThat(c.isMicrMissingAtImport()).isTrue());
            assertThat(rows).filteredOn(c -> "100001".equals(c.getChequeNumber())).singleElement()
                    .satisfies(c -> {
                        assertThat(c.isMicrMissingAtImport()).as("imported CLEARED").isFalse();
                        assertThat(c.awaitsMicr()).isFalse();
                    });
            assertThat(chequeRepo.findByLease_IdOrderBySeqNoAsc(second))
                    .allSatisfy(c -> assertThat(c.isMicrMissingAtImport()).isFalse());
        });

        // The post does not refuse them: both contracts post, and the cheque PACT
        // recorded as cleared is replayed through its deposit.
        BulkPostResult result = postService.post(batchId);
        assertThat(result.leasesFailed()).isZero();
        assertThat(result.leasesPosted()).isEqualTo(2);
        Cheque outstanding = tx.execute(s -> {
            assertThat(leaseOf("SAMPLE-0001").getStatus()).isEqualTo(LeaseStatus.ACTIVE);
            List<Cheque> rows = chequeRepo.findByLease_IdOrderBySeqNoAsc(first);
            Cheque cleared = rows.stream().filter(c -> "100001".equals(c.getChequeNumber())).findFirst().orElseThrow();
            assertThat(cleared.getStatus()).isEqualTo(ChequeStatus.CLEARED);
            assertThat(cleared.getCrtJournalId()).isNotNull();
            Cheque registered = rows.stream().filter(c -> "100002".equals(c.getChequeNumber())).findFirst().orElseThrow();
            assertThat(registered.getStatus()).isEqualTo(ChequeStatus.REGISTERED);
            assertThat(registered.getPdrJournalId()).isNotNull();
            return registered;
        });
        UUID id = outstanding.getId();
        LocalDate payableOn = outstanding.getChequeDate();

        // Refused at deposit, alone or in a batch, until the numbers are filled in.
        assertThatThrownBy(() -> chequeService.deposit(id, ChequeActionRequest.on(payableOn)))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("Cheque 100002 was imported without its routing number and account number"
                        + " (routing/account missing)")
                .hasMessageContaining("must be filled in before it is deposited")
                .hasMessageContaining("Fill them in on the cheque's details, then deposit it.");
        assertThatThrownBy(() -> chequeService.depositBatch(
                new com.datagami.rentaxis.api.dto.cheque.DepositBatchRequest(List.of(id), payableOn, null)))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("100002 was imported without its routing number and account number");
        ChequeStatus still = tx.execute(s -> chequeRepo.findById(id).orElseThrow().getStatus());
        assertThat(still).isEqualTo(ChequeStatus.REGISTERED);

        // PR #541 review: an all-zero pair is a placeholder; the details dialog refuses
        // it, so it cannot release the deposit gate.
        assertThatThrownBy(() -> chequeDetails.updateDetails(id, new com.datagami.rentaxis.api.dto.lease.ChequeRowInput(
                null, null, null, null, null, null, null, null, null, null, null)
                .withMicr("000000000", "0000000000")))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("all zeros");
        Boolean awaits = tx.execute(s -> chequeRepo.findById(id).orElseThrow().awaitsMicr());
        assertThat(awaits).isTrue();

        // Filled in on the cheque's details: the mark is released and the deposit goes through.
        var filled = chequeDetails.updateDetails(id, new com.datagami.rentaxis.api.dto.lease.ChequeRowInput(
                null, null, null, null, null, null, null, null, null, null, null)
                .withMicr("302620122", "0101234567001"));
        assertThat(filled.micrMissing()).isFalse();
        assertThat(filled.routingNumber()).isEqualTo("302620122");
        var deposited = chequeService.deposit(id, ChequeActionRequest.on(payableOn));
        assertThat(deposited.status()).isEqualTo(ChequeStatus.DEPOSITED);
        assertThat(deposited.micrMissing()).isFalse();
    }

    @Autowired com.datagami.rentaxis.core.service.lease.ChequeGenerationService chequeGeneration;

    /**
     * PR #544 review: regenerating a grid the cut-over imported would delete the
     * previous owner's rows and their imported history and write the full value as
     * fresh cheques, so it is refused; the rows are edited instead. A contract the
     * cut-over did not touch still regenerates.
     */
    @Test
    void aCutoverImportedGridIsNotRegenerated() throws Exception {
        try (Workbook wb = templateWithSample1MicrBlank()) {
            contractPersist.persist(wb, fixture.newJob());
        }
        UUID first = leaseIdOf("SAMPLE-0001");
        List<UUID> before = tx.execute(s -> chequeRepo.findByLease_IdOrderBySeqNoAsc(first).stream()
                .map(Cheque::getId).toList());

        assertThatThrownBy(() -> chequeGeneration.generate(first, null, null))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("imported at cut-over")
                .hasMessageContaining("drop the previous owner's collections and the imported cheque history")
                .hasMessageContaining("edit the rows instead");

        tx.executeWithoutResult(s -> {
            List<Cheque> rows = chequeRepo.findByLease_IdOrderBySeqNoAsc(first);
            assertThat(rows).extracting(Cheque::getId).containsExactlyElementsOf(before);
            assertThat(rows).allSatisfy(c -> assertThat(c.getImportedStatus()).isNotNull());
        });
    }

    /**
     * PR #544 review: the "routing/account missing" mark is the imported cheque's own.
     * Saving the grid keeps it on that cheque, and a cheque typed onto the same grid by
     * hand is not marked, so the post asks it for its MICR numbers.
     */
    @Test
    void aChequeAddedByHandToAMarkedGridNeedsItsMicrAtThePost() throws Exception {
        UUID batchId;
        try (Workbook wb = templateWithSample1MicrBlank()) {
            batchId = contractPersist.persist(wb, fixture.newJob()).batchId();
        }
        UUID first = leaseIdOf("SAMPLE-0001");
        List<com.datagami.rentaxis.api.dto.lease.ChequeRowInput> rows = tx.execute(s -> {
            List<com.datagami.rentaxis.api.dto.lease.ChequeRowInput> out = new java.util.ArrayList<>();
            LocalDate last = null;
            for (Cheque c : chequeRepo.findByLease_IdOrderBySeqNoAsc(first)) {
                out.add(new com.datagami.rentaxis.api.dto.lease.ChequeRowInput(c.getId(), c.getSeqNo(),
                        c.getPostingDate(), c.getChequeNumber(), c.getChequeDate(), c.getPayeeBank(),
                        c.getPayerName(), c.getDebitAccount() == null ? null : c.getDebitAccount().getId(),
                        c.getAmount(), c.getNarration(), c.getMode(), c.getVatAmount(), c.getRowKind(),
                        c.getDraweeAccountNo(), c.getRoutingNumber()));
                last = c.getChequeDate();
            }
            // Typed by hand: a cheque with its number and no MICR pair.
            out.add(new com.datagami.rentaxis.api.dto.lease.ChequeRowInput(null, null, null, "100003",
                    last.plusMonths(1), "Sample Bank", null, null, new BigDecimal("1000.00"), "Added by hand",
                    com.datagami.rentaxis.domain.entity.enums.ChequeMode.PDC, null, null));
            return out;
        });
        chequeGeneration.saveRows(first, rows);

        tx.executeWithoutResult(s -> {
            List<Cheque> saved = chequeRepo.findByLease_IdOrderBySeqNoAsc(first);
            assertThat(saved).hasSize(3);
            assertThat(saved).filteredOn(c -> "100002".equals(c.getChequeNumber())).singleElement()
                    .satisfies(c -> assertThat(c.isMicrMissingAtImport()).as("retained, still marked").isTrue());
            assertThat(saved).filteredOn(c -> "100003".equals(c.getChequeNumber())).singleElement()
                    .satisfies(c -> assertThat(c.isMicrMissingAtImport()).as("typed by hand").isFalse());
        });

        BulkPostResult result = postService.post(batchId);
        assertThat(result.leases())
                .filteredOn(o -> "SAMPLE-0001".equals(o.externalContractRef()))
                .singleElement()
                .satisfies(o -> {
                    assertThat(o.outcome()).isEqualTo(LeaseOutcome.Outcome.FAILED);
                    assertThat(o.reason()).contains("(100003) has no routing number")
                            .contains("(100003) has no account number")
                            .doesNotContain("(100002) has no routing number");
                });
    }

    // ------------------------------------------------------------------
    // cheque replay
    // ------------------------------------------------------------------

    @Test
    void aBouncedChequeReplaysAsCbrOnItsOwnDate() throws Exception {
        UUID batchId = importTemplateWithSecondChequeBounced();

        BulkPostResult result = postService.post(batchId);

        assertThat(result.chequesBounced()).isEqualTo(1);
        UUID first = leaseIdOf("SAMPLE-0001");
        assertThat(only(batchJournals(batchId), JournalDocType.CBR, first).getEntryDate())
                .isEqualTo(LocalDate.of(2026, 9, 28));
        tx.executeWithoutResult(s -> assertThat(chequeRepo.findByLease_IdOrderBySeqNoAsc(first))
                .filteredOn(c -> "100002".equals(c.getChequeNumber()))
                .singleElement()
                .satisfies(c -> {
                    assertThat(c.getStatus()).isEqualTo(ChequeStatus.BOUNCED);
                    assertThat(c.getDepositedAt()).isEqualTo(LocalDate.of(2026, 9, 26));
                    assertThat(c.getBouncedAt()).isEqualTo(LocalDate.of(2026, 9, 28));
                }));
    }

    /**
     * PACT already dealt with the fines it raised while it was the system of record.
     * A cut-over that re-proposed them would put a year of historical penalties on
     * finance's worklist on the first morning.
     */
    @Test
    void anImportedBounceProposesNoPenaltyAndTellsNobody() throws Exception {
        landlordProposesAFineOnEveryBounce();
        UUID batchId = importTemplateWithSecondChequeBounced();

        postService.post(batchId);

        tx.executeWithoutResult(s -> assertThat(penalties.findAll()).isEmpty());
        tx.executeWithoutResult(s -> assertThat(notifications.findAll()).isEmpty());
        assertThat(emails.events).isEmpty();
    }

    /** The same rule seen from the user-facing door: an ordinary bounce still proposes. */
    @Test
    void anOrdinaryBounceAfterTheCutOverStillProposesTheSamePenalty() throws Exception {
        landlordProposesAFineOnEveryBounce();
        UUID batchId = importTheTemplate();
        postService.post(batchId);

        // The imported row keeps its own cheque date, and a post-dated cheque may
        // not be banked before it — so the date the clerk would actually use is
        // the cheque's own, not a fixed one.
        Cheque row = tx.execute(s -> chequeRepo
                .findByLease_IdOrderBySeqNoAsc(leaseOf("SAMPLE-0001").getId()).stream()
                .filter(c -> "100002".equals(c.getChequeNumber())).findFirst().orElseThrow());
        UUID registered = row.getId();
        LocalDate payableOn = row.getChequeDate();
        chequeService.deposit(registered, ChequeActionRequest.on(payableOn));
        chequeService.bounce(registered, ChequeActionRequest.on(payableOn.plusDays(1)));

        tx.executeWithoutResult(s -> assertThat(penalties.findAll()).hasSize(1));
    }

    private void landlordProposesAFineOnEveryBounce() {
        LandlordOrgFineSettings s = new LandlordOrgFineSettings();
        s.setLandlordOrgId(tenantId);
        s.setFineBounceAmount(new BigDecimal("500.00"));
        s.setFineSignatureMismatchAmount(new BigDecimal("500.00"));
        s.setFineAccountClosedAmount(new BigDecimal("500.00"));
        s.setFineGraceDays(0);
        s.setFinePerDayRate(BigDecimal.ZERO);
        s.setBouncesBeforePenalty(1);
        s.setAutoProposeChequeReturn(true);
        s.setAutoProposeLatePayment(true);
        fineSettings.save(s);
    }

    /** The template with SAMPLE-0001's second instalment returned by the bank on 28 Sep. */
    private UUID importTemplateWithSecondChequeBounced() throws Exception {
        try (Workbook wb = fixture.template()) {
            CutoverFixture.set(wb, "Cheques", 2, 4, "2026-09-24");   // ChequeDate, so the bank dates are legal
            CutoverFixture.set(wb, "Cheques", 2, 10, "BOUNCED");     // Status
            CutoverFixture.set(wb, "Cheques", 2, 11, "2026-09-26");  // DepositedDate
            CutoverFixture.set(wb, "Cheques", 2, 13, "2026-09-28");  // BouncedDate
            return contractPersist.persist(wb, fixture.newJob()).batchId();
        }
    }

    // ------------------------------------------------------------------
    // per-lease isolation, idempotence, concurrency
    // ------------------------------------------------------------------

    /**
     * One bad contract must not abort the run. SAMPLE-0002 is the VAT-bearing one,
     * so it is the only lease that needs OUTPUT_VAT mapped — taking that mapping
     * away fails exactly one lease and leaves the other untouched.
     */
    @Test
    void aLeaseThatCannotPostIsReportedAndTheOthersStillPost() throws Exception {
        UUID batchId = importTheTemplate();
        unmapOutputVat();

        BulkPostResult result = postService.post(batchId);

        assertThat(result.leasesPosted()).isEqualTo(1);
        assertThat(result.leasesFailed()).isEqualTo(1);
        assertThat(result.failures()).singleElement()
                .satisfies(f -> {
                    assertThat(f.getMessage()).contains("output VAT");
                    assertThat(f.getMessage()).contains("SAMPLE-0002");
                });
        assertThat(result.leases())
                .filteredOn(o -> "SAMPLE-0002".equals(o.externalContractRef()))
                .singleElement()
                .satisfies(o -> assertThat(o.outcome()).isEqualTo(LeaseOutcome.Outcome.FAILED));

        // The batch is POSTED because something posted; the failed lease is still a
        // DRAFT of this batch, so a later run can retry just it.
        assertThat(batches.get(batchId).getStatus()).isEqualTo(ImportBatchStatus.POSTED);
        tx.executeWithoutResult(s -> {
            assertThat(leaseOf("SAMPLE-0001").getStatus()).isEqualTo(LeaseStatus.ACTIVE);
            assertThat(leaseOf("SAMPLE-0002").getStatus()).isEqualTo(LeaseStatus.DRAFT);
        });
        assertThat(batches.leaseIds(batchId)).hasSize(2);

        // Nothing of the failed lease reached the ledger.
        UUID failed = leaseIdOf("SAMPLE-0002");
        assertThat(batchJournals(batchId)).noneMatch(e -> failed.equals(e.getLeaseId()));
    }

    /** Fix the mapping, press Post again: only the lease that failed is retried. */
    @Test
    void asecondPostRetriesOnlyTheLeasesThatFailedAndNeverDoublePostsTheRest() throws Exception {
        UUID batchId = importTheTemplate();
        unmapOutputVat();
        postService.post(batchId);
        int afterFirst = batchJournals(batchId).size();

        remapOutputVat();
        BulkPostResult second = postService.post(batchId);

        assertThat(second.leasesPosted()).isEqualTo(1);
        assertThat(second.leasesSkipped()).isEqualTo(1);
        assertThat(second.leases())
                .filteredOn(o -> "SAMPLE-0001".equals(o.externalContractRef()))
                .singleElement()
                .satisfies(o -> assertThat(o.outcome())
                        .isEqualTo(LeaseOutcome.Outcome.SKIPPED_ALREADY_POSTED));

        assertThat(batchJournals(batchId)).hasSizeGreaterThan(afterFirst);
        // Exactly one TCO for the lease that had already posted: it was not posted twice.
        UUID first = leaseIdOf("SAMPLE-0001");
        assertThat(batchJournals(batchId))
                .filteredOn(e -> e.getDocType() == JournalDocType.TCO && first.equals(e.getLeaseId()))
                .hasSize(1);
        tx.executeWithoutResult(s ->
                assertThat(leaseOf("SAMPLE-0002").getStatus()).isEqualTo(LeaseStatus.ACTIVE));
    }

    @Test
    void postingABatchThatIsAlreadyFullyPostedWritesNothingMore() throws Exception {
        UUID batchId = importTheTemplate();
        postService.post(batchId);
        int journals = batchJournals(batchId).size();

        BulkPostResult again = postService.post(batchId);

        assertThat(again.leasesPosted()).isZero();
        assertThat(again.leasesSkipped()).isEqualTo(2);
        assertThat(batchJournals(batchId)).hasSize(journals);
    }

    @Test
    void twoSimultaneousPostsOfOneBatchLeaveOneSetOfJournals() throws Exception {
        UUID batchId = importTheTemplate();

        CountDownLatch go = new CountDownLatch(1);
        AtomicReference<Throwable> firstError = new AtomicReference<>();
        AtomicReference<Throwable> secondError = new AtomicReference<>();
        Runnable attempt = () -> {
            TenantContextHolder.setTenantId(tenantId);
            fixture.authenticateAsTenantAdmin();
            try {
                go.await(10, TimeUnit.SECONDS);
                postService.post(batchId);
            } catch (Throwable t) {
                (firstError.compareAndSet(null, t) ? firstError : secondError).set(t);
            } finally {
                TenantContextHolder.clear();
                fixture.clearAuthentication();
            }
        };
        Thread a = new Thread(attempt);
        Thread b = new Thread(attempt);
        a.start();
        b.start();
        go.countDown();
        a.join(60_000);
        b.join(60_000);

        // One of them was refused with the retry message; nothing was posted twice.
        assertThat(firstError.get()).isNotNull();
        assertThat(firstError.get()).isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("try again");
        assertThat(secondError.get()).isNull();
        UUID first = leaseIdOf("SAMPLE-0001");
        assertThat(batchJournals(batchId))
                .filteredOn(e -> e.getDocType() == JournalDocType.TCO && first.equals(e.getLeaseId()))
                .hasSize(1);
    }

    // ------------------------------------------------------------------
    // refusals
    // ------------------------------------------------------------------

    @Test
    void aBatchCannotBePostedWithoutABooksStartDate() throws Exception {
        UUID batchId = importTheTemplate();
        // Straight through the repository: the guarded setter refuses a change while
        // opening balances are live, and this test is about the absent value.
        tx.executeWithoutResult(s -> {
            TenantFiscalSettings settings = fiscalRepo.findById(tenantId).orElseThrow();
            settings.setBooksStartDate(null);
            fiscalRepo.save(settings);
        });

        assertThatThrownBy(() -> postService.post(batchId))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("books start date");
    }

    private void unmapOutputVat() {
        tx.executeWithoutResult(s -> defaultMappings.findAll().stream()
                .filter(m -> m.getRole() == AccountRole.OUTPUT_VAT)
                .forEach(defaultMappings::delete));
    }

    private void remapOutputVat() {
        propertyAccounts.setTenantDefault(AccountRole.OUTPUT_VAT,
                accountService.getAccountByCode("B-01-03-001").getId());
    }

    /** The register after a clean run: nothing left DRAFT, and the replay's own dates on the rows. */
    @Test
    void theRegisterCarriesWhatTheSpreadsheetSaidHappenedToEachInstrument() throws Exception {
        UUID batchId = importTheTemplate();
        postService.post(batchId);

        UUID first = leaseIdOf("SAMPLE-0001");
        tx.executeWithoutResult(s -> {
            List<Cheque> rows = chequeRepo.findByLease_IdOrderBySeqNoAsc(first);
            assertThat(rows).hasSize(2);
            Cheque cleared = rows.stream().filter(c -> "100001".equals(c.getChequeNumber())).findFirst().orElseThrow();
            assertThat(cleared.getStatus()).isEqualTo(ChequeStatus.CLEARED);
            assertThat(cleared.getDepositedAt()).isEqualTo(LocalDate.of(2026, 9, 25));
            assertThat(cleared.getClearedAt()).isEqualTo(LocalDate.of(2026, 9, 25));
            assertThat(cleared.getCrtJournalId()).isNotNull();
            Cheque outstanding = rows.stream().filter(c -> "100002".equals(c.getChequeNumber())).findFirst().orElseThrow();
            assertThat(outstanding.getStatus()).isEqualTo(ChequeStatus.REGISTERED);
            assertThat(outstanding.getPdrJournalId()).isNotNull();
            // The replay's instruction is kept, so the batch can be re-posted to the
            // same days after a reverse.
            assertThat(cleared.getImportedStatus()).isEqualTo(ChequeStatus.CLEARED);
            assertThat(cleared.getImportedClearedOn()).isEqualTo(LocalDate.of(2026, 9, 25));
        });
    }

    /** Nobody is told anything about a year of history the landlord is merely copying over. */
    @Test
    void aCleanRunTellsNoRenterAnything() throws Exception {
        UUID batchId = importTheTemplate();
        postService.post(batchId);

        assertThat(emails.events).isEmpty();
        tx.executeWithoutResult(s -> assertThat(notifications.findAll()).isEmpty());
    }

    // ------------------------------------------------------------------
    // the argument this whole class rests on
    // ------------------------------------------------------------------

    /**
     * The positive control for the class Javadoc (review M4).
     *
     * <p>Every test here proves something about journals posted into a locked period,
     * and the whole exemption argument rests on {@code books_locked_through =
     * 2026-09-30} really being in force in <em>this</em> fixture. If
     * {@code fiscal.lockThrough} silently stopped working, every other test would
     * still pass and would be proving nothing at all. So: the same date, the same
     * organisation, one journal that carries no batch id — refused.</p>
     */
    @Test
    void aJournalWithNoBatchIdStillCannotBePostedIntoThisFixturesLockedPeriod() {
        assertThatThrownBy(() -> posting.post(new PostingRequest(
                JournalDocType.JV, LocalDate.of(2026, 9, 11), "a manual entry, no batch",
                PostingRequest.Dimensions.none(), JournalSourceType.MANUAL, UUID.randomUUID(), null,
                List.of(PostingRequest.dr(accountService.getAccountByCode("A-02-01").getId(), new BigDecimal("10")),
                        PostingRequest.cr(accountService.getAccountByCode("B-01-01").getId(), new BigDecimal("10"))))))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("locked through 2026-09-30");
    }

    /**
     * A contract whose cheque replay fails <em>after</em> its TCO and PDRs are
     * written leaves no journals at all (review M5).
     *
     * <p>Every other isolation test in this class fails at validate time, before the
     * TCO exists, so none of them exercises the guarantee
     * {@code ContractImportLeasePoster}'s Javadoc is actually about: the cheque
     * transitions join the contract's own transaction, so a half-replayed contract
     * cannot commit. Deactivating the bank leaf after the import is the cheapest way
     * to break a clearance and nothing else — the TCO does not touch it, the PDR
     * does not touch it, and the posting validation does not look at a cheque's own
     * debit account.</p>
     */
    @Test
    void aContractWhoseChequeReplayFailsLeavesNoJournalsAtAll() throws Exception {
        UUID batchId = importTheTemplate();
        tx.executeWithoutResult(s -> {
            var bank = accountService.getAllAccounts().stream()
                    .filter(a -> "Sample Bank - ST1".equals(a.getName())).findFirst().orElseThrow();
            bank.setActive(false);
            accountRepo.save(bank);
        });

        BulkPostResult result = postService.post(batchId);

        // SAMPLE-0001 is the one with a CLEARED cheque; SAMPLE-0002's single row stays
        // REGISTERED and never goes near a bank.
        assertThat(result.leasesFailed()).isEqualTo(1);
        assertThat(result.leases())
                .filteredOn(o -> "SAMPLE-0001".equals(o.externalContractRef()))
                .singleElement()
                .satisfies(o -> assertThat(o.outcome()).isEqualTo(LeaseOutcome.Outcome.FAILED));
        assertThat(result.leasesPosted()).isEqualTo(1);

        UUID failed = leaseIdOf("SAMPLE-0001");
        // Not one journal of it survived: no TCO, no PDR, not a single orphan.
        assertThat(batchJournals(batchId)).noneMatch(e -> failed.equals(e.getLeaseId()));
        tx.executeWithoutResult(s -> {
            assertThat(leaseRepo.findById(failed).orElseThrow().getStatus()).isEqualTo(LeaseStatus.DRAFT);
            assertThat(chequeRepo.findByLease_IdOrderBySeqNoAsc(failed))
                    .allSatisfy(c -> {
                        assertThat(c.getStatus()).isEqualTo(ChequeStatus.DRAFT);
                        assertThat(c.getPdrJournalId()).isNull();
                    });
        });
    }

    /**
     * A run that dies after the first contract has committed leaves those journals in
     * a batch row that exists (review I3).
     *
     * <p>The contracts commit one at a time in transactions of their own while the
     * run's outer transaction — the one holding the batch lock — stays open for the
     * whole run. Anything that rolls that outer transaction back afterwards used to be
     * survivable only because the batch row was already there; on the re-post path it
     * was created in that same outer transaction, so a rollback would have left
     * committed journals carrying a batch id no row had, invisible to "Reverse batch"
     * forever. The progress callback is the failure injector, because it is the one
     * place a test can stand inside the run.</p>
     */
    @Test
    void aRunThatFailsAfterTheFirstContractLeavesItsJournalsInABatchThatExists() throws Exception {
        UUID batchId = importTheTemplate();

        assertThatThrownBy(() -> postService.post(batchId, progress -> {
            if (progress.processed() == 1) throw new IllegalStateException("the connection went away");
        })).isInstanceOf(IllegalStateException.class);

        // The batch row survived the rollback — it was committed before the run began.
        assertThat(batches.get(batchId)).isNotNull();
        List<JournalEntry> written = batchJournals(batchId);
        assertThat(written).isNotEmpty()
                .allSatisfy(e -> assertThat(e.getImportBatchId()).isEqualTo(batchId));
        // markPosted never ran, so the batch is still DRAFT — and pressing Post again
        // is exactly the recovery: the committed contract is skipped, the rest posts.
        assertThat(batches.get(batchId).getStatus()).isEqualTo(ImportBatchStatus.DRAFT);

        BulkPostResult again = postService.post(batchId);
        assertThat(again.leasesSkipped()).isEqualTo(1);
        assertThat(again.leasesPosted()).isEqualTo(1);
        assertThat(again.status()).isEqualTo(ImportBatchStatus.POSTED);
        // And the whole thing is reversible, which is what "not stranded" means.
        batches.reverse(batchId, "starting again");
        assertThat(batches.get(batchId).getStatus()).isEqualTo(ImportBatchStatus.REVERSED);
    }
}
