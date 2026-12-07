package com.datagami.rentaxis.core.service.lease;

import com.datagami.rentaxis.api.dto.cheque.ChequeDTO;
import com.datagami.rentaxis.api.dto.lease.PostLeaseDryRunResponse;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.ContractGenerationService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.enums.DocumentType;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.LeaseDocumentRepository;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Owner, 7 Dec 2026 (reported as a bug): a contract could be posted straight from DRAFT,
 * so it never showed Pending Signature. The manual flow is Draft → Generate contract →
 * Pending Signature → Post → Active:
 * <ul>
 *   <li>the post refuses a hand-drafted DRAFT ({@code lease.contractNotGenerated}) and
 *       writes nothing; its dry run is not ok and says why ({@code contractRequired});</li>
 *   <li>Generate contract refuses a lease with no cheque grid ({@code lease.contractNeedsGrid}),
 *       the dead end that sent people posting from Draft — a contract generated before its
 *       grid could not be posted;</li>
 *   <li>generated, the contract is Pending Signature and posts to ACTIVE;</li>
 *   <li>the portfolio import's door still posts a DRAFT. Renewals and transfer successors
 *       are pinned in {@code LeaseRenewalServiceIT} and {@code LeaseTransferIT}; the cut-over
 *       batches in the {@code ContractImport*IT}s, which post DRAFT contracts through
 *       {@code post(leaseId, batchId)}.</li>
 * </ul>
 */
@SpringBootTest
class PostRequiresGeneratedContractIT extends AbstractPostgresIT {

    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired RenterRepository renterRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired PropertyService propertyService;
    @Autowired AccountService accountService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired ChargeTypeService chargeTypeService;
    @Autowired LeaseService leaseService;
    @Autowired ChequeGenerationService chequeGeneration;
    @Autowired LeasePostingService posting;
    @Autowired ContractGenerationService contracts;
    @Autowired LeaseRepository leaseRepo;
    @Autowired LeaseDocumentRepository documents;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;

    private LeaseTestFixtures fx;

    private static final LocalDate CONTRACT = LocalDate.of(2026, 4, 20);
    private static final LocalDate START = LocalDate.of(2026, 5, 1);
    private static final LocalDate END = LocalDate.of(2027, 4, 30);

    @BeforeEach
    void setUp() {
        fx = new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo, propertyService, accountService,
                propertyAccountService, chargeTypeService)
                .bootstrap()
                .withLeaseServices(leaseService, chequeGeneration, posting);
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    /** A hand-drafted contract with a numbered grid that would otherwise post cleanly. */
    private UUID readyDraft() {
        UUID id = fx.draftLease(CONTRACT, START, END, List.of(line("RENT", "120000")));
        fx.generateGrid(id, 4, START);
        fx.numberGrid(id, LeaseTestFixtures.nextChequeBook());
        return id;
    }

    private Lease lease(UUID id) {
        return tx.execute(s -> leaseRepo.findById(id).orElseThrow());
    }

    private int journalsOn(UUID leaseId) {
        return jdbc.queryForObject("select count(*) from journal_entries where lease_id = ?", Integer.class, leaseId);
    }

    @Test
    void aHandDraftedDraftIsRefusedWithACodedMessageAndNothingIsWritten() {
        UUID id = readyDraft();

        assertThatThrownBy(() -> posting.post(id))
                .isInstanceOfSatisfying(BusinessRuleViolationException.class, e -> {
                    assertThat(e.getCode()).isEqualTo("lease.contractNotGenerated");
                    assertThat(e.getMessage()).isEqualTo("Generate the contract first: the contract goes to"
                            + " Pending Signature, and then it can be posted.");
                });
        // The other interactive overloads (the Post dialog's, with the version) refuse too.
        Long version = lease(id).getVersion();
        assertThatThrownBy(() -> posting.post(id, version, null))
                .isInstanceOfSatisfying(BusinessRuleViolationException.class,
                        e -> assertThat(e.getCode()).isEqualTo("lease.contractNotGenerated"));

        Lease after = lease(id);
        assertThat(after.getStatus()).isEqualTo(LeaseStatus.DRAFT);
        assertThat(after.getPostingJournalId()).isNull();
        assertThat(after.getPostedAt()).isNull();
        assertThat(journalsOn(id)).isZero();
    }

    @Test
    void theDryRunOfAHandDraftedDraftIsNotOkAndSaysTheContractIsRequired() {
        UUID id = readyDraft();

        PostLeaseDryRunResponse dry = posting.dryRun(id);

        assertThat(dry.contractRequired()).isTrue();
        assertThat(dry.ok()).isFalse();
        // Not a fault in the contract: the errors stay empty, so the wizard can offer Generate.
        assertThat(dry.errors()).isEmpty();
    }

    @Test
    void generatedTheContractIsPendingSignatureAndThenPostsToActive() {
        UUID id = readyDraft();

        tx.executeWithoutResult(s -> contracts.generateContract(id));
        assertThat(lease(id).getStatus()).isEqualTo(LeaseStatus.PENDING_SIGNATURE);
        PostLeaseDryRunResponse dry = posting.dryRun(id);
        assertThat(dry.contractRequired()).isFalse();
        assertThat(dry.ok()).isTrue();

        posting.post(id);

        Lease after = lease(id);
        assertThat(after.getStatus()).isEqualTo(LeaseStatus.ACTIVE);
        assertThat(after.getPostingJournalId()).isNotNull();
    }

    @Test
    void generateContractIsRefusedUntilTheLeaseHasAChequeGrid() {
        UUID id = fx.draftLease(CONTRACT, START, END, List.of(line("RENT", "120000")));

        assertThatThrownBy(() -> tx.executeWithoutResult(s -> contracts.generateContract(id)))
                .isInstanceOfSatisfying(BusinessRuleViolationException.class, e -> {
                    assertThat(e.getCode()).isEqualTo("lease.contractNeedsGrid");
                    assertThat(e.getMessage()).startsWith("Generate the cheque grid first");
                });
        assertThat(lease(id).getStatus()).isEqualTo(LeaseStatus.DRAFT);
        assertThat(lease(id).getContractNumber()).isNull();
        assertThat(documents.findByLeaseId(id).stream().filter(d -> d.getType() == DocumentType.CONTRACT)).isEmpty();

        // With its grid, the same draft generates.
        fx.generateGrid(id, 4, START);
        tx.executeWithoutResult(s -> contracts.generateContract(id));
        assertThat(lease(id).getStatus()).isEqualTo(LeaseStatus.PENDING_SIGNATURE);
    }

    @Test
    void thePortfolioImportDoorStillPostsADraft() {
        UUID id = fx.draftLease(CONTRACT, START, END, List.of(line("RENT", "120000")));
        List<ChequeDTO> grid = fx.unnumberedGrid(id, 4, START);

        posting.postForPortfolioImport(id, grid.stream().map(ChequeDTO::id).collect(Collectors.toSet()));

        assertThat(lease(id).getStatus()).isEqualTo(LeaseStatus.ACTIVE);
    }
}
