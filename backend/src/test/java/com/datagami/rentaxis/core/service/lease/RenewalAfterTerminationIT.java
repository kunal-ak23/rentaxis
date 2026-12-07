package com.datagami.rentaxis.core.service.lease;

import com.datagami.rentaxis.testsupport.ContractStep;

import com.datagami.rentaxis.api.dto.LeaseDTO;
import com.datagami.rentaxis.api.dto.lease.PostLeaseDryRunResponse;
import com.datagami.rentaxis.api.dto.lease.RenewLeaseRequest;
import com.datagami.rentaxis.api.dto.lease.TerminateLeaseRequest;
import com.datagami.rentaxis.api.dto.lease.TerminationPreviewDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.SettlementService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import com.datagami.rentaxis.domain.repository.UserRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.datagami.rentaxis.testsupport.LeaseTestFixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Break-it round 2 (contracts2) F1: a renewal drafted before its predecessor was
 * terminated must not post afterwards — posting it carried the leaving renter's
 * deposit onto a contract for a tenancy that had ended, and the terminated lease's
 * settlement could no longer refund it. Terminating a lease discards its unposted
 * renewal draft, and the termination preview says so first.
 */
@SpringBootTest
@org.springframework.test.context.event.RecordApplicationEvents
class RenewalAfterTerminationIT extends AbstractPostgresIT {

    @Autowired LeaseRenewalService renewal;
    @Autowired LeasePostingService posting;
    @Autowired LeaseTerminationService termination;
    @Autowired SettlementService settlements;
    @Autowired ChequeGenerationService cheques;
    @Autowired LeaseService leaseService;
    @Autowired LeaseRepository leaseRepo;
    @Autowired AccountService accountService;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired RenterRepository renterRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired PropertyService propertyService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired ChargeTypeService chargeTypeService;
    @Autowired TransactionTemplate tx;
    @Autowired org.springframework.test.context.event.ApplicationEvents appEvents;

    private LeaseTestFixtures fixtures;

    private static final LocalDate CONTRACT_DATE = LocalDate.of(2026, 9, 16);
    private static final LocalDate START = LocalDate.of(2026, 10, 2);
    private static final LocalDate END = LocalDate.of(2027, 10, 1);
    private static final LocalDate T = LocalDate.of(2027, 2, 15);

    private static final LocalDate RENEWAL_CONTRACT_DATE = LocalDate.of(2027, 9, 16);
    private static final LocalDate RENEWAL_START = LocalDate.of(2027, 10, 2);
    private static final LocalDate RENEWAL_END = LocalDate.of(2028, 10, 1);

    @BeforeEach
    void setUp() {
        fixtures = new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo,
                propertyService, accountService, propertyAccountService, chargeTypeService)
                .bootstrap()
                .withLeaseServices(leaseService, cheques, posting);
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    private UUID postedWithDeposit() {
        return fixtures.postedLease(CONTRACT_DATE, START, END,
                List.of(line("RENT", "60000"), line("SECURITY_DEPOSIT", "5000")), 4, null)
                .lease().getId();
    }

    private UUID renewalDraft(UUID predecessorId) {
        LeaseDTO s = renewal.renew(predecessorId,
                new RenewLeaseRequest(RENEWAL_CONTRACT_DATE, RENEWAL_START, RENEWAL_END, null, true));
        return s.getId();
    }

    private Lease reread(UUID id) {
        return tx.execute(s -> leaseRepo.findById(id).orElse(null));
    }

    private void setStatus(UUID leaseId, LeaseStatus status) {
        tx.executeWithoutResult(s -> {
            Lease lease = leaseRepo.findById(leaseId).orElseThrow();
            lease.setStatus(status);
            leaseRepo.save(lease);
        });
    }

    /**
     * The post guard on its own: a renewal whose predecessor has stopped being
     * renewable (here TERMINATED behind the draft's back) is refused by the post
     * and reported by the dry run with the same words, and nothing moves.
     */
    @Test
    void aRenewalWhosePredecessorWasTerminatedIsRefusedAtPostAndInTheDryRun() {
        UUID first = postedWithDeposit();
        UUID successor = renewalDraft(first);
        fixtures.generateGrid(successor, 4, RENEWAL_START);
        setStatus(first, LeaseStatus.TERMINATED);

        PostLeaseDryRunResponse dry = posting.dryRun(successor);
        assertThat(dry.ok()).isFalse();
        assertThat(dry.errors()).anySatisfy(e -> assertThat(e)
                .contains("TERMINATED").contains("can no longer be posted"));

        assertThatThrownBy(() -> posting.post(ContractStep.generated(successor)))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("TERMINATED");

        assertThat(reread(successor).getStatus()).isEqualTo(LeaseStatus.DRAFT);
        assertThat(reread(first).getStatus()).isEqualTo(LeaseStatus.TERMINATED);
    }

    /** RENEWED (a sibling renewal already posted) is not renewable either. */
    @Test
    void aSecondRenewalOfAnAlreadyRenewedLeaseIsRefused() {
        UUID first = postedWithDeposit();
        UUID successor = renewalDraft(first);
        fixtures.generateGrid(successor, 4, RENEWAL_START);
        setStatus(first, LeaseStatus.RENEWED);

        assertThatThrownBy(() -> posting.post(ContractStep.generated(successor)))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("RENEWED");
    }

    /** The happy path is untouched: an ACTIVE predecessor still renews and retires. */
    @Test
    void aRenewalOfAnActiveLeaseStillPosts() {
        UUID first = postedWithDeposit();
        UUID successor = renewalDraft(first);
        fixtures.generateGrid(successor, 4, RENEWAL_START);

        assertThat(posting.dryRun(successor).ok()).isTrue();
        posting.post(ContractStep.generated(successor));

        assertThat(reread(successor).getStatus()).isEqualTo(LeaseStatus.ACTIVE);
        assertThat(reread(first).getStatus()).isEqualTo(LeaseStatus.RENEWED);
    }

    /**
     * C09 end to end: renew, then terminate — the preview names the renewal draft
     * as discarded, terminate discards it, and the deposit stays on the terminated
     * lease for its settlement to refund.
     */
    @Test
    void terminatingDiscardsThePendingRenewalDraftAndKeepsTheDeposit() {
        UUID first = postedWithDeposit();
        UUID successor = renewalDraft(first);
        fixtures.generateGrid(successor, 4, RENEWAL_START);

        TerminationPreviewDTO preview = termination.preview(first, T);
        assertThat(preview.problems()).isEmpty();
        assertThat(preview.notices()).singleElement().satisfies(n -> assertThat(n)
                .contains("renewal draft").contains("02/10/2027").contains("will be discarded"));

        termination.terminate(first, new TerminateLeaseRequest(T, null, null, "Leaving early"), null);

        assertThat(reread(first).getStatus()).isEqualTo(LeaseStatus.TERMINATED);
        assertThat(reread(successor)).isNull();
        assertThatThrownBy(() -> posting.post(ContractStep.generated(successor))).isInstanceOf(NotFoundException.class);
        assertThat(tx.execute(s -> settlements.statement(first)).depositsHeld()).isEqualByComparingTo("5000");
        // A draft the renter never saw is not mentioned to them.
        assertThat(terminatedEmailPayload(first).withdrawnRenewalTerm()).isNull();
    }

    /**
     * Review A I2: a renewal already sent for signature (PENDING_SIGNATURE, here even
     * accepted by the renter) is withdrawn with the termination — nothing of it is on
     * the books, and left behind it could be neither posted nor deleted while the
     * renter could still accept it. The preview says so first, the history of the
     * terminated lease records it, and the renter can no longer reach it.
     */
    @Test
    void terminatingWithdrawsARenewalAwaitingSignature() {
        UUID first = postedWithDeposit();
        UUID successor = renewalDraft(first);
        fixtures.generateGrid(successor, 4, RENEWAL_START);
        tx.executeWithoutResult(s -> {
            Lease l = leaseRepo.findById(successor).orElseThrow();
            l.setStatus(LeaseStatus.PENDING_SIGNATURE);
            l.setRenterAcceptedAt(java.time.Instant.now());
            leaseRepo.save(l);
        });

        assertThat(termination.preview(first, T).notices()).singleElement().satisfies(n -> assertThat(n)
                .contains("awaiting the renter's signature").contains("02/10/2027").contains("will be withdrawn"));

        termination.terminate(first, new TerminateLeaseRequest(T, null, null, "Leaving early"), null);

        assertThat(reread(first).getStatus()).isEqualTo(LeaseStatus.TERMINATED);
        assertThat(reread(successor)).isNull();
        List<Lease> left = tx.execute(s -> leaseRepo.findByRenewedFromLeaseId(first));
        assertThat(left).isEmpty();
        assertThatThrownBy(() -> leaseService.acceptLease(successor, UUID.randomUUID()))
                .isInstanceOf(NotFoundException.class);
        assertThat(leaseService.getLeaseEvents(first)).anySatisfy(e -> assertThat(e.getNotes())
                .contains("Renewal for 02/10/2027").contains("awaiting the renter's signature")
                .contains("withdrawn on termination"));
        assertThat(tx.execute(s -> settlements.statement(first)).depositsHeld()).isEqualByComparingTo("5000");
        // Re-review N2: the renter's termination email says the renewal they were asked to sign is withdrawn.
        assertThat(terminatedEmailPayload(first).withdrawnRenewalTerm()).isEqualTo("02/10/2027 – 01/10/2028");
    }

    private com.datagami.rentaxis.core.email.event.payload.LeasePayload terminatedEmailPayload(UUID leaseId) {
        return appEvents.stream(com.datagami.rentaxis.core.email.event.EmailEvent.class)
                .filter(e -> e.getType() == com.datagami.rentaxis.core.email.EmailEventType.LEASE_TERMINATED)
                .map(e -> (com.datagami.rentaxis.core.email.event.payload.LeasePayload) e.getPayload())
                .filter(p -> p.leaseId().equals(leaseId))
                .findFirst().orElseThrow();
    }

    /** A lease with no renewal draft previews no notice. */
    @Test
    void noRenewalDraftNoNotice() {
        UUID first = postedWithDeposit();
        assertThat(termination.preview(first, T).notices()).isEmpty();
    }

    /** Once the renewal has posted the predecessor is RENEWED, and terminate refuses it as before (C12). */
    @Test
    void aPostedRenewalStillBlocksTermination() {
        UUID first = postedWithDeposit();
        UUID successor = renewalDraft(first);
        fixtures.generateGrid(successor, 4, RENEWAL_START);
        posting.post(ContractStep.generated(successor));

        assertThatThrownBy(() -> termination.terminate(first, new TerminateLeaseRequest(T, null, null, null), null))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("RENEWED");
        assertThat(reread(successor).getStatus()).isEqualTo(LeaseStatus.ACTIVE);
    }
}
