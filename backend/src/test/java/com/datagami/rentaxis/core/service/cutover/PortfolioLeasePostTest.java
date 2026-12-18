package com.datagami.rentaxis.core.service.cutover;

import com.datagami.rentaxis.api.dto.cheque.SettlementTargetDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.core.service.cheque.ChequeService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.enums.ChequeMode;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Kunal's ruling, 15 Dec 2026: where each row of a portfolio import's running tenancy
 * ends when the contract posts, and the draft a property with no bank to clear into
 * is left as.
 */
class PortfolioLeasePostTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 15);
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-15T08:00:00Z"), ZoneId.of("Asia/Dubai"));

    /**
     * Owner, 18 Dec 2026 (replacing the 15 Dec "taken as cleared"): a stated cheque dated
     * before today with no Status is DEPOSITED on its date, for bank reconciliation to
     * clear against the statement; cash and transfers are still received.
     */
    @Test
    void aStatedStatusWins_elseAStatedChequeDatedBeforeTodayIsDeposited_andCashIsReceived() {
        Cheque stated = cheque(ChequeMode.PDC, "2026-03-01", "2026-01-01");
        Cheque statedCleared = cheque(ChequeMode.PDC, "2026-03-01", "2026-01-01");
        Cheque byDate = cheque(ChequeMode.PDC, "2026-03-01", "2026-01-01");
        Cheque byDateTransfer = cheque(ChequeMode.TRANSFER, "2026-03-01", "2026-01-01");
        Cheque today = cheque(ChequeMode.PDC, "2026-12-15", "2026-01-01");
        Cheque generatedPdc = cheque(ChequeMode.PDC, "2026-01-01", "2026-01-01");
        Cheque generatedCash = cheque(ChequeMode.CASH, "2026-01-01", "2026-01-01");
        var said = new ContractImportLeasePoster.PortfolioStatuses(
                Map.of(stated.getId(), ChequeStatus.BOUNCED, statedCleared.getId(), ChequeStatus.CLEARED),
                Set.of(stated.getId(), byDate.getId(), byDateTransfer.getId(), today.getId()));

        assertThat(ContractImportLeasePoster.portfolioTarget(stated, said, TODAY)).isEqualTo(ChequeStatus.BOUNCED);
        assertThat(ContractImportLeasePoster.portfolioTarget(statedCleared, said, TODAY)).isEqualTo(ChequeStatus.CLEARED);
        assertThat(ContractImportLeasePoster.portfolioTarget(byDate, said, TODAY)).isEqualTo(ChequeStatus.DEPOSITED);
        assertThat(ContractImportLeasePoster.portfolioTarget(byDateTransfer, said, TODAY)).isEqualTo(ChequeStatus.CLEARED);
        assertThat(ContractImportLeasePoster.portfolioTarget(today, said, TODAY)).isEqualTo(ChequeStatus.REGISTERED);
        // A cheque the import generated has no number: nobody said it was banked.
        assertThat(ContractImportLeasePoster.portfolioTarget(generatedPdc, said, TODAY)).isEqualTo(ChequeStatus.REGISTERED);
        assertThat(ContractImportLeasePoster.portfolioTarget(generatedCash, said, TODAY)).isEqualTo(ChequeStatus.CLEARED);
    }

    @Test
    void aDepositIsDatedTheChequesOwnDate_neverAfterToday() {
        // Booked after its date: the deposit may still be on the cheque's date (it posts nothing).
        assertThat(ContractImportLeasePoster.depositDate(cheque(ChequeMode.PDC, "2026-01-01", "2026-02-10"), TODAY))
                .isEqualTo(LocalDate.of(2026, 1, 1));
        assertThat(ContractImportLeasePoster.depositDate(cheque(ChequeMode.PDC, "2027-01-01", "2026-02-10"), TODAY))
                .isEqualTo(TODAY);
    }

    @Test
    void aTransitionIsDatedTheRowsDate_notBeforeItWasBooked_neverAfterToday() {
        assertThat(ContractImportLeasePoster.portfolioDate(cheque(ChequeMode.PDC, "2026-03-01", "2026-01-01"), TODAY))
                .isEqualTo(LocalDate.of(2026, 3, 1));
        assertThat(ContractImportLeasePoster.portfolioDate(cheque(ChequeMode.PDC, "2026-01-01", "2026-02-10"), TODAY))
                .isEqualTo(LocalDate.of(2026, 2, 10));
        assertThat(ContractImportLeasePoster.portfolioDate(cheque(ChequeMode.PDC, "2027-01-01", "2026-02-10"), TODAY))
                .isEqualTo(TODAY);
    }

    @Test
    void aPropertyWithNoBankToClearInto_leavesTheContractADraftAndSaysWhy() {
        LeaseRepository leases = mock(LeaseRepository.class);
        ChequeRepository cheques = mock(ChequeRepository.class);
        LeasePostingService posting = mock(LeasePostingService.class);
        ChequeService chequeService = mock(ChequeService.class);
        ContractImportLeasePoster poster = new ContractImportLeasePoster(leases, cheques, posting, chequeService,
                null, CLOCK, null, null, null, null);
        Lease lease = new Lease();
        lease.setId(UUID.randomUUID());
        lease.setStatus(LeaseStatus.DRAFT);
        Cheque first = cheque(ChequeMode.PDC, "2026-03-01", "2026-01-01");
        Cheque second = cheque(ChequeMode.PDC, "2026-06-01", "2026-01-01");
        when(leases.findByIdScopedToTenant(lease.getId())).thenReturn(Optional.of(lease));
        when(cheques.findByLease_IdOrderBySeqNoAsc(lease.getId())).thenReturn(List.of(first, second));
        when(chequeService.settlementTarget(first.getId())).thenReturn(new SettlementTargetDTO(null, List.of()));

        assertThatThrownBy(() -> poster.postPortfolioLease(lease.getId(), Set.of(),
                new ContractImportLeasePoster.PortfolioStatuses(Map.of(), Set.of(first.getId(), second.getId()))))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessage("2 cheques would be deposited or cleared at import, but this property has no bank account"
                        + " to bank them into. Set up a bank account for it (Bank reconciliation), or mark those rows"
                        + " IN_HAND in the Cheques sheet's Status column, then post the contract.");
        verifyNoInteractions(posting);
    }

    /**
     * Review r1 (#559): a row the sheet says is DEPOSITED needs a bank as much as one it
     * says is CLEARED. With none, the contract stays a draft and says so; nothing is
     * deposited into no bank.
     */
    @Test
    void aStatedDepositedRow_onAPropertyWithNoBank_leavesTheContractADraft() {
        LeaseRepository leases = mock(LeaseRepository.class);
        ChequeRepository cheques = mock(ChequeRepository.class);
        LeasePostingService posting = mock(LeasePostingService.class);
        ChequeService chequeService = mock(ChequeService.class);
        ContractImportLeasePoster poster = new ContractImportLeasePoster(leases, cheques, posting, chequeService,
                null, CLOCK, null, null, null, null);
        Lease lease = new Lease();
        lease.setId(UUID.randomUUID());
        lease.setStatus(LeaseStatus.DRAFT);
        // Dated after today, so only the sheet's word banks it.
        Cheque deposited = cheque(ChequeMode.PDC, "2027-02-01", "2026-01-01");
        Cheque held = cheque(ChequeMode.PDC, "2027-05-01", "2026-01-01");
        when(leases.findByIdScopedToTenant(lease.getId())).thenReturn(Optional.of(lease));
        when(cheques.findByLease_IdOrderBySeqNoAsc(lease.getId())).thenReturn(List.of(deposited, held));
        when(chequeService.settlementTarget(deposited.getId())).thenReturn(new SettlementTargetDTO(null, List.of()));

        assertThatThrownBy(() -> poster.postPortfolioLease(lease.getId(), Set.of(),
                new ContractImportLeasePoster.PortfolioStatuses(Map.of(deposited.getId(), ChequeStatus.DEPOSITED),
                        Set.of())))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageStartingWith("1 cheque would be deposited or cleared at import, but this property has no"
                        + " bank account");
        verifyNoInteractions(posting);
    }

    private static Cheque cheque(ChequeMode mode, String date, String booked) {
        Cheque c = new Cheque();
        c.setId(UUID.randomUUID());
        c.setMode(mode);
        c.setChequeDate(LocalDate.parse(date));
        c.setPostingDate(LocalDate.parse(booked));
        return c;
    }
}
