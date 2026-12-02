package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.CreateLeaseDTO;
import com.datagami.rentaxis.api.dto.LeaseDTO;
import com.datagami.rentaxis.api.dto.lease.RenewLeaseRequest;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.core.service.ContractAddendumService.UpdateRequest;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.service.lease.LeaseRenewalService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.ContractAddendumSettings.Clause;
import com.datagami.rentaxis.domain.entity.Lease;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Client meeting 1 Dec 2026 (plan items 1d, 1e, 1g): a contract's free grace
 * period. A 13-month term, 1 Jan 2027 – 31 Jan 2028, with January 2028 free. The
 * dates are contract text only; they must lie inside the term, come as a pair, and
 * not be copied by a renewal. The contract prints them, and its addendum prints
 * the organisation's grace clause only when the contract asks for it.
 */
@SpringBootTest
class ContractGracePeriodIT extends AbstractPostgresIT {

    @Autowired LeaseService leaseService;
    @Autowired LeaseRenewalService renewal;
    @Autowired LeasePostingService posting;
    @Autowired ChequeGenerationService cheques;
    @Autowired ContractGenerationService contracts;
    @Autowired ContractAddendumService addendum;
    @Autowired AccountService accountService;
    @Autowired LeaseRepository leaseRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired RenterRepository renterRepo;
    @Autowired PropertyService propertyService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired ChargeTypeService chargeTypeService;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;

    private static final LocalDate CONTRACT_DATE = LocalDate.of(2026, 12, 15);
    private static final LocalDate START = LocalDate.of(2027, 1, 1);
    private static final LocalDate END = LocalDate.of(2028, 1, 31);
    private static final LocalDate GRACE_START = LocalDate.of(2028, 1, 1);
    private static final LocalDate GRACE_END = LocalDate.of(2028, 1, 31);

    private LeaseTestFixtures fixtures;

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

    // ---- validation -------------------------------------------------------

    @Test
    void graceInsideTheTermIsSavedAndReadBack() {
        LeaseDTO saved = leaseService.createDraftLease(dto(GRACE_START, GRACE_END, true));
        assertThat(saved.getGraceStartDate()).isEqualTo(GRACE_START);
        assertThat(saved.getGraceEndDate()).isEqualTo(GRACE_END);
        assertThat(saved.getGraceClauseInAddendum()).isTrue();
        // No accounting change: the term and its day count are the whole 13 months.
        assertThat(saved.getTotalDays()).isEqualTo(396);
    }

    @Test
    void oneDateAloneIsRefused() {
        assertThatThrownBy(() -> leaseService.createDraftLease(dto(GRACE_START, null, false)))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("both");
        assertThatThrownBy(() -> leaseService.createDraftLease(dto(null, GRACE_END, false)))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("both");
    }

    @Test
    void startAfterEndIsRefused() {
        assertThatThrownBy(() -> leaseService.createDraftLease(dto(GRACE_END, GRACE_START, false)))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("before it starts");
    }

    @Test
    void graceOutsideTheTermIsRefused() {
        assertThatThrownBy(() -> leaseService.createDraftLease(dto(GRACE_START, END.plusDays(1), false)))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("inside the contract term");
        assertThatThrownBy(() -> leaseService.createDraftLease(dto(START.minusDays(1), START.plusDays(5), false)))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("inside the contract term");
    }

    @Test
    void editingTheTermSoTheGraceFallsOutsideIsRefusedAndTheClauseNeedsTheDates() {
        UUID id = leaseService.createDraftLease(dto(GRACE_START, GRACE_END, true)).getId();

        CreateLeaseDTO shorter = dto(GRACE_START, GRACE_END, true);
        shorter.setEndDate(LocalDate.of(2027, 12, 31));
        assertThatThrownBy(() -> leaseService.updateDraftLease(id, shorter))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("inside the contract term");

        // Clearing the dates clears the clause too, even when the tick is still sent.
        LeaseDTO cleared = leaseService.updateDraftLease(id, dto(null, null, true));
        assertThat(cleared.getGraceStartDate()).isNull();
        assertThat(cleared.getGraceEndDate()).isNull();
        assertThat(cleared.getGraceClauseInAddendum()).isFalse();
    }

    // ---- renewal ----------------------------------------------------------

    @Test
    void aRenewalDoesNotCopyTheGraceDates() {
        UUID firstId = fixtures.postedLease(CONTRACT_DATE, START, END,
                List.of(line("RENT", "65000")), 4, null).lease().getId();
        jdbc.update("update leases set grace_start_date = ?, grace_end_date = ?, grace_clause_in_addendum = true"
                + " where id = ?", GRACE_START, GRACE_END, firstId);

        LeaseDTO successor = renewal.renew(firstId, new RenewLeaseRequest(
                LocalDate.of(2027, 6, 1), END.plusDays(1), END.plusYears(1), null, false));

        assertThat(successor.getGraceStartDate()).isNull();
        assertThat(successor.getGraceEndDate()).isNull();
        assertThat(successor.getGraceClauseInAddendum()).isFalse();
    }

    // ---- the contract -----------------------------------------------------

    @Test
    void theContractPrintsTheGraceAndTheClauseOnlyWhenTicked() {
        UUID plain = leaseService.createDraftLease(dto(null, null, false)).getId();
        String noGrace = render(plain);
        assertThat(noGrace).doesNotContain("Grace Period").doesNotContain("Grace period")
                .doesNotContain("applies to this contract only");

        UUID datesOnly = leaseService.createDraftLease(onNewUnit(dto(GRACE_START, GRACE_END, false))).getId();
        String withDates = render(datesOnly);
        assertThat(withDates).contains("Grace Period: From").contains("01 Jan 2028").contains("31 Jan 2028")
                .contains("فترة السماح")
                .contains("Grace period from 01 Jan 2028 to 31 Jan 2028")
                .doesNotContain("applies to this contract only");

        UUID ticked = leaseService.createDraftLease(onNewUnit(dto(GRACE_START, GRACE_END, true))).getId();
        String withClause = render(ticked);
        assertThat(withClause)
                .contains("<span class=\"num\">54.</span> The grace period from 01 Jan 2028 to 31 Jan 2028"
                        + " applies to this contract only.")
                .contains("<span class=\"num\">.54</span> تسري فترة السماح من 01/01/2028 إلى 31/01/2028");
        // The built-in terms are untouched: 53 clauses, then the grace clause.
        assertThat(withClause).contains("<span class=\"num\">53.</span>");
        assertThat(withClause).doesNotContain("<span class=\"num\">55.</span>");
    }

    @Test
    void theRenderedPdfCarriesTheGraceLineAndClause() throws Exception {
        UUID ticked = leaseService.createDraftLease(dto(GRACE_START, GRACE_END, true)).getId();
        byte[] pdf = contracts.previewContract(ticked);
        String text;
        try (var doc = org.apache.pdfbox.Loader.loadPDF(pdf)) {
            text = new org.apache.pdfbox.text.PDFTextStripper().getText(doc).replaceAll("\\s+", " ");
        }
        assertThat(text).contains("Grace Period: From").contains("Grace period from 01 Jan 2028 to 31 Jan 2028")
                .contains("applies to this contract only");
    }

    @Test
    void anOrganisationsOwnAddendumAndGraceClausePrintEscaped() {
        addendum.update(new UpdateRequest(
                List.of(new Clause("First <b>bold</b> clause", "البند الأول"),
                        new Clause("Second clause", "البند الثاني")),
                "Free from {start} until {end} & not renewed.", "مجاني من {start} إلى {end}."));

        UUID id = leaseService.createDraftLease(dto(GRACE_START, GRACE_END, true)).getId();
        String html = render(id);

        assertThat(html).contains("<span class=\"num\">1.</span> First &lt;b&gt;bold&lt;/b&gt; clause")
                .contains("<span class=\"num\">2.</span> Second clause")
                .contains("<span class=\"num\">3.</span> Free from 01 Jan 2028 until 31 Jan 2028 &amp; not renewed.")
                .contains("مجاني من 01/01/2028 إلى 31/01/2028.")
                .doesNotContain("<b>bold</b>")
                .doesNotContain("<span class=\"num\">4.</span>")
                // The built-in clause 1 (VAT) is gone with the rest of the built-in terms.
                .doesNotContain("solely liable for the payment of VAT");

        // Reset: the built-in terms print again.
        addendum.reset();
        assertThat(render(id)).contains("solely liable for the payment of VAT")
                .contains("<span class=\"num\">54.</span> The grace period from");
    }

    @Test
    void anOrganisationThatNeverEditedPrintsTheBuiltInTermsExactly() {
        UUID id = leaseService.createDraftLease(dto(null, null, false)).getId();
        String html = render(id);
        String builtIn = ContractGenerationService.buildTermsTable(
                resource("templates/contract-terms-en.html"), resource("templates/contract-terms-ar.html"));
        assertThat(html).contains(builtIn);
    }

    // ---- helpers ----------------------------------------------------------

    private String render(UUID leaseId) {
        return tx.execute(s -> {
            Lease lease = leaseRepo.findById(leaseId).orElseThrow();
            return contracts.renderContractHtml(lease, "T-1");
        });
    }

    private static String resource(String path) {
        try {
            return new String(new org.springframework.core.io.ClassPathResource(path).getInputStream().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private CreateLeaseDTO onNewUnit(CreateLeaseDTO dto) {
        dto.setUnitId(fixtures.createUnit(fixtures.property(), "G-" + UUID.randomUUID().toString().substring(0, 6)).getId());
        return dto;
    }

    private CreateLeaseDTO dto(LocalDate graceStart, LocalDate graceEnd, boolean clause) {
        CreateLeaseDTO dto = fixtures.draftDto(START, END, List.of(line("RENT", "65000")));
        dto.setContractDate(CONTRACT_DATE);
        dto.setGraceStartDate(graceStart);
        dto.setGraceEndDate(graceEnd);
        dto.setGraceClauseInAddendum(clause);
        return dto;
    }
}
