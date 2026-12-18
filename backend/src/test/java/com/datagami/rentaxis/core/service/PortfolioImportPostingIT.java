package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.PortfolioImportJobDetailsDTO;
import com.datagami.rentaxis.api.dto.ledger.RoleMappingDTO;
import com.datagami.rentaxis.api.dto.ledger.TrialBalanceRowDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.service.ledger.LedgerQueryService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.ImportJob;
import com.datagami.rentaxis.domain.entity.JournalEntry;
import com.datagami.rentaxis.domain.entity.LandlordOrg;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.LeaseLine;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.enums.AccountRole;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import com.datagami.rentaxis.domain.entity.enums.JournalDocType;
import com.datagami.rentaxis.domain.entity.enums.JournalSourceType;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.entity.enums.UnitStatus;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import com.datagami.rentaxis.domain.repository.ImportJobRepository;
import com.datagami.rentaxis.domain.repository.JournalEntryRepository;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.LeaseLineRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.PropertyRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Gap #83, end to end: a portfolio workbook imported through the real async door
 * puts its ACTIVE rows <em>on the books</em> — and, after the PR #344 review, only
 * the ones it can post truthfully (C1), with exact sheet totals (I3), VAT on rent
 * (I1), the rent taken from the cheques (I2) and only generated rows unnumbered (I5).
 *
 * <p>The workbook is the Al Waha Towers file from the live walk (clean variant):
 * one property, six units, four renters, three ACTIVE leases — 101 and 201 with a
 * Cheques sheet that states only the rent instalments, 301 with no sheet and a
 * MonthlyRent of 8,166.67 — and a DRAFT lease with a booking cheque. Since
 * changeset 210 (client ruling 9 Dec 2026) 301 is not posted: with no Cheques-sheet
 * rows its grid is generated without cheque, routing or account numbers, so it
 * lands as a DRAFT with a warning naming what to enter. Before the
 * fix the three ACTIVE leases arrived ACTIVE with no TCO, DRAFT cheques covering
 * rent only, and a property with no ledger accounts.</p>
 */
@SpringBootTest
class PortfolioImportPostingIT extends AbstractPostgresIT {

    @Autowired PortfolioImportService importService;
    @Autowired ImportJobRepository importJobs;
    @Autowired LandlordOrgRepository orgs;
    @Autowired AccountService accounts;
    @Autowired PropertyAccountService propertyAccounts;
    @Autowired PropertyRepository properties;
    @Autowired LeaseRepository leases;
    @Autowired LeaseLineRepository leaseLines;
    @Autowired ChequeRepository cheques;
    @Autowired JournalEntryRepository journals;
    @Autowired UnitRepository units;
    @Autowired LedgerQueryService ledger;
    @Autowired LeasePostingService leasePosting;
    @Autowired TransactionTemplate tx;

    private UUID tenantId;
    private Authentication admin;

    @BeforeEach
    void setUp() {
        LandlordOrg org = new LandlordOrg();
        org.setName("IT-AlWaha-" + UUID.randomUUID());
        // A VAT-bearing contract needs the landlord's TRN to post (spec 2026-09-24 §1).
        org.setTrn(com.datagami.rentaxis.testsupport.LeaseTestFixtures.FIXTURE_TRN);
        tenantId = orgs.save(org).getId();
        TenantContextHolder.setTenantId(tenantId);
        admin = new UsernamePasswordAuthenticationToken(UUID.randomUUID().toString(), null,
                List.of(new SimpleGrantedAuthority("ROLE_TENANT_ADMIN")));
        SecurityContextHolder.getContext().setAuthentication(admin);
        // The chart and the per-property template a fresh organisation gets.
        accounts.seedDefaultAccounts();
        propertyAccounts.seedDefaultTemplateAndDefaults();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContextHolder.clear();
    }

    /** Today on the app clock — the day the running-tenancy rule (review C1) measures against. */
    private static LocalDate today() {
        return LocalDate.now(ZoneId.of("Asia/Dubai"));
    }

    /** The first day of next month: tenancies that start after today, so no cheque is in the past. */
    private static LocalDate nextMonth() {
        return today().plusMonths(1).withDayOfMonth(1);
    }

    @Test
    void activeRowsArePostedWithGridsCoveringEveryLine_andTheBooksBalance() throws Exception {
        ImportJob job = runImport(alWahaWorkbook(nextMonth()));
        assertThat(job.getStatus()).as(job.getErrors()).isEqualTo("COMPLETED");
        PortfolioImportJobDetailsDTO details = new ObjectMapper()
                .readValue(job.getErrors(), PortfolioImportJobDetailsDTO.class);
        // 201 posts. 101's generated deposit cheque has no MICR numbers, so it is a draft
        // (the next test); 301 has no Cheques-sheet rows, so it is a draft too.
        assertThat(details.getLeasesPosted()).as(job.getErrors()).isEqualTo(1);
        // Every generated PDC lacks the MICR pair, so none goes on the books unnumbered.
        assertThat(details.getChequesWithoutNumber()).isNull();
        assertThat(details.getWarnings()).filteredOn(w -> "Cheques".equals(w.getSheet())).isEmpty();
        assertThat(details.getWarnings()).filteredOn(w -> "Leases".equals(w.getSheet()) && w.getRow() == 4).singleElement()
                .satisfies(w -> {
                    assertThat(w.getMessage()).isEqualTo("Cheques sheet has no rows for this contract; it was created"
                            + " as a draft. Enter cheque number, routing number and account number on the contract,"
                            + " then post.");
                });
        assertThat(details.getWarnings()).hasSize(3);
        assertThat(details.getWarnings()).filteredOn(w -> w.getRow() == 2 && "Status".equals(w.getField())).singleElement()
                .satisfies(w -> assertThat(w.getMessage()).startsWith("Imported as draft: "));
        // Client report, 15 Dec 2026: the dry run says so before Approve.
        assertThat(details.getWarnings()).filteredOn(w -> w.getRow() == 2 && "Cheques".equals(w.getField())).singleElement()
                .satisfies(w -> assertThat(w.getMessage()).isEqualTo("The Cheques rows for unit 101 /"
                        + " khalid@alwaha-sim.invalid (Leases row 2) do not include the security deposit (3,800.00) or the"
                        + " admin fee (1,000.00), so a cheque row is added for each without a cheque number, routing or"
                        + " account number, and the contract is imported as a draft until they are entered on it. If it"
                        + " was paid in cash or by transfer, set DepositPaymentMethod."));

        tx.executeWithoutResult(s -> {
            Property property = properties.findByTenantIdAndNameEnIn(tenantId, List.of("Al Waha Towers"))
                    .getFirst();
            // The property's own leaves, as Add Property makes them.
            Set<AccountRole> own = propertyAccounts.getMappings(property.getId()).stream()
                    .filter(m -> !m.inherited() && m.accountId() != null)
                    .map(RoleMappingDTO::role)
                    .collect(Collectors.toSet());
            assertThat(own).containsAll(EnumSet.of(AccountRole.RENT_RECEIVABLE, AccountRole.PDC_RECEIVABLE,
                    AccountRole.RENTAL_INCOME, AccountRole.SECURITY_DEPOSIT, AccountRole.ADMIN_FEE,
                    AccountRole.BANK));

            Map<String, Lease> byUnit = leasesByUnit();

            for (String unit : List.of("201")) {
                Lease lease = byUnit.get(unit);
                assertThat(lease.getStatus()).as(unit).isEqualTo(LeaseStatus.ACTIVE);
                assertThat(lease.getPostedAt()).as(unit + " postedAt").isNotNull();
                assertThat(lease.getContractDate()).as(unit + " is posted on its agreement date")
                        .isEqualTo(lease.getAgreementDate());
                List<JournalEntry> entries = journals.findBySourceTypeAndSourceIdOrderByEntryDateAscCreatedAtAsc(
                        JournalSourceType.LEASE, lease.getId());
                assertThat(entries).extracting(JournalEntry::getDocType).as(unit).contains(JournalDocType.TCO);
                assertThat(entries).filteredOn(e -> e.getDocType() == JournalDocType.TCO)
                        .singleElement().satisfies(e -> assertThat(e.getId()).isEqualTo(lease.getPostingJournalId()));

                List<Cheque> grid = cheques.findByLease_IdOrderBySeqNoAsc(lease.getId());
                // The rent cheques; the deposit and fee are cash (changeset 210, above).
                assertThat(grid).as(unit).filteredOn(c -> c.getMode() == com.datagami.rentaxis.domain.entity.enums.ChequeMode.PDC)
                        .hasSize(2).allSatisfy(c -> {
                    assertThat(c.getStatus()).isEqualTo(ChequeStatus.REGISTERED);
                    assertThat(c.getPdrJournalId()).isNotNull();
                });
                // Residential and VAT-free, so the contract value is Σ net.
                BigDecimal contract = leaseLines.findByLease_IdOrderBySeqNoAsc(lease.getId()).stream()
                        .map(LeaseLine::getNetAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
                BigDecimal chequeTotal = grid.stream().map(Cheque::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
                assertThat(chequeTotal).as(unit + " cheques = contract").isEqualByComparingTo(contract);
                assertThat(units.findById(lease.getUnit().getId()).orElseThrow().getStatus())
                        .isEqualTo(UnitStatus.OCCUPIED);
            }

            // 101 (a draft): the sheet's four rent cheques keep their numbers; the deposit
            // and the admin fee are rows of their own, dated the contract date (today —
            // not before it, so the running-tenancy rule lets them through) and
            // unnumbered — 38,000 + 3,800 + 1,000.
            List<Cheque> g101 = cheques.findByLease_IdOrderBySeqNoAsc(byUnit.get("101").getId());
            assertThat(g101).extracting(Cheque::getChequeNumber)
                    .containsExactly("AW-CHQ-1001", "AW-CHQ-1002", "AW-CHQ-1003", "AW-CHQ-1004", null, null);
            assertThat(g101.get(4).getChequeDate()).isEqualTo(today());
            assertThat(g101.stream().map(Cheque::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add))
                    .isEqualByComparingTo("42800");

            // 301: MonthlyRent 8,166.67 with no Cheques sheet is 98,000.00 of rent, not 98,000.04.
            Lease l301 = byUnit.get("301");
            assertThat(rentLine(l301).getNetAmount()).isEqualByComparingTo("98000.00");
            assertThat(l301.getRentAmount()).isEqualByComparingTo("98000.00");
            // Changeset 210: its generated grid has no cheque, routing or account numbers, so
            // nothing of it is on the books; staff fill the grid and the post asks for them.
            assertThat(l301.getStatus()).isEqualTo(LeaseStatus.DRAFT);
            assertThat(l301.getPostedAt()).isNull();
            assertThat(journals.findBySourceTypeAndSourceIdOrderByEntryDateAscCreatedAtAsc(
                    JournalSourceType.LEASE, l301.getId())).isEmpty();
            List<Cheque> g301 = cheques.findByLease_IdOrderBySeqNoAsc(l301.getId());
            assertThat(g301).isNotEmpty().allSatisfy(c -> {
                assertThat(c.getStatus()).isEqualTo(ChequeStatus.DRAFT);
                assertThat(c.getPdrJournalId()).isNull();
                assertThat(c.getChequeNumber()).isNull();
                assertThat(c.getRoutingNumber()).isNull();
                assertThat(c.getDraweeAccountNo()).isNull();
            });
            assertThat(g301.stream().map(Cheque::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add))
                    .as("the generated grid still covers the contract").isEqualByComparingTo("108800.00");
            assertThat(units.findById(l301.getUnit().getId()).orElseThrow().getStatus()).isEqualTo(UnitStatus.VACANT);

            // 102 stays DRAFT, with the booking cheque inside a grid that still adds up.
            Lease l102 = byUnit.get("102");
            assertThat(l102.getStatus()).isEqualTo(LeaseStatus.DRAFT);
            assertThat(l102.getPostedAt()).isNull();
            List<Cheque> g102 = cheques.findByLease_IdOrderBySeqNoAsc(l102.getId());
            assertThat(g102).extracting(Cheque::getChequeNumber).contains("BD-AW-01");
            assertThat(g102.stream().map(Cheque::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add))
                    .isEqualByComparingTo("58200");
            assertThat(units.findById(l102.getUnit().getId()).orElseThrow().getStatus())
                    .isEqualTo(UnitStatus.VACANT);

            assertTrialBalanceBalances();
        });
    }

    /**
     * Review of #526 (9 Dec 2026 ruling: MICR is mandatory on every PDC): 101 has
     * Cheques-sheet rows, and the import generates its deposit and admin-fee rows as
     * cheques (DepositPaymentMethod CHEQUE) with no routing or account numbers. The
     * post refuses it, and the import keeps it as a draft that names what is missing.
     * The rest of the workbook still imports.
     */
    @Test
    void aChequesSheetLeaseWithAGeneratedDepositCheque_landsDraftNamingTheMissingNumbers() throws Exception {
        ImportJob job = runImport(alWahaWorkbook(nextMonth()));
        assertThat(job.getStatus()).as(job.getErrors()).isEqualTo("COMPLETED");
        PortfolioImportJobDetailsDTO details = new ObjectMapper()
                .readValue(job.getErrors(), PortfolioImportJobDetailsDTO.class);
        assertThat(details.getWarnings()).filteredOn(w -> "Leases".equals(w.getSheet()) && w.getRow() == 2
                        && "Status".equals(w.getField()))
                .singleElement().satisfies(w -> assertThat(w.getMessage())
                        .startsWith("Imported as draft: ")
                        .contains("has no routing number").contains("has no account number")
                        .contains("MICR line"));
        tx.executeWithoutResult(s -> {
            Lease l101 = leasesByUnit().get("101");
            assertThat(l101.getStatus()).isEqualTo(LeaseStatus.DRAFT);
            assertThat(l101.getPostedAt()).isNull();
            assertThat(journals.findBySourceTypeAndSourceIdOrderByEntryDateAscCreatedAtAsc(
                    JournalSourceType.LEASE, l101.getId())).isEmpty();
            List<Cheque> grid = cheques.findByLease_IdOrderBySeqNoAsc(l101.getId());
            assertThat(grid).allSatisfy(c -> assertThat(c.getStatus()).isEqualTo(ChequeStatus.DRAFT));
            // The sheet's rows carry their pair; the generated deposit and fee cheques do not.
            assertThat(grid).filteredOn(c -> c.getChequeNumber() != null)
                    .hasSize(4).allSatisfy(c -> assertThat(c.getRoutingNumber()).isNotNull());
            assertThat(grid).filteredOn(c -> c.getChequeNumber() == null).hasSize(2)
                    .allSatisfy(c -> {
                        assertThat(c.getMode()).isEqualTo(com.datagami.rentaxis.domain.entity.enums.ChequeMode.PDC);
                        assertThat(c.getRoutingNumber()).isNull();
                    });
            assertThat(units.findById(l101.getUnit().getId()).orElseThrow().getStatus()).isEqualTo(UnitStatus.VACANT);
            assertThat(leasesByUnit().get("201").getStatus()).isEqualTo(LeaseStatus.ACTIVE);
        });
    }

    @Autowired com.datagami.rentaxis.domain.repository.LeaseInteractionRepository leaseNotes;

    /**
     * Kunal's ruling, 15 Dec 2026 (review C1 had these left as drafts): a tenancy already
     * running when it is imported posts. Owner, 18 Dec 2026: its Cheques rows dated before
     * today with no Status are taken as DEPOSITED on their dates into the property's bank,
     * quietly, with no batch id — not cleared: bank reconciliation clears them against the
     * statement — and the rest stay post-dated cheques. Its cash deposit, dated the
     * contract date, is received that day. The dry run and the result say how many were
     * taken as deposited, and the contract carries a note staff can clear once checked.
     */
    @Test
    void aRunningTenancy_postsWithItsPastDatedChequesTakenAsDeposited_notCleared() throws Exception {
        Workbook wb = alWahaWorkbook(nextMonth());
        LocalDate started = today().minusMonths(7).withDayOfMonth(1);
        int row = runningLease(wb, "A5", started, "CASH");
        ImportJob job = runImport(wb);
        assertThat(job.getStatus()).as(job.getErrors()).isEqualTo("COMPLETED");
        PortfolioImportJobDetailsDTO details = new ObjectMapper()
                .readValue(job.getErrors(), PortfolioImportJobDetailsDTO.class);
        // 201 as ever, and A5.
        assertThat(details.getLeasesPosted()).as(job.getErrors()).isEqualTo(2);
        assertThat(details.getWarnings()).filteredOn(w -> "Leases".equals(w.getSheet()) && Integer.valueOf(row).equals(w.getRow())
                        && w.getMessage().contains("past-dated"))
                .singleElement().satisfies(w -> assertThat(w.getMessage())
                        .isEqualTo(PortfolioImportPersistService.pastDatedNote(3)));
        UUID deposited = tx.execute(s -> {
            Lease a5 = leasesByUnit().get("A5");
            assertThat(a5.getStatus()).isEqualTo(LeaseStatus.ACTIVE);
            UUID bank = bankLeafOf(a5);
            List<Cheque> grid = cheques.findByLease_IdOrderBySeqNoAsc(a5.getId());
            List<Cheque> pdcs = grid.stream()
                    .filter(c -> c.getMode() == com.datagami.rentaxis.domain.entity.enums.ChequeMode.PDC).toList();
            assertThat(pdcs).hasSize(4);
            for (Cheque c : pdcs) {
                // Every PDC is on the books by its PDR, whatever the bank did.
                assertThat(c.getPdrJournalId()).as(c.getChequeNumber()).isNotNull();
                if (c.getChequeDate().isBefore(today())) {
                    assertThat(c.getStatus()).as(c.getChequeNumber()).isEqualTo(ChequeStatus.DEPOSITED);
                    assertThat(c.getDepositedAt()).isEqualTo(c.getChequeDate());
                    assertThat(c.getClearedAt()).as("not cleared: bank reconciliation clears it").isNull();
                    assertThat(c.getCrtJournalId()).isNull();
                    assertThat(c.getDebitAccount()).as("deposited into the property's bank").isNotNull();
                    assertThat(c.getDebitAccount().getId()).isEqualTo(bank);
                } else {
                    assertThat(c.getStatus()).as(c.getChequeNumber()).isEqualTo(ChequeStatus.REGISTERED);
                    assertThat(c.getDepositedAt()).isNull();
                    assertThat(c.getCrtJournalId()).isNull();
                }
            }
            assertThat(pdcs).filteredOn(c -> c.getStatus() == ChequeStatus.DEPOSITED).hasSize(3);
            // A deposit posts nothing (spec §7.2): the PDRs and the TCO are the lease's journals,
            // and no receipt (CRT) is written for any rent cheque.
            assertThat(journals.findAll().stream().filter(j -> tenantId.equals(j.getTenantId())
                    && j.getDocType() == JournalDocType.CRT
                    && pdcs.stream().anyMatch(c -> c.getId().equals(j.getSourceId())))).isEmpty();
            // The cash deposit, dated the contract date, was received that day.
            assertThat(grid).filteredOn(c -> c.getRowKind() == com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.DEPOSIT)
                    .singleElement().satisfies(c -> {
                        assertThat(c.getMode()).isEqualTo(com.datagami.rentaxis.domain.entity.enums.ChequeMode.CASH);
                        assertThat(c.getStatus()).isEqualTo(ChequeStatus.CLEARED);
                        assertThat(c.getClearedAt()).isEqualTo(a5.getContractDate());
                    });
            assertThat(notesOn(a5)).containsExactly(
                    com.datagami.rentaxis.core.service.cutover.ContractImportLeasePoster.takenAsDepositedNote(3));
            assertTrialBalanceBalances();
            return pdcs.get(0).getId();
        });
        // Bank reconciliation's clearing is the ordinary one: a CRT into the bank it was deposited in.
        tx.executeWithoutResult(s -> {
            Cheque c = cheques.findById(deposited).orElseThrow();
            chequeService.clear(deposited, com.datagami.rentaxis.api.dto.cheque.ChequeActionRequest.on(c.getChequeDate()));
        });
        tx.executeWithoutResult(s -> {
            Cheque c = cheques.findById(deposited).orElseThrow();
            assertThat(c.getStatus()).isEqualTo(ChequeStatus.CLEARED);
            JournalEntry crt = journals.findById(c.getCrtJournalId()).orElseThrow();
            assertThat(crt.getLines()).anySatisfy(l -> {
                assertThat(l.getAccount().getId()).isEqualTo(c.getDebitAccount().getId());
                assertThat(l.getDebit()).isEqualByComparingTo(c.getAmount());
            });
            assertTrialBalanceBalances();
        });
    }

    @Autowired com.datagami.rentaxis.core.service.cheque.ChequeService chequeService;

    /** The bank leaf a receipt of this lease's property lands in (the settlement target). */
    private UUID bankLeafOf(Lease lease) {
        Cheque any = cheques.findByLease_IdOrderBySeqNoAsc(lease.getId()).getFirst();
        return chequeService.settlementTarget(any.getId()).target().id();
    }

    /**
     * Owner, 18 Dec 2026: an explicit Status still wins — a CLEARED row is deposited and
     * cleared on its date (a CRT), the blank past-dated rows beside it are only deposited.
     */
    @Test
    void anExplicitClearedRowStaysCleared_besideStatusLessRowsTakenAsDeposited() throws Exception {
        Workbook wb = alWahaWorkbook(nextMonth());
        LocalDate started = today().minusMonths(7).withDayOfMonth(1);
        runningLease(wb, "A9", started, "CASH", "CLEARED", "", "");
        ImportJob job = runImport(wb);
        assertThat(job.getStatus()).as(job.getErrors()).isEqualTo("COMPLETED");
        assertThat(job.getErrors()).contains(PortfolioImportPersistService.pastDatedNote(2));
        tx.executeWithoutResult(s -> {
            Lease a9 = leasesByUnit().get("A9");
            assertThat(a9.getStatus()).as(job.getErrors()).isEqualTo(LeaseStatus.ACTIVE);
            List<Cheque> pdcs = cheques.findByLease_IdOrderBySeqNoAsc(a9.getId()).stream()
                    .filter(c -> c.getMode() == com.datagami.rentaxis.domain.entity.enums.ChequeMode.PDC).toList();
            assertThat(pdcs).extracting(Cheque::getStatus).containsExactly(ChequeStatus.CLEARED,
                    ChequeStatus.DEPOSITED, ChequeStatus.DEPOSITED, ChequeStatus.REGISTERED);
            Cheque cleared = pdcs.get(0);
            assertThat(cleared.getClearedAt()).isEqualTo(cleared.getChequeDate());
            JournalEntry crt = journals.findById(cleared.getCrtJournalId()).orElseThrow();
            assertThat(crt.getEntryDate()).isEqualTo(cleared.getChequeDate());
            assertThat(crt.getImportBatchId()).as("a portfolio import is not a cut-over batch").isNull();
            assertThat(pdcs.subList(1, 3)).allSatisfy(c -> {
                assertThat(c.getDepositedAt()).isEqualTo(c.getChequeDate());
                assertThat(c.getCrtJournalId()).isNull();
            });
            assertThat(notesOn(a9)).containsExactly(
                    com.datagami.rentaxis.core.service.cutover.ContractImportLeasePoster.takenAsDepositedNote(2));
            assertTrialBalanceBalances();
        });
    }

    /**
     * The Cheques sheet's Status column says what the bank did; a row without one is
     * taken by its date (deposited, owner 18 Dec 2026). Only the rows taken by date are
     * counted and noted.
     */
    @Test
    void aStatusColumnSaysWhatTheBankDid() throws Exception {
        Workbook wb = alWahaWorkbook(nextMonth());
        LocalDate started = today().minusMonths(7).withDayOfMonth(1);
        int row = runningLease(wb, "A6", started, "CASH", "BOUNCED", "IN_HAND", "", "DEPOSITED");
        ImportJob job = runImport(wb);
        assertThat(job.getStatus()).as(job.getErrors()).isEqualTo("COMPLETED");
        assertThat(job.getErrors()).contains(PortfolioImportPersistService.pastDatedNote(1));
        tx.executeWithoutResult(s -> {
            Lease a6 = leasesByUnit().get("A6");
            assertThat(a6.getStatus()).as(job.getErrors()).isEqualTo(LeaseStatus.ACTIVE);
            List<Cheque> pdcs = cheques.findByLease_IdOrderBySeqNoAsc(a6.getId()).stream()
                    .filter(c -> c.getMode() == com.datagami.rentaxis.domain.entity.enums.ChequeMode.PDC).toList();
            assertThat(pdcs).extracting(Cheque::getStatus).containsExactly(ChequeStatus.BOUNCED,
                    ChequeStatus.REGISTERED, ChequeStatus.DEPOSITED, ChequeStatus.DEPOSITED);
            assertThat(pdcs.get(2).getDepositedAt()).isEqualTo(pdcs.get(2).getChequeDate());
            assertThat(pdcs.get(0).getBouncedAt()).isEqualTo(pdcs.get(0).getChequeDate());
            // Dated after today: banked early, today.
            assertThat(pdcs.get(3).getDepositedAt()).isEqualTo(today());
            assertThat(notesOn(a6)).containsExactly(
                    com.datagami.rentaxis.core.service.cutover.ContractImportLeasePoster.takenAsDepositedNote(1));
            assertTrialBalanceBalances();
        });
        assertThat(row).isPositive();
    }

    /**
     * Kunal's ruling, 15 Dec 2026: the client's contracts whose Cheques rows pay the rent
     * and the admin fee, with a deposit in neither the sheet nor DepositPaymentMethod.
     * The deposit was a generated cheque with no number, so the contract was a draft; it
     * is taken as received in cash now, and flagged in the dry run, the result and on
     * the contract, its receipt narrated "assumed cash (import)".
     */
    @Test
    void aDepositNoRowPaysAndNoMethodNames_isTakenAsCashAndFlagged() throws Exception {
        Workbook wb = alWahaWorkbook(nextMonth());
        LocalDate started = today().minusMonths(7).withDayOfMonth(1);
        int row = runningLease(wb, "A7", started, "");
        ImportJob job = runImport(wb);
        assertThat(job.getStatus()).as(job.getErrors()).isEqualTo("COMPLETED");
        PortfolioImportJobDetailsDTO details = new ObjectMapper()
                .readValue(job.getErrors(), PortfolioImportJobDetailsDTO.class);
        assertThat(details.getWarnings()).filteredOn(w -> "Leases".equals(w.getSheet())
                        && Integer.valueOf(row).equals(w.getRow()))
                .anySatisfy(w -> assertThat(w.getMessage())
                        .startsWith(PortfolioImportPersistService.DEPOSIT_ASSUMED_CASH_NOTE + ":"))
                .noneSatisfy(w -> assertThat(w.getMessage()).contains("do not include the security deposit"));
        tx.executeWithoutResult(s -> {
            Lease a7 = leasesByUnit().get("A7");
            assertThat(a7.getStatus()).as(job.getErrors()).isEqualTo(LeaseStatus.ACTIVE);
            Cheque deposit = cheques.findByLease_IdOrderBySeqNoAsc(a7.getId()).stream()
                    .filter(c -> c.getRowKind() == com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.DEPOSIT)
                    .findFirst().orElseThrow();
            assertThat(deposit.getMode()).isEqualTo(com.datagami.rentaxis.domain.entity.enums.ChequeMode.CASH);
            assertThat(deposit.getAmount()).isEqualByComparingTo("5000");
            assertThat(deposit.getStatus()).isEqualTo(ChequeStatus.CLEARED);
            assertThat(deposit.getNarration()).endsWith("assumed cash (import)");
            assertThat(journals.findById(deposit.getCrtJournalId()).orElseThrow().getNarration())
                    .contains("assumed cash (import)");
            assertThat(notesOn(a7)).contains(PortfolioImportPersistService.DEPOSIT_ASSUMED_CASH_NOTE,
                    com.datagami.rentaxis.core.service.cutover.ContractImportLeasePoster.takenAsDepositedNote(3));
            assertTrialBalanceBalances();
        });
    }

    /** The staff notes on a contract's Activity tab. */
    private List<String> notesOn(Lease lease) {
        return leaseNotes.findActiveByLeaseId(lease.getId(), org.springframework.data.domain.Pageable.unpaged())
                .stream().map(com.datagami.rentaxis.domain.entity.LeaseInteraction::getSummary).toList();
    }

    /**
     * A Tower A tenancy that started on {@code started}, signed ten days before: rent
     * 60,000 in four quarterly cheques of 15,000, a 5,000 deposit paid
     * {@code depositMethod} (blank: not said). {@code statuses}: the Cheques rows'
     * Status, in order. Returns the contract's Leases row number.
     */
    private static int runningLease(Workbook wb, String unit, LocalDate started, String depositMethod,
                                    String... statuses) {
        Sheet props = wb.getSheet("Properties");
        boolean hasTower = false;
        for (int r = 1; r <= props.getLastRowNum(); r++) {
            if ("Tower A".equals(props.getRow(r).getCell(0).getStringCellValue())) hasTower = true;
        }
        if (!hasTower) addRow(props, "Tower A", "", "DUBAI", "Test Street", "RESIDENTIAL", "");
        String email = "test-" + unit.toLowerCase() + "@example.com";
        addRow(wb.getSheet("Units"), "Tower A", "", unit, "BHK1", "760", "60000");
        addRow(wb.getSheet("Renters"), "Test Tenant " + unit, "", email, "+97150123" + (5100 + unit.charAt(1)));
        Sheet leaseSheet = wb.getSheet("Leases");
        addRow(leaseSheet, "Tower A", "", unit, email, started.toString(),
                started.plusYears(1).minusDays(1).toString(), "60000", "5000", "4", "CHEQUE", "", "", "", "",
                "", "", "", "", depositMethod, started.minusDays(10).toString(), "ACTIVE", "", "", "", "");
        int leaseRow = leaseSheet.getLastRowNum() + 1;
        Sheet chq = wb.getSheet("Cheques");
        chq.getRow(0).createCell(12).setCellValue("Status");
        for (int n = 1; n <= 4; n++) {
            LocalDate d = started.plusMonths(3L * (n - 1));
            addRow(chq, "Tower A", unit, email, String.valueOf(n), d.toString(), d.toString(),
                    "TA-" + unit + "-" + n, "FAB", "15000", "CHEQUE", "302620122", "0101234567001",
                    statuses.length >= n ? statuses[n - 1] : "");
        }
        return leaseRow;
    }

    @Autowired com.datagami.rentaxis.domain.repository.TenantFiscalSettingsRepository fiscalSettings;

    /**
     * Owner, 18 Dec 2026: a portfolio import's deposit (a past cheque taken by date, or a
     * re-upload moving one on) keeps the deposit floor and the period lock. Unlike a
     * cut-over batch replay, it is not exempt from either.
     */
    @Test
    void aPortfolioImportDeposit_keepsTheDepositFloorAndThePeriodLock() throws Exception {
        Workbook wb = alWahaWorkbook(nextMonth());
        LocalDate started = today().minusMonths(7).withDayOfMonth(1);
        runningLease(wb, "B2", started, "CASH", "IN_HAND", "IN_HAND", "IN_HAND", "IN_HAND");
        ImportJob job = runImport(wb);
        assertThat(job.getStatus()).as(job.getErrors()).isEqualTo("COMPLETED");
        List<Cheque> pdcs = tx.execute(s -> pdcsOf("B2"));
        assertThat(pdcs).extracting(Cheque::getStatus).containsOnly(ChequeStatus.REGISTERED);
        Cheque first = pdcs.get(0);
        var replay = com.datagami.rentaxis.core.service.cheque.ChequeService.Replay.forPortfolioImport();

        // The floor: before both the contract and the date on the cheque.
        LocalDate tooEarly = started.minusDays(30);
        assertThatThrownBy(() -> chequeService.deposit(first.getId(),
                new com.datagami.rentaxis.api.dto.cheque.ChequeActionRequest(tooEarly, null, null, null), replay))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("before both its contract and the date on the cheque");

        // The lock: the books closed through the second cheque's date.
        LocalDate lockedThrough = pdcs.get(1).getChequeDate();
        tx.executeWithoutResult(s -> {
            com.datagami.rentaxis.domain.entity.TenantFiscalSettings settings =
                    fiscalSettings.findById(tenantId).orElseGet(() -> {
                        com.datagami.rentaxis.domain.entity.TenantFiscalSettings fresh =
                                new com.datagami.rentaxis.domain.entity.TenantFiscalSettings();
                        fresh.setTenantId(tenantId);
                        return fresh;
                    });
            settings.setBooksLockedThrough(lockedThrough);
            fiscalSettings.saveAndFlush(settings);
        });
        assertThatThrownBy(() -> chequeService.deposit(first.getId(),
                new com.datagami.rentaxis.api.dto.cheque.ChequeActionRequest(first.getChequeDate(), null, null, null),
                replay))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("the books are locked through");

        // After the lock, on the cheque's own date: banked.
        Cheque third = pdcs.get(2);
        chequeService.deposit(third.getId(),
                new com.datagami.rentaxis.api.dto.cheque.ChequeActionRequest(third.getChequeDate(), null, null, null),
                replay);
        tx.executeWithoutResult(s -> {
            assertThat(cheques.findById(first.getId()).orElseThrow().getStatus()).isEqualTo(ChequeStatus.REGISTERED);
            Cheque banked = cheques.findById(third.getId()).orElseThrow();
            assertThat(banked.getStatus()).isEqualTo(ChequeStatus.DEPOSITED);
            assertThat(banked.getDepositedAt()).isEqualTo(third.getChequeDate());
            assertTrialBalanceBalances();
        });
    }

    // ------------------------------------------------------------------
    // Owner, 18 Dec 2026: uploading the file again moves on cheques not yet cleared.
    // ------------------------------------------------------------------

    @Autowired com.datagami.rentaxis.core.service.importpreview.ImportPreviewService previews;
    @Autowired com.datagami.rentaxis.domain.repository.ImportPreviewRepository previewRepo;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

    /**
     * The first upload leaves B1's cheques IN_HAND, DEPOSITED (taken by date), CLEARED and
     * DEPOSITED. The file again, with Status DEPOSITED, CLEARED, BOUNCED and IN_HAND: the
     * preview lists two changes (in hand to deposited, deposited to cleared) and warns that
     * the cleared cheque is not bounced and the deposited one not moved back; Approve
     * applies exactly the two through ChequeService, and the books balance. The same file
     * a third time changes nothing.
     */
    @Test
    void aReUploadMovesOnChequesNotYetCleared_neverAClearedOne_neverBackwards_andAgainIsANoOp() throws Exception {
        LocalDate started = today().minusMonths(7).withDayOfMonth(1);
        Workbook first = alWahaWorkbook(nextMonth());
        runningLease(first, "B1", started, "CASH", "IN_HAND", "", "CLEARED", "DEPOSITED");
        ImportJob job = runImport(first);
        assertThat(job.getStatus()).as(job.getErrors()).isEqualTo("COMPLETED");
        List<UUID> ids = tx.execute(s -> {
            List<Cheque> pdcs = pdcsOf("B1");
            assertThat(pdcs).extracting(Cheque::getStatus).containsExactly(ChequeStatus.REGISTERED,
                    ChequeStatus.DEPOSITED, ChequeStatus.CLEARED, ChequeStatus.DEPOSITED);
            return pdcs.stream().map(Cheque::getId).toList();
        });
        long leasesBefore = count("leases");

        Workbook again = alWahaWorkbook(nextMonth());
        runningLease(again, "B1", started, "CASH", "DEPOSITED", "CLEARED", "BOUNCED", "IN_HAND");
        int lastRow = again.getSheet("Cheques").getLastRowNum() + 1;
        long journalsBefore = count("journal_entries");
        UUID previewId = preview(again);
        com.datagami.rentaxis.core.service.importpreview.ImportPlan.Preview plan = planOf(previewId);
        assertThat(count("journal_entries")).as("the preview writes nothing").isEqualTo(journalsBefore);
        assertThat(plan.summary().get(com.datagami.rentaxis.core.service.importpreview.ImportPlan.Kind.CHEQUE).reuse())
                .isEqualTo(2);
        assertThat(plan.rows()).filteredOn(r -> r.kind() == com.datagami.rentaxis.core.service.importpreview.ImportPlan.Kind.CHEQUE
                        && r.action() == com.datagami.rentaxis.core.service.importpreview.ImportPlan.Action.REUSE)
                .satisfiesExactly(
                        r -> {
                            assertThat(r.row()).isEqualTo(lastRow - 3);
                            assertThat(r.target()).isEqualTo(ids.get(0).toString());
                            assertThat(r.differences()).singleElement().satisfies(d -> {
                                assertThat(d.field()).isEqualTo("Status");
                                assertThat(d.storedValue()).isEqualTo("IN_HAND");
                                assertThat(d.sheetValue()).isEqualTo("DEPOSITED");
                                assertThat(d.changed()).isTrue();
                            });
                        },
                        r -> {
                            assertThat(r.row()).isEqualTo(lastRow - 2);
                            assertThat(r.target()).isEqualTo(ids.get(1).toString());
                            assertThat(r.reason()).startsWith("Cheque TA-B1-2: status DEPOSITED → CLEARED on ");
                        });
        String notBounced = "Cheque TA-B1-3 is already CLEARED, not changed (the sheet says BOUNCED)";
        String notBack = "Cheque TA-B1-4 is already DEPOSITED; the sheet's IN_HAND would move it back, so it is"
                + " not changed";
        assertThat(plan.warnings()).anySatisfy(w -> {
            assertThat(w.getSheet()).isEqualTo("Cheques");
            assertThat(w.getRow()).isEqualTo(lastRow - 1);
            assertThat(w.getMessage()).isEqualTo(notBounced);
        }).anySatisfy(w -> {
            assertThat(w.getRow()).isEqualTo(lastRow);
            assertThat(w.getMessage()).isEqualTo(notBack);
        });
        assertThat(plan.canApprove()).isTrue();

        ImportJob applied = approve(previewId);
        assertThat(applied.getStatus()).as(applied.getErrors()).isEqualTo("COMPLETED");
        PortfolioImportJobDetailsDTO details = new ObjectMapper()
                .readValue(applied.getErrors(), PortfolioImportJobDetailsDTO.class);
        assertThat(details.getChequeStatusesChanged()).isEqualTo(2);
        assertThat(details.getWarnings()).extracting(com.datagami.rentaxis.api.dto.ImportErrorDTO::getMessage)
                .contains(notBounced, notBack);
        assertThat(count("leases")).as("nothing else is imported again").isEqualTo(leasesBefore);
        tx.executeWithoutResult(s -> {
            List<Cheque> pdcs = pdcsOf("B1");
            assertThat(pdcs).extracting(Cheque::getStatus).containsExactly(ChequeStatus.DEPOSITED,
                    ChequeStatus.CLEARED, ChequeStatus.CLEARED, ChequeStatus.DEPOSITED);
            Cheque deposited = pdcs.get(0);
            assertThat(deposited.getDepositedAt()).isEqualTo(deposited.getChequeDate());
            assertThat(deposited.getDebitAccount()).isNotNull();
            assertThat(deposited.getCrtJournalId()).isNull();
            Cheque cleared = pdcs.get(1);
            assertThat(cleared.getClearedAt()).isEqualTo(cleared.getChequeDate());
            JournalEntry crt = journals.findById(cleared.getCrtJournalId()).orElseThrow();
            assertThat(crt.getDocType()).isEqualTo(JournalDocType.CRT);
            assertThat(crt.getEntryDate()).isEqualTo(cleared.getChequeDate());
            assertThat(crt.getImportBatchId()).isNull();
            // The cleared cheque was not bounced: no CBR, ever (ruling 2026-11-10).
            assertThat(pdcs.get(2).getCbrJournalId()).isNull();
            assertThat(pdcs.get(2).getBouncedAt()).isNull();
            assertTrialBalanceBalances();
        });
        // One clearing, so one journal more (a deposit posts none).
        assertThat(count("journal_entries")).isEqualTo(journalsBefore + 1);

        // The same file again: nothing to change, and nothing changes.
        long journalsAfter = count("journal_entries");
        UUID previewAgain = preview(again);
        assertThat(planOf(previewAgain).rows())
                .filteredOn(r -> r.kind() == com.datagami.rentaxis.core.service.importpreview.ImportPlan.Kind.CHEQUE
                        && r.action() == com.datagami.rentaxis.core.service.importpreview.ImportPlan.Action.REUSE)
                .isEmpty();
        ImportJob noop = approve(previewAgain);
        assertThat(noop.getStatus()).as(noop.getErrors()).isEqualTo("COMPLETED");
        assertThat(new ObjectMapper().readValue(noop.getErrors(), PortfolioImportJobDetailsDTO.class)
                .getChequeStatusesChanged()).isNull();
        assertThat(count("journal_entries")).isEqualTo(journalsAfter);
        assertThat(count("leases")).isEqualTo(leasesBefore);
        tx.executeWithoutResult(s -> assertThat(pdcsOf("B1")).extracting(Cheque::getStatus).containsExactly(
                ChequeStatus.DEPOSITED, ChequeStatus.CLEARED, ChequeStatus.CLEARED, ChequeStatus.DEPOSITED));
    }

    /**
     * Review r1 (#559): a bad Status row of a contract already in the system is left
     * out on its own. It does not take the contract with it ("a contract is imported
     * with all its cheques or not at all" is about a new contract), and the contract's
     * other rows still move their cheques on.
     */
    @Test
    void aBadStatusRowOfAnExistingContract_isLeftOutAlone_andTheOtherRowsStillApply() throws Exception {
        LocalDate started = today().minusMonths(7).withDayOfMonth(1);
        Workbook first = alWahaWorkbook(nextMonth());
        runningLease(first, "B3", started, "CASH", "IN_HAND", "IN_HAND", "IN_HAND", "IN_HAND");
        ImportJob job = runImport(first);
        assertThat(job.getStatus()).as(job.getErrors()).isEqualTo("COMPLETED");
        long leasesBefore = count("leases");

        Workbook again = alWahaWorkbook(nextMonth());
        int contractRow = runningLease(again, "B3", started, "CASH", "DEPOSITED", "NOT-A-STATUS", "DEPOSITED", "");
        int lastRow = again.getSheet("Cheques").getLastRowNum() + 1;
        int badRow = lastRow - 2;
        UUID previewId = preview(again);
        com.datagami.rentaxis.core.service.importpreview.ImportPlan.Preview plan = planOf(previewId);
        assertThat(plan.errors()).as("only the bad row itself").singleElement().satisfies(e -> {
            assertThat(e.getSheet()).isEqualTo("Cheques");
            assertThat(e.getRow()).isEqualTo(badRow);
            assertThat(e.getField()).isEqualTo("Status");
        });
        assertThat(plan.errors()).noneSatisfy(e -> assertThat(e.getCode()).isEqualTo(PartialImport.NOT_ADDED_CHEQUE_CODE));
        assertThat(plan.rows()).filteredOn(r -> r.row() != null && r.row() == contractRow
                        && r.kind() == com.datagami.rentaxis.core.service.importpreview.ImportPlan.Kind.CONTRACT)
                .noneSatisfy(r -> assertThat(r.action())
                        .isEqualTo(com.datagami.rentaxis.core.service.importpreview.ImportPlan.Action.ERROR));
        assertThat(plan.summary().get(com.datagami.rentaxis.core.service.importpreview.ImportPlan.Kind.CHEQUE).reuse())
                .isEqualTo(2);
        assertThat(plan.canApprove()).isTrue();

        ImportJob applied = approve(previewId);
        assertThat(applied.getStatus()).as(applied.getErrors()).isEqualTo("COMPLETED");
        PortfolioImportJobDetailsDTO details = new ObjectMapper()
                .readValue(applied.getErrors(), PortfolioImportJobDetailsDTO.class);
        assertThat(details.getChequeStatusesChanged()).isEqualTo(2);
        assertThat(details.getNotAdded()).singleElement().satisfies(e -> assertThat(e.getRow()).isEqualTo(badRow));
        assertThat(count("leases")).isEqualTo(leasesBefore);
        tx.executeWithoutResult(s -> {
            assertThat(pdcsOf("B3")).extracting(Cheque::getStatus).containsExactly(ChequeStatus.DEPOSITED,
                    ChequeStatus.REGISTERED, ChequeStatus.DEPOSITED, ChequeStatus.REGISTERED);
            assertTrialBalanceBalances();
        });
    }

    private List<Cheque> pdcsOf(String unit) {
        return cheques.findByLease_IdOrderBySeqNoAsc(leasesByUnit().get(unit).getId()).stream()
                .filter(c -> c.getMode() == com.datagami.rentaxis.domain.entity.enums.ChequeMode.PDC).toList();
    }

    private long count(String table) {
        return jdbc.queryForObject("select count(*) from " + table + " where tenant_id = ?", Long.class, tenantId);
    }

    private UUID preview(Workbook wb) throws Exception {
        byte[] bytes;
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            wb.write(out);
            bytes = out.toByteArray();
        }
        var p = previews.startWorkbook(com.datagami.rentaxis.domain.entity.ImportPreview.Kind.PORTFOLIO, "again.xlsx",
                bytes, UUID.fromString(admin.getName()));
        importService.previewAsync(p.getId(), tenantId);
        long deadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < deadline) {
            var status = previewRepo.findByIdAndTenantId(p.getId(), tenantId).orElseThrow().getStatus();
            if (status != com.datagami.rentaxis.domain.entity.ImportPreview.Status.PREVIEWING) {
                assertThat(status).isEqualTo(com.datagami.rentaxis.domain.entity.ImportPreview.Status.READY);
                return p.getId();
            }
            Thread.sleep(100);
        }
        throw new AssertionError("preview never finished");
    }

    private com.datagami.rentaxis.core.service.importpreview.ImportPlan.Preview planOf(UUID previewId) {
        return previews.get(previewId, com.datagami.rentaxis.domain.entity.ImportPreview.Kind.PORTFOLIO).plan();
    }

    private ImportJob approve(UUID previewId) throws Exception {
        var a = previews.approveWorkbook(previewId, com.datagami.rentaxis.domain.entity.ImportPreview.Kind.PORTFOLIO,
                UUID.fromString(admin.getName()));
        if (a.started()) importService.applyPreviewAsync(previewId, tenantId, admin);
        long deadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < deadline) {
            ImportJob j = importJobs.findById(a.jobId()).orElseThrow();
            if (List.of("COMPLETED", "VALIDATION_FAILED", "FAILED").contains(j.getStatus())) return j;
            Thread.sleep(100);
        }
        throw new AssertionError("job never finished");
    }

    @Autowired SettlementService settlements;

    /**
     * Changeset 228 (Kunal's ruling, 15 Dec 2026): a Cheques sheet that does not add up
     * is imported as given, at the typed rent. The difference is kept on the contract,
     * the post expects it, the books balance, and the tenant's balance shows it: here a
     * fils short, so a balance due of 0.01. (Review I3 had it refused; the post's
     * exactness is kept by the stored difference, not by refusing.)
     */
    @Test
    void aChequesSheetThatIsShort_isImportedAsGiven_andTheTenantOwesTheDifference() throws Exception {
        Workbook wb = alWahaWorkbook(nextMonth());
        // 201's second cheque 36,000 → 35,999.99.
        wb.getSheet("Cheques").getRow(6).getCell(8).setCellValue("35999.99");
        ImportJob job = runImport(wb);
        assertThat(job.getStatus()).as(job.getErrors()).isEqualTo("COMPLETED");
        assertThat(job.getErrors()).contains("rent total 72,000.00, Cheques rows add up to 71,999.99, difference 0.01 short")
                .contains("Imported as given; the difference stays on the tenant's account (a balance due of 0.01)");
        assertAcceptedDifference("201", "72000", "-0.01");
    }

    /** The same, over: 500 more in cheques than the contract collects is a credit on the tenant's account. */
    @Test
    void aChequesSheetThatIsOver_isImportedAsGiven_andTheTenantHasACredit() throws Exception {
        Workbook wb = alWahaWorkbook(nextMonth());
        wb.getSheet("Cheques").getRow(6).getCell(8).setCellValue("36500");
        ImportJob job = runImport(wb);
        assertThat(job.getStatus()).as(job.getErrors()).isEqualTo("COMPLETED");
        assertThat(job.getErrors()).contains("difference 500.00 over")
                .contains("the difference stays on the tenant's account (a credit of 500.00)");
        assertAcceptedDifference("201", "72000", "500");
    }

    @Autowired com.datagami.rentaxis.core.service.lease.ChequeGenerationService chequeGeneration;
    @Autowired LeaseService leaseService;

    /**
     * #556 review I1: lease 101 lands DRAFT (its generated deposit and fee cheques have
     * no numbers) with its first cheque 100 short, so it keeps an accepted difference of
     * -100. Staff number the generated rows and leave the amounts alone: it posts, the
     * difference stays, and it survives an amendment and into the settlement.
     */
    @Test
    void anImportedDraftWithADifference_postsOnceItsGeneratedRowsAreNumbered_andKeepsIt() throws Exception {
        UUID id = draft101WithDifference();
        tx.executeWithoutResult(s -> chequeGeneration.saveRows(id, staffGrid(id, null, null)));
        tx.executeWithoutResult(s -> assertThat(leases.findById(id).orElseThrow().getAcceptedChequeDifference())
                .as("a save that leaves the total alone keeps the difference").isEqualByComparingTo("-100"));
        tx.executeWithoutResult(s -> leasePosting.post(id));
        assertAcceptedDifference("101", "38000", "-100");

        // An amendment's grid check still expects the lines plus the difference.
        List<com.datagami.rentaxis.api.dto.lease.LeaseLineInput> same = tx.execute(s -> leaseService.getLines(id))
                .stream().map(l -> new com.datagami.rentaxis.api.dto.lease.LeaseLineInput(l.chargeTypeId(), null,
                        l.grossAmount(), l.discountAmount(),
                        (l.narration() == null ? "" : l.narration() + " ") + "(corrected)", l.vatApplicable(),
                        l.creditAccountId(), l.periodStart(), l.periodEnd(), l.addendumId()))
                .toList();
        tx.executeWithoutResult(s -> leasePosting.amendLines(id, same, "Narration correction"));
        assertAcceptedDifference("101", "38000", "-100");
    }

    /**
     * #556 review I1: the same draft, but staff correct the short cheque (9,400 back to
     * 9,500) as they number the generated rows. The grid now collects the contract, so
     * the imported difference is dropped and the post neither refuses nor keeps it.
     */
    @Test
    void anImportedDraftWhoseChequeStaffCorrect_dropsTheDifferenceAndPosts() throws Exception {
        UUID id = draft101WithDifference();
        tx.executeWithoutResult(s -> chequeGeneration.saveRows(id, staffGrid(id, "9400", "9500")));
        tx.executeWithoutResult(s -> assertThat(leases.findById(id).orElseThrow().getAcceptedChequeDifference())
                .isNull());
        tx.executeWithoutResult(s -> leasePosting.post(id));
        tx.executeWithoutResult(s -> {
            Lease lease = leases.findById(id).orElseThrow();
            assertThat(lease.getStatus()).isEqualTo(LeaseStatus.ACTIVE);
            assertThat(cheques.findByLease_IdOrderBySeqNoAsc(id).stream().map(Cheque::getAmount)
                    .reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo("42800");
            assertTrialBalanceBalances();
        });
        assertThat(settlements.statement(id).receivableBalance()).isEqualByComparingTo("0");
    }

    /** #556 review I1: regenerating the grid from the lines drops the imported difference too. */
    @Test
    void regeneratingAnImportedDraftsGrid_dropsTheDifference() throws Exception {
        UUID id = draft101WithDifference();
        tx.executeWithoutResult(s -> chequeGeneration.generate(id,
                new com.datagami.rentaxis.api.dto.lease.GenerateChequesRequest(4, nextMonth(),
                        com.datagami.rentaxis.domain.entity.enums.InstallmentDistribution.LAST_LARGER, null, null,
                        false, null)));
        tx.executeWithoutResult(s -> assertThat(leases.findById(id).orElseThrow().getAcceptedChequeDifference())
                .isNull());
    }

    private UUID draft101WithDifference() throws Exception {
        Workbook wb = alWahaWorkbook(nextMonth());
        // 101's first cheque 9,500 → 9,400.
        wb.getSheet("Cheques").getRow(1).getCell(8).setCellValue("9400");
        ImportJob job = runImport(wb);
        assertThat(job.getStatus()).as(job.getErrors()).isEqualTo("COMPLETED");
        return tx.execute(s -> {
            Lease l101 = leasesByUnit().get("101");
            assertThat(l101.getStatus()).isEqualTo(LeaseStatus.DRAFT);
            assertThat(l101.getAcceptedChequeDifference()).isEqualByComparingTo("-100");
            return l101.getId();
        });
    }

    /**
     * The grid as the cheque screen sends it back: each row as listed, the generated
     * (unnumbered) ones given a number and MICR pair, and a row of {@code from} changed
     * to {@code to} when given.
     */
    private List<com.datagami.rentaxis.api.dto.lease.ChequeRowInput> staffGrid(UUID leaseId, String from, String to) {
        boolean[] changed = {false};
        return chequeGeneration.list(leaseId).stream().map(c -> {
            boolean generated = c.chequeNumber() == null;
            BigDecimal amount = c.amount();
            if (from != null && !changed[0] && amount.compareTo(new BigDecimal(from)) == 0) {
                amount = new BigDecimal(to);
                changed[0] = true;
            }
            return new com.datagami.rentaxis.api.dto.lease.ChequeRowInput(c.id(), c.seqNo(), c.postingDate(),
                    generated ? "TA-GEN-" + c.seqNo() : c.chequeNumber(), c.chequeDate(), c.payeeBank(),
                    c.payerName(), c.debitAccountId(), amount, c.narration(), c.mode(), c.vatAmount(), c.rowKind(),
                    generated ? "0101234567001" : c.draweeAccountNo(), generated ? "302620122" : c.routingNumber());
        }).toList();
    }

    /** The lease posted at its typed rent, kept {@code difference}, and its receivable is minus it. */
    private void assertAcceptedDifference(String unit, String rent, String difference) {
        UUID leaseId = tx.execute(s -> {
            Lease lease = leasesByUnit().get(unit);
            assertThat(lease.getStatus()).isEqualTo(LeaseStatus.ACTIVE);
            assertThat(rentLine(lease).getNetAmount()).isEqualByComparingTo(rent);
            assertThat(lease.getAcceptedChequeDifference()).isEqualByComparingTo(difference);
            List<Cheque> grid = cheques.findByLease_IdOrderBySeqNoAsc(lease.getId());
            List<LeaseLine> lines = leaseLines.findByLease_IdOrderBySeqNoAsc(lease.getId());
            BigDecimal gross = lines.stream().map(LeaseLine::getNetAmount).reduce(BigDecimal.ZERO, BigDecimal::add)
                    .add(com.datagami.rentaxis.core.service.lease.InstalmentVat.contractVat(lines));
            assertThat(grid.stream().map(Cheque::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add))
                    .as("the grid is the contract plus the accepted difference")
                    .isEqualByComparingTo(gross.add(new BigDecimal(difference)));
            assertTrialBalanceBalances();
            return lease.getId();
        });
        // The tenant's balance: a shortfall is owed, an excess is a credit.
        assertThat(settlements.statement(leaseId).receivableBalance())
                .isEqualByComparingTo(new BigDecimal(difference).negate());
    }

    /**
     * Review I1: a commercial lease carries 5% VAT on rent, and its Cheques sheet
     * states what the renter writes — the rent with the VAT. It used to be checked
     * against the net rent and could never post.
     */
    @Test
    void aCommercialLeaseWithVatOnRentAndAChequesSheet_posts() throws Exception {
        Workbook wb = alWahaWorkbook(nextMonth());
        addCommercialLease(wb, nextMonth());
        ImportJob job = runImport(wb);
        assertThat(job.getStatus()).as(job.getErrors()).isEqualTo("COMPLETED");
        PortfolioImportJobDetailsDTO details = new ObjectMapper()
                .readValue(job.getErrors(), PortfolioImportJobDetailsDTO.class);
        // 201 and G01. 301 has no Cheques-sheet rows and 101 a generated deposit cheque
        // without MICR numbers, so both are drafts (changeset 210).
        assertThat(details.getLeasesPosted()).as(job.getErrors()).isEqualTo(2);
        tx.executeWithoutResult(s -> {
            Lease office = leasesByUnit().get("G01");
            assertThat(office.getStatus()).isEqualTo(LeaseStatus.ACTIVE);
            assertThat(office.isRentVatApplicable()).as("COMMERCIAL defaults to VAT on rent").isTrue();
            LeaseLine rent = rentLine(office);
            assertThat(rent.getNetAmount()).isEqualByComparingTo("100000.00");
            List<Cheque> grid = cheques.findByLease_IdOrderBySeqNoAsc(office.getId());
            // 2 × 52,500 of rent incl. VAT, and the 10,000 deposit in cash (never taxed).
            assertThat(grid.stream().map(Cheque::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add))
                    .isEqualByComparingTo("115000.00");
            assertThat(grid).extracting(Cheque::getChequeNumber).startsWith("AWO-1", "AWO-2");
            assertTrialBalanceBalances();
        });
    }

    @Autowired ContractGenerationService contracts;

    /**
     * Client, 7 Dec 2026: "a payment received in cash did not show as cash on the
     * contract". 301 has no Cheques sheet and pays rent by cheque but its deposit in
     * cash (DepositPaymentMethod CASH). The generated grid used to fold the deposit
     * and the admin fee into cheque 1, a PDC, so the contract printed the cash as a
     * cheque. They are rows of their own now, in cash, and the contract says so.
     */
    @Test
    void aCashDepositBesideChequeRentIsACashRowAndTheContractSaysCash() throws Exception {
        Workbook wb = alWahaWorkbook(nextMonth());
        wb.getSheet("Leases").getRow(3).getCell(18).setCellValue("CASH");
        ImportJob job = runImport(wb);
        assertThat(job.getStatus()).as(job.getErrors()).isEqualTo("COMPLETED");
        UUID leaseId = tx.execute(s -> {
            Lease l301 = leasesByUnit().get("301");
            // Changeset 210: no Cheques-sheet rows, so a draft; the contract is generated from it.
            assertThat(l301.getStatus()).isEqualTo(LeaseStatus.DRAFT);
            List<Cheque> grid = cheques.findByLease_IdOrderBySeqNoAsc(l301.getId());
            // 12 rent cheques, and the 9,800 deposit and 1,000 admin fee taken in cash.
            assertThat(grid).filteredOn(c -> c.getMode() == com.datagami.rentaxis.domain.entity.enums.ChequeMode.PDC)
                    .hasSize(12).allSatisfy(c -> assertThat(c.getRowKind())
                            .isEqualTo(com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.RENT));
            assertThat(grid).filteredOn(c -> c.getMode() == com.datagami.rentaxis.domain.entity.enums.ChequeMode.CASH)
                    .extracting(Cheque::getAmount).usingElementComparator(BigDecimal::compareTo)
                    .containsExactlyInAnyOrder(new BigDecimal("9800"), new BigDecimal("1000"));
            assertThat(grid.stream().map(Cheque::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add))
                    .isEqualByComparingTo("108800.00");
            assertTrialBalanceBalances();
            return l301.getId();
        });

        byte[] pdf = contracts.previewContract(leaseId);
        String text;
        try (var doc = org.apache.pdfbox.Loader.loadPDF(pdf)) {
            // Whitespace folded: a narrow cell may wrap its words onto two lines.
            text = new org.apache.pdfbox.text.PDFTextStripper().getText(doc).replaceAll("\\s+", " ");
        }
        assertThat(text).contains("9,800.00 AED (Cash)").contains("12 cheques + Cash");
        String schedule = text.substring(text.indexOf("Payment Details"));
        assertThat(schedule.split("Cash", -1)).hasSize(3);
    }

    /**
     * Review of #527: with the deposit unfolded (paid in cash beside cheque rent) the
     * generator writes the rent instalments first and the deposit last. The booking
     * cheque used to be taken off rent cheque 1 — 20,000 of PDC, a 5,000 cash
     * deposit and the 5,000 booking cheque — so the rent rows came to 95,000 against
     * 100,000 of rent and the deposit rows to 10,000 against a 5,000 deposit. It
     * comes off the deposit row now.
     */
    @Test
    void aBookingChequeBesideACashDeposit_isTakenOffTheDepositNotRentChequeOne() throws Exception {
        Workbook wb = alWahaWorkbook(nextMonth());
        String today = today().toString();
        LocalDate start = nextMonth();
        addRow(wb.getSheet("Renters"), "Renter Five", "", "five@alwaha-sim.invalid", "+971501230006");
        addRow(wb.getSheet("Leases"), "Al Waha Towers", "Tower 1", "202", "five@alwaha-sim.invalid",
                start.toString(), start.plusYears(1).minusDays(1).toString(), "100000", "5000", "4", "CHEQUE", "",
                "", "", "", "", "", "", "", "CASH", today, "ACTIVE", "5000", "BD-AW-02", today, "Emirates NBD",
                "302620122", "0101234567001");
        ImportJob job = runImport(wb);
        assertThat(job.getStatus()).as(job.getErrors()).isEqualTo("COMPLETED");
        tx.executeWithoutResult(s -> {
            Lease l202 = leasesByUnit().get("202");
            // Changeset 210: no Cheques-sheet rows, so a draft; the grid is what it posts later.
            assertThat(l202.getStatus()).as(job.getErrors()).isEqualTo(LeaseStatus.DRAFT);
            assertThat(l202.getPostedAt()).isNull();
            List<Cheque> grid = cheques.findByLease_IdOrderBySeqNoAsc(l202.getId());
            assertThat(kindTotal(grid, com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.RENT))
                    .as("RENT rows = the rent").isEqualByComparingTo("100000");
            assertThat(kindTotal(grid, com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.DEPOSIT))
                    .as("DEPOSIT rows = the deposit").isEqualByComparingTo("5000");
            // Four whole rent cheques, rent cheque 1 untouched.
            assertThat(grid).filteredOn(c -> c.getRowKind() == com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.RENT)
                    .hasSize(4).allSatisfy(c -> {
                        assertThat(c.getAmount()).isEqualByComparingTo("25000");
                        assertThat(c.getMode()).isEqualTo(com.datagami.rentaxis.domain.entity.enums.ChequeMode.PDC);
                    });
            // The booking cheque paid the whole deposit: the cash deposit row is gone
            // and the deposit is the booking cheque alone.
            assertThat(grid).filteredOn(c -> c.getRowKind() == com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.DEPOSIT)
                    .singleElement().satisfies(c -> {
                        assertThat(c.getChequeNumber()).isEqualTo("BD-AW-02");
                        assertThat(c.getAmount()).isEqualByComparingTo("5000");
                    });
            assertThat(grid).noneMatch(c -> c.getMode() == com.datagami.rentaxis.domain.entity.enums.ChequeMode.CASH);
            BigDecimal contract = leaseLines.findByLease_IdOrderBySeqNoAsc(l202.getId()).stream()
                    .map(LeaseLine::getNetAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
            assertThat(contract).isEqualByComparingTo("105000");
            assertThat(grid.stream().map(Cheque::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add))
                    .as("cheques = contract").isEqualByComparingTo(contract);
            assertTrialBalanceBalances();
        });
    }

    /**
     * Review of #527: when the deposit is paid the same way as the rent the grid is
     * what it was before #527 — the deposit and fees folded into a MIXED cheque 1 —
     * and a booking cheque still comes off that cheque 1.
     */
    @Test
    void sameModeForDepositAndRent_keepsTheFoldedChequeOne_andTheBookingComesOffIt() throws Exception {
        Workbook wb = alWahaWorkbook(nextMonth());
        // 102 pays its deposit by cheque like its rent (the workbook says BANK_TRANSFER).
        wb.getSheet("Leases").getRow(4).getCell(18).setCellValue("CHEQUE");
        ImportJob job = runImport(wb);
        assertThat(job.getStatus()).as(job.getErrors()).isEqualTo("COMPLETED");
        tx.executeWithoutResult(s -> {
            Map<String, Lease> byUnit = leasesByUnit();
            // 301, no Cheques sheet: twelve PDCs, the 9,800 deposit and 1,000 fee in cheque 1.
            List<Cheque> g301 = cheques.findByLease_IdOrderBySeqNoAsc(byUnit.get("301").getId());
            assertThat(g301).hasSize(12)
                    .allSatisfy(c -> assertThat(c.getMode()).isEqualTo(com.datagami.rentaxis.domain.entity.enums.ChequeMode.PDC));
            assertThat(g301.getFirst().getRowKind()).isEqualTo(com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.MIXED);
            assertThat(g301.subList(1, 12)).allSatisfy(c -> assertThat(c.getRowKind())
                    .isEqualTo(com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.RENT));
            assertThat(g301.getFirst().getAmount().subtract(g301.get(1).getAmount()))
                    .isGreaterThanOrEqualTo(new BigDecimal("10800"));
            assertThat(g301.stream().map(Cheque::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add))
                    .isEqualByComparingTo("108800");

            // 102: 4 × 13,000 of rent, cheque 1 folding the 5,200 deposit and 1,000
            // fee less the 5,000 booking cheque, which stands last.
            List<Cheque> g102 = cheques.findByLease_IdOrderBySeqNoAsc(byUnit.get("102").getId());
            assertThat(g102).extracting(Cheque::getAmount).usingElementComparator(BigDecimal::compareTo)
                    .containsExactly(new BigDecimal("14200"), new BigDecimal("13000"), new BigDecimal("13000"),
                            new BigDecimal("13000"), new BigDecimal("5000"));
            assertThat(g102).extracting(Cheque::getRowKind).containsExactly(
                    com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.MIXED,
                    com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.RENT,
                    com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.RENT,
                    com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.RENT,
                    com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.DEPOSIT);
            assertThat(g102.getLast().getChequeNumber()).isEqualTo("BD-AW-01");
        });
    }

    private static BigDecimal kindTotal(List<Cheque> grid, com.datagami.rentaxis.domain.entity.enums.ChequeRowKind kind) {
        return grid.stream().filter(c -> c.getRowKind() == kind).map(Cheque::getAmount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /** What the pre-fix import left behind — ACTIVE, never posted — is refused by name. */
    @Test
    void anActiveLeaseThatWasNeverPosted_isRefusedClearly() throws Exception {
        runImport(alWahaWorkbook(nextMonth()));
        UUID draftId = tx.execute(s -> leasesByUnit().get("102").getId());
        // Force the legacy shape: ACTIVE without a contract journal.
        tx.executeWithoutResult(s -> {
            Lease l = leases.findById(draftId).orElseThrow();
            l.setStatus(LeaseStatus.ACTIVE);
            leases.save(l);
        });
        assertThatThrownBy(() -> leasePosting.post(draftId))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("ACTIVE but was never posted");
    }

    // ---- Client report, 15 Dec 2026: Cheques rows that pay the fees and deposit too ----

    /**
     * Four contracts on a residential "Tower A" whose Cheques rows pay more than the
     * rent, as the client's do, with DepositPaymentMethod blank:
     * <ul>
     *   <li>A1 — rent + admin fee, the fee a cheque of its own; the deposit paid in cash;</li>
     *   <li>A2 — rent + admin fee + deposit, each a cheque of its own;</li>
     *   <li>A3 — rent + admin fee + deposit, the deposit its own cheque and the fee folded
     *       into the first instalment;</li>
     *   <li>A4 — as A2, with a figure typed in RentVatApplicable.</li>
     * </ul>
     * Each imports, posts and leaves the books balanced; the rent is the typed one.
     */
    @Test
    void chequesThatPayTheFeesAndDepositToo_postBalanced() throws Exception {
        Workbook wb = alWahaWorkbook(nextMonth());
        LocalDate start = nextMonth();
        addRow(wb.getSheet("Properties"), "Tower A", "", "DUBAI", "Test Street", "RESIDENTIAL", "");
        for (String u : List.of("A1", "A2", "A3", "A4")) {
            addRow(wb.getSheet("Units"), "Tower A", "", u, "BHK1", "760", "60000");
            addRow(wb.getSheet("Renters"), "Test Tenant " + u, "", "test-" + u.toLowerCase() + "@example.com",
                    "+97150123" + (4100 + u.charAt(1)));
        }
        coverLease(wb, start, "A1", "", "CASH", "1000", "30000", "30000");
        coverLease(wb, start, "A2", "", "", "5000", "1000", "30000", "30000");
        coverLease(wb, start, "A3", "", "", "5000", "31000", "30000");
        coverLease(wb, start, "A4", "56800", "", "5000", "1000", "30000", "30000");

        ImportJob job = runImport(wb);
        assertThat(job.getStatus()).as(job.getErrors()).isEqualTo("COMPLETED");
        PortfolioImportJobDetailsDTO details = new ObjectMapper()
                .readValue(job.getErrors(), PortfolioImportJobDetailsDTO.class);
        // 201 as ever, and the four.
        assertThat(details.getLeasesPosted()).as(job.getErrors()).isEqualTo(5);
        assertThat(details.getWarnings()).anySatisfy(w -> {
            assertThat(w.getField()).isEqualTo("RentVatApplicable");
            assertThat(w.getMessage()).isEqualTo("RentVatApplicable should be Yes/No; '56800' was ignored, so VAT"
                    + " on rent follows the property type (residential: no VAT)");
        });

        tx.executeWithoutResult(s -> {
            Map<String, Lease> byUnit = leasesByUnit();
            for (String u : List.of("A1", "A2", "A3", "A4")) {
                Lease lease = byUnit.get(u);
                assertThat(lease.getStatus()).as(u).isEqualTo(LeaseStatus.ACTIVE);
                assertThat(rentLine(lease).getNetAmount()).as(u + " keeps the typed rent")
                        .isEqualByComparingTo("60000");
                assertThat(lease.isRentVatApplicable()).as(u).isFalse();
                List<Cheque> grid = cheques.findByLease_IdOrderBySeqNoAsc(lease.getId());
                assertThat(grid.stream().map(Cheque::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add))
                        .as(u + ": rent 60,000 + admin 1,000 + deposit 5,000").isEqualByComparingTo("66000");
            }
            // A1: the fee is the sheet's own row; the deposit the generated cash row.
            List<Cheque> a1 = cheques.findByLease_IdOrderBySeqNoAsc(byUnit.get("A1").getId());
            assertThat(kindTotal(a1, com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.FEE))
                    .isEqualByComparingTo("1000");
            assertThat(a1).filteredOn(c -> c.getRowKind() == com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.DEPOSIT)
                    .singleElement().satisfies(c -> {
                        assertThat(c.getAmount()).isEqualByComparingTo("5000");
                        assertThat(c.getMode()).isEqualTo(com.datagami.rentaxis.domain.entity.enums.ChequeMode.CASH);
                    });
            // A2: each charge its own sheet row; nothing generated.
            List<Cheque> a2 = cheques.findByLease_IdOrderBySeqNoAsc(byUnit.get("A2").getId());
            assertThat(a2).hasSize(4);
            assertThat(kindTotal(a2, com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.DEPOSIT))
                    .isEqualByComparingTo("5000");
            assertThat(kindTotal(a2, com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.FEE))
                    .isEqualByComparingTo("1000");
            assertThat(kindTotal(a2, com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.RENT))
                    .isEqualByComparingTo("60000");
            assertThat(a2).allSatisfy(c -> assertThat(c.getChequeNumber()).startsWith("TA-A2-"));
            // A3: the fee rides on the first instalment, which says so.
            List<Cheque> a3 = cheques.findByLease_IdOrderBySeqNoAsc(byUnit.get("A3").getId());
            assertThat(a3).hasSize(3);
            assertThat(a3).filteredOn(c -> c.getRowKind() == com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.MIXED)
                    .singleElement().satisfies(c -> {
                        assertThat(c.getAmount()).isEqualByComparingTo("31000");
                        assertThat(c.getNarration()).isEqualTo("Rent - 1st Installment | Admin");
                    });
            assertThat(byUnit.get("A3").getPaymentTerms()).as("two rent instalments").isEqualTo(2);
            assertTrialBalanceBalances();
        });
    }

    /**
     * #556 review M1/M2, on one workbook:
     * <ul>
     *   <li>D1: rent 4 x 15,000 and a 15,000 deposit cheque "DEPOSIT-CHQ", InstallmentNo 5,
     *       dated the start date like rent cheque 1. The deposit is that cheque, not rent 1.</li>
     *   <li>D2: rent 60,000, deposit 5,000 (blank method), rows of 62,600 with none of
     *       5,000. Rent and a credit of 2,600 — the deposit is the generated row, not
     *       "in the sheet and 2,400 short".</li>
     *   <li>D3 (the client probe's shape): rent 60,000, admin 1,500, no deposit; rows of
     *       13,300 and 5 x 10,000. The fee rides on the 13,300 cheque (MIXED) and the
     *       rest is a 1,800 credit; nothing is generated, so it posts.</li>
     * </ul>
     */
    @Test
    void aDepositChequeLikeARentCheque_andAnInexactSheetWithNoDepositRow() throws Exception {
        Workbook wb = alWahaWorkbook(nextMonth());
        LocalDate start = nextMonth();
        addRow(wb.getSheet("Properties"), "Tower A", "", "DUBAI", "Test Street", "RESIDENTIAL", "");
        for (String u : List.of("D1", "D2", "D3")) {
            addRow(wb.getSheet("Units"), "Tower A", "", u, "BHK1", "760", "60000");
            addRow(wb.getSheet("Renters"), "Test Tenant " + u, "", "test-" + u.toLowerCase() + "@example.com",
                    "+97150123" + (4200 + u.charAt(1)));
        }
        addRow(wb.getSheet("Leases"), "Tower A", "", "D1", "test-d1@example.com", start.toString(),
                start.plusYears(1).minusDays(1).toString(), "60000", "15000", "4", "CHEQUE", "", "", "", "",
                "", "", "", "", "CHEQUE", today().toString(), "ACTIVE", "", "", "", "");
        for (int n = 1; n <= 4; n++) {
            LocalDate due = start.plusMonths((n - 1) * 3L);
            addRow(wb.getSheet("Cheques"), "Tower A", "D1", "test-d1@example.com", String.valueOf(n), due.toString(),
                    due.toString(), "TA-D1-" + n, "FAB", "15000", "CHEQUE", "302620122", "0101234567001");
        }
        addRow(wb.getSheet("Cheques"), "Tower A", "D1", "test-d1@example.com", "5", start.toString(),
                start.toString(), "DEPOSIT-CHQ", "FAB", "15000", "CHEQUE", "302620122", "0101234567001");
        addRow(wb.getSheet("Leases"), "Tower A", "", "D2", "test-d2@example.com", start.toString(),
                start.plusYears(1).minusDays(1).toString(), "60000", "5000", "2", "CHEQUE", "", "", "", "",
                "", "", "", "", "", today().toString(), "ACTIVE", "", "", "", "");
        for (int n = 1; n <= 2; n++) {
            LocalDate due = start.plusMonths((n - 1) * 6L);
            addRow(wb.getSheet("Cheques"), "Tower A", "D2", "test-d2@example.com", String.valueOf(n), due.toString(),
                    due.toString(), "TA-D2-" + n, "FAB", "31300", "CHEQUE", "302620122", "0101234567001");
        }

        addRow(wb.getSheet("Leases"), "Tower A", "", "D3", "test-d3@example.com", start.toString(),
                start.plusYears(1).minusDays(1).toString(), "60000", "0", "6", "CHEQUE", "", "", "1500", "",
                "", "", "", "", "", today().toString(), "ACTIVE", "", "", "", "");
        for (int n = 1; n <= 6; n++) {
            LocalDate due = start.plusMonths((n - 1) * 2L);
            addRow(wb.getSheet("Cheques"), "Tower A", "D3", "test-d3@example.com", String.valueOf(n), due.toString(),
                    due.toString(), "TA-D3-" + n, "FAB", n == 1 ? "13300" : "10000", "CHEQUE", "302620122",
                    "0101234567001");
        }

        ImportJob job = runImport(wb);
        assertThat(job.getStatus()).as(job.getErrors()).isEqualTo("COMPLETED");
        assertThat(job.getErrors()).contains("difference 2,600.00 over").contains("difference 1,800.00 over");
        tx.executeWithoutResult(s -> {
            Lease d3 = leasesByUnit().get("D3");
            assertThat(d3.getStatus()).as(job.getErrors()).isEqualTo(LeaseStatus.ACTIVE);
            assertThat(d3.getAcceptedChequeDifference()).isEqualByComparingTo("1800");
            List<Cheque> grid3 = cheques.findByLease_IdOrderBySeqNoAsc(d3.getId());
            assertThat(grid3).hasSize(6).allSatisfy(c -> assertThat(c.getChequeNumber()).startsWith("TA-D3-"));
            assertThat(grid3).filteredOn(c -> c.getRowKind() == com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.MIXED)
                    .singleElement().satisfies(c -> {
                        assertThat(c.getAmount()).isEqualByComparingTo("13300");
                        assertThat(c.getNarration()).isEqualTo("Rent - 1st Installment | Admin");
                    });
        });
        UUID d2 = tx.execute(s -> {
            Map<String, Lease> byUnit = leasesByUnit();
            Lease d1 = byUnit.get("D1");
            assertThat(d1.getStatus()).as(job.getErrors()).isEqualTo(LeaseStatus.ACTIVE);
            assertThat(d1.getAcceptedChequeDifference()).isNull();
            List<Cheque> grid1 = cheques.findByLease_IdOrderBySeqNoAsc(d1.getId());
            assertThat(grid1).hasSize(5);
            assertThat(grid1).filteredOn(c -> "DEPOSIT-CHQ".equals(c.getChequeNumber())).singleElement()
                    .satisfies(c -> assertThat(c.getRowKind())
                            .isEqualTo(com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.DEPOSIT));
            assertThat(grid1).filteredOn(c -> "TA-D1-1".equals(c.getChequeNumber())).singleElement()
                    .satisfies(c -> {
                        assertThat(c.getRowKind()).isEqualTo(com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.RENT);
                        assertThat(c.getNarration()).isEqualTo("Rent - 1st Installment");
                    });

            Lease lease2 = byUnit.get("D2");
            assertThat(lease2.getStatus()).as(job.getErrors()).isEqualTo(LeaseStatus.ACTIVE);
            assertThat(lease2.getAcceptedChequeDifference()).isEqualByComparingTo("2600");
            List<Cheque> grid2 = cheques.findByLease_IdOrderBySeqNoAsc(lease2.getId());
            assertThat(kindTotal(grid2, com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.RENT))
                    .isEqualByComparingTo("62600");
            assertThat(grid2).filteredOn(c -> c.getRowKind() == com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.DEPOSIT)
                    .singleElement().satisfies(c -> {
                        assertThat(c.getAmount()).isEqualByComparingTo("5000");
                        assertThat(c.getChequeNumber()).as("generated, not a sheet row").isNull();
                    });
            assertTrialBalanceBalances();
            return lease2.getId();
        });
        assertThat(settlements.statement(d2).receivableBalance()).isEqualByComparingTo("-2600");
    }

    /**
     * A commercial lease: 5% VAT on the rent and on the admin fee, both in the cheques.
     * The fee's cheque carries the fee's VAT and the rent cheques the rent's.
     */
    @Test
    void vatOnRentAndOnTheAdminFee_bothInTheCheques_posts() throws Exception {
        Workbook wb = alWahaWorkbook(nextMonth());
        LocalDate start = nextMonth();
        addRow(wb.getSheet("Properties"), "Tower B", "", "DUBAI", "Test Street", "COMMERCIAL", "");
        addRow(wb.getSheet("Units"), "Tower B", "", "B1", "OFFICE", "2000", "100000");
        addRow(wb.getSheet("Renters"), "Test Tenant B1", "", "test-b1@example.com", "+971501234201");
        addRow(wb.getSheet("Leases"), "Tower B", "", "B1", "test-b1@example.com", start.toString(),
                start.plusYears(1).minusDays(1).toString(), "100000", "10000", "2", "CHEQUE", "", "", "1000", "",
                "", "", "", "", "CASH", today().toString(), "ACTIVE", "", "", "", "");
        int n = 1;
        for (String amount : List.of("1050", "52500", "52500")) {
            LocalDate d = start.plusMonths(n == 1 ? 0 : (n - 2) * 6L);
            addRow(wb.getSheet("Cheques"), "Tower B", "B1", "test-b1@example.com", String.valueOf(n), d.toString(),
                    d.toString(), "TB-B1-" + n, "FAB", amount, "CHEQUE", "302620122", "0101234567001");
            n++;
        }
        ImportJob job = runImport(wb);
        assertThat(job.getStatus()).as(job.getErrors()).isEqualTo("COMPLETED");
        tx.executeWithoutResult(s -> {
            Lease b1 = leasesByUnit().get("B1");
            assertThat(b1.getStatus()).as(job.getErrors()).isEqualTo(LeaseStatus.ACTIVE);
            assertThat(rentLine(b1).getNetAmount()).isEqualByComparingTo("100000");
            List<Cheque> grid = cheques.findByLease_IdOrderBySeqNoAsc(b1.getId());
            assertThat(grid.stream().map(Cheque::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add))
                    .as("105,000 rent + 1,050 fee + 10,000 cash deposit").isEqualByComparingTo("116050");
            assertThat(grid).filteredOn(c -> c.getRowKind() == com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.FEE)
                    .singleElement().satisfies(c -> assertThat(c.getAmount()).isEqualByComparingTo("1050"));
            assertTrialBalanceBalances();
        });
    }

    /** A Tower A contract: rent 60,000 in two terms, 5,000 deposit, the cheques of {@code amounts} from the start. */
    private static void coverLease(Workbook wb, LocalDate start, String unit, String rentVat, String depositMethod,
                                   String... amounts) {
        String email = "test-" + unit.toLowerCase() + "@example.com";
        addRow(wb.getSheet("Leases"), "Tower A", "", unit, email, start.toString(),
                start.plusYears(1).minusDays(1).toString(), "60000", "5000", "2", "CHEQUE", "", "", "1000", "",
                rentVat, "", "", "", depositMethod, today().toString(), "ACTIVE", "", "", "", "");
        int n = 1;
        LocalDate due = start;
        for (String amount : amounts) {
            addRow(wb.getSheet("Cheques"), "Tower A", unit, email, String.valueOf(n), due.toString(), due.toString(),
                    "TA-" + unit + "-" + n, "FAB", amount, "CHEQUE", "302620122", "0101234567001");
            // The deposit and fee cheques are dated at signing; the rent six months apart.
            if (n >= amounts.length - 1) due = due.plusMonths(6);
            n++;
        }
    }

    private Map<String, Lease> leasesByUnit() {
        return leases.findAll().stream()
                .filter(l -> tenantId.equals(l.getTenantId()))
                .collect(Collectors.toMap(l -> l.getUnit().getUnitNumber(), Function.identity()));
    }

    private LeaseLine rentLine(Lease lease) {
        return leaseLines.findByLease_IdOrderBySeqNoAsc(lease.getId()).stream()
                .filter(l -> "RENT".equals(l.getChargeType().getCode())).findFirst().orElseThrow();
    }

    private void assertTrialBalanceBalances() {
        List<TrialBalanceRowDTO> tb = ledger.trialBalance(LocalDate.of(2099, 1, 1), null);
        BigDecimal dr = tb.stream().map(TrialBalanceRowDTO::debit).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal cr = tb.stream().map(TrialBalanceRowDTO::credit).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(dr).isPositive();
        assertThat(dr).as("trial balance").isEqualByComparingTo(cr);
    }

    // ------------------------------------------------------------------

    private ImportJob runImport(Workbook wb) throws Exception {
        byte[] bytes;
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            wb.write(out);
            bytes = out.toByteArray();
        }
        ImportJob job = new ImportJob();
        job.setStatus("VALIDATING");
        job.setFileName("al-waha.xlsx");
        ImportJob saved = importJobs.save(job);
        importService.processImportAsync(bytes, saved, tenantId, admin);
        long deadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < deadline) {
            ImportJob current = importJobs.findById(saved.getId()).orElseThrow();
            if (Set.of("COMPLETED", "VALIDATION_FAILED", "FAILED").contains(current.getStatus())) {
                return current;
            }
            Thread.sleep(250);
        }
        throw new AssertionError("import did not finish");
    }

    /**
     * The Al Waha Towers clean workbook from the live walk (renters' addresses are
     * .invalid), re-dated so every tenancy starts on {@code start} and every
     * agreement is signed today: nothing is dated before today, so every ACTIVE
     * row is one the import may post (review C1).
     *
     * <p>Changeset 210 (9 Dec 2026 ruling): a cheque the import generates (deposit,
     * fees) has no routing or account number, so a lease with one cannot post. 101
     * pays its deposit by cheque and lands as a draft; 201 pays its deposit and fee in
     * cash, so it posts; 301 has no Cheques-sheet rows and is a draft.</p>
     */
    static Workbook alWahaWorkbook(LocalDate start) {
        String today = today().toString();
        String s0 = start.toString();
        String end = start.plusYears(1).minusDays(1).toString();
        Workbook wb = new XSSFWorkbook();
        rows(wb.createSheet("Properties"),
                new String[]{"PropertyName", "PropertyNameAr", "Emirate", "Address", "Type", "MakaniNumber"},
                new String[]{"Al Waha Towers", "أبراج الواحة", "DUBAI", "Al Nahda 2", "RESIDENTIAL", "31025-80417"});
        rows(wb.createSheet("Units"),
                new String[]{"PropertyName", "BuildingName", "UnitNumber", "UnitType", "SizeSqft", "ExpectedRent"},
                new String[]{"Al Waha Towers", "Tower 1", "101", "STUDIO", "480", "38000"},
                new String[]{"Al Waha Towers", "Tower 1", "102", "BHK1", "760", "52000"},
                new String[]{"Al Waha Towers", "Tower 1", "201", "BHK2", "1150", "72000"},
                new String[]{"Al Waha Towers", "Tower 1", "202", "BHK2", "1150", "72000"},
                new String[]{"Al Waha Towers", "Tower 1", "301", "BHK3", "1600", "98000"},
                new String[]{"Al Waha Towers", "Tower 1", "302", "BHK1", "760", "52000"});
        rows(wb.createSheet("Renters"),
                new String[]{"Name", "NameAr", "Email", "Phone"},
                new String[]{"Khalid Rahman", "", "khalid@alwaha-sim.invalid", "+971501230001"},
                new String[]{"Priya Nair", "", "priya@alwaha-sim.invalid", "+971501230002"},
                new String[]{"Yousef Al Hammadi", "", "yousef@alwaha-sim.invalid", "+971501230003"},
                new String[]{"Elena Petrova", "", "elena@alwaha-sim.invalid", "+971501230004"});
        rows(wb.createSheet("Leases"),
                LEASE_HEADERS,
                new String[]{"Al Waha Towers", "Tower 1", "101", "khalid@alwaha-sim.invalid", s0,
                        end, "38000", "3800", "4", "CHEQUE", "EJ-2026-AW101", "", "1000", "0", "", "", "",
                        "", "CHEQUE", today, "ACTIVE", "", "", "", ""},
                new String[]{"Al Waha Towers", "Tower 1", "201", "priya@alwaha-sim.invalid", s0,
                        end, "72000", "7200", "2", "CHEQUE", "EJ-2026-AW201", "", "1000", "0", "", "", "",
                        "", "CASH", today, "ACTIVE", "", "", "", ""},
                new String[]{"Al Waha Towers", "Tower 1", "301", "yousef@alwaha-sim.invalid", s0,
                        end, "", "9800", "12", "CHEQUE", "EJ-2026-AW301", "8166.67", "1000", "0", "", "",
                        "", "", "CHEQUE", today, "ACTIVE", "", "", "", ""},
                new String[]{"Al Waha Towers", "Tower 1", "102", "elena@alwaha-sim.invalid", s0,
                        end, "52000", "5200", "4", "CHEQUE", "", "", "1000", "0", "", "", "", "",
                        "BANK_TRANSFER", today, "DRAFT", "5000", "BD-AW-01", today, "Emirates NBD", "302620122", "0101234567001"});
        rows(wb.createSheet("Cheques"),
                new String[]{"PropertyName", "UnitNumber", "RenterEmail", "InstallmentNo", "DueDate",
                        "ChequeOrPaymentDate", "UniqueId", "Bank", "Amount", "Method", "RoutingNo", "AccountNo"},
                chq("101", "khalid", "1", start, "AW-CHQ-1001", "Mashreq", "9500"),
                chq("101", "khalid", "2", start.plusMonths(3), "AW-CHQ-1002", "Mashreq", "9500"),
                chq("101", "khalid", "3", start.plusMonths(6), "AW-CHQ-1003", "Mashreq", "9500"),
                chq("101", "khalid", "4", start.plusMonths(9), "AW-CHQ-1004", "Mashreq", "9500"),
                chq("201", "priya", "1", start, "AW-CHQ-2001", "FAB", "36000"),
                chq("201", "priya", "2", start.plusMonths(6), "AW-CHQ-2002", "FAB", "36000"));
        return wb;
    }

    private static final String[] LEASE_HEADERS = {"PropertyName", "BuildingName", "UnitNumber", "RenterEmail",
            "StartDate", "EndDate", "RentAmount", "DepositAmount", "PaymentTerms", "PaymentMethod", "EjariNumber",
            "MonthlyRent", "AdminFee", "ParkingRemoteFee", "RentVatApplicable", "AdminFeeVatApplicable",
            "SecurityDepositVatApplicable", "ParkingRemoteVatApplicable", "DepositPaymentMethod",
            "AgreementDate", "Status", "BookingDeposit_Amount", "BookingDeposit_Number",
            "BookingDeposit_Date", "BookingDeposit_Bank", "BookingDeposit_RoutingNo", "BookingDeposit_AccountNo"};

    /**
     * A second, COMMERCIAL property with one office let for 100,000 a year plus 5%
     * VAT: two sheet cheques of 52,500 and a 10,000 deposit.
     */
    private static void addCommercialLease(Workbook wb, LocalDate start) {
        addRow(wb.getSheet("Properties"), "Al Waha Offices", "", "DUBAI", "Al Nahda 2", "COMMERCIAL", "");
        addRow(wb.getSheet("Units"), "Al Waha Offices", "", "G01", "OFFICE", "2000", "100000");
        addRow(wb.getSheet("Renters"), "Sana Trading LLC", "", "sana@alwaha-sim.invalid", "+971501230005");
        addRow(wb.getSheet("Leases"), "Al Waha Offices", "", "G01", "sana@alwaha-sim.invalid", start.toString(),
                start.plusYears(1).minusDays(1).toString(), "100000", "10000", "2", "CHEQUE", "", "", "", "",
                "", "", "", "", "CASH", today().toString(), "ACTIVE", "", "", "", "");
        addRow(wb.getSheet("Cheques"), "Al Waha Offices", "G01", "sana@alwaha-sim.invalid", "1",
                start.toString(), start.toString(), "AWO-1", "FAB", "52500", "CHEQUE", "302620122", "0101234567001");
        addRow(wb.getSheet("Cheques"), "Al Waha Offices", "G01", "sana@alwaha-sim.invalid", "2",
                start.plusMonths(6).toString(), start.plusMonths(6).toString(), "AWO-2", "FAB", "52500", "CHEQUE", "302620122", "0101234567001");
    }

    private static void addRow(Sheet sheet, String... values) {
        Row row = sheet.createRow(sheet.getLastRowNum() + 1);
        for (int c = 0; c < values.length; c++) {
            row.createCell(c).setCellValue(values[c]);
        }
    }

    private static String[] chq(String unit, String who, String no, LocalDate date, String number, String bank,
                                String amount) {
        return new String[]{"Al Waha Towers", unit, who + "@alwaha-sim.invalid", no, date.toString(),
                date.toString(), number, bank, amount, "CHEQUE", "302620122", "0101234567001"};
    }

    private static void rows(Sheet sheet, String[]... values) {
        for (int r = 0; r < values.length; r++) {
            Row row = sheet.createRow(r);
            for (int c = 0; c < values[r].length; c++) {
                row.createCell(c).setCellValue(values[r][c]);
            }
        }
    }
}
