package com.datagami.rentaxis.core.service.lease;

import com.datagami.rentaxis.testsupport.ContractStep;

import com.datagami.rentaxis.api.dto.LeaseDTO;
import com.datagami.rentaxis.api.dto.RentCollectionSettingsDTO;
import com.datagami.rentaxis.api.dto.lease.LeaseLineDTO;
import com.datagami.rentaxis.api.dto.lease.LeaseLineInput;
import com.datagami.rentaxis.api.dto.lease.PostLeaseResponse;
import com.datagami.rentaxis.api.dto.lease.RenewLeaseRequest;
import com.datagami.rentaxis.api.dto.lease.RenewLeaseRequest.RentChange;
import com.datagami.rentaxis.api.dto.lease.RenewalPreviewDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.ContractGenerationService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.RentCollectionSettingsService;
import com.datagami.rentaxis.core.service.ledger.AccountResolver;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.JournalLine;
import com.datagami.rentaxis.domain.entity.enums.AccountRole;
import com.datagami.rentaxis.domain.repository.JournalLineRepository;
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

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Renewal terms (spec 2026-09-24 §4a escalation, §4c one-off skip, §4d renewal
 * charges). Ahmed's lease: 85,000 of rent less a 5,000 discount (he pays 80,000) and a 1,500 admin
 * fee over 02/10/2026 → 01/10/2027, renewed for the next 12 months.
 */
@SpringBootTest
class RenewalTermsIT extends AbstractPostgresIT {

    @Autowired LeaseRenewalService renewal;
    @Autowired LeasePostingService posting;
    @Autowired ChequeGenerationService chequeGeneration;
    @Autowired LeaseService leaseService;
    @Autowired ContractGenerationService contracts;
    @Autowired RentCollectionSettingsService rentSettings;
    @Autowired AccountResolver resolver;
    @Autowired AccountService accountService;
    @Autowired PropertyService propertyService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired ChargeTypeService chargeTypeService;
    @Autowired LeaseRepository leaseRepo;
    @Autowired JournalLineRepository journalLines;
    @Autowired UnitRepository unitRepo;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired RenterRepository renterRepo;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;

    private LeaseTestFixtures fixtures;

    private static final LocalDate CONTRACT = LocalDate.of(2026, 9, 16);
    private static final LocalDate START = LocalDate.of(2026, 10, 2);
    private static final LocalDate END = LocalDate.of(2027, 10, 1);
    private static final LocalDate R_CONTRACT = LocalDate.of(2027, 9, 16);
    private static final LocalDate R_START = LocalDate.of(2027, 10, 2);
    private static final LocalDate R_END = LocalDate.of(2028, 10, 1);

    @BeforeEach
    void setUp() {
        fixtures = new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo,
                propertyService, accountService, propertyAccountService, chargeTypeService)
                .bootstrap()
                .withLeaseServices(leaseService, chequeGeneration, posting);
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    private UUID ahmed() {
        return fixtures.postedLease(CONTRACT, START, END,
                List.of(line("RENT", "85000", "5000"), line("ADMIN_FEE", "1500")), 4, null).lease().getId();
    }

    private static RenewLeaseRequest request(RentChange change, String ejari, List<LeaseLineInput> extra) {
        return new RenewLeaseRequest(R_CONTRACT, R_START, R_END, null, false, change, ejari, extra);
    }

    private static RentChange percent(String p) {
        return new RentChange(RentChange.Mode.PERCENT, new BigDecimal(p), null);
    }

    private List<LeaseLineDTO> lines(UUID leaseId) {
        return tx.execute(s -> leaseService.getLines(leaseId));
    }

    @Test
    void eightPercentIsMeasuredOnWhatTheRenterPays() {
        UUID first = ahmed();
        LeaseDTO successor = renewal.renew(first, request(percent("8"), null, null));

        List<LeaseLineDTO> copied = lines(successor.getId());
        assertThat(copied).extracting(LeaseLineDTO::chargeTypeCode).containsExactly("RENT");
        // PR #358 R1 P2-3: net to net — 80,000 × 1.08 = 86,400; the discount does not renew.
        assertThat(copied.get(0).grossAmount()).isEqualByComparingTo("86400");
        assertThat(copied.get(0).discountAmount()).isEqualByComparingTo("0");
        assertThat(copied.get(0).netAmount()).isEqualByComparingTo("86400");
        assertThat(successor.getRenewalPreviousRent()).isEqualByComparingTo("80000");
        assertThat(successor.getRenewalChangePercent()).isEqualByComparingTo("8.000");
        assertThat(successor.getSkippedOneOffLines()).extracting(LeaseLineDTO::chargeTypeCode).containsExactly("ADMIN_FEE");

        // Read back from the database, and printed on the contract in both languages.
        LeaseDTO reread = tx.execute(s -> leaseService.getLeaseById(successor.getId()));
        assertThat(reread.getRenewalPreviousRent()).isEqualByComparingTo("80000");
        String rows = tx.execute(s -> contracts.buildSection3Rows(leaseRepo.findById(successor.getId()).orElseThrow()));
        assertThat(rows).contains("Rent revised from AED 80,000.00 to AED 86,400.00 (+8.00%)")
                .contains("تم تعديل الإيجار");
    }

    @Test
    void aPercentageRoundsToWholeDirhams() {
        UUID first = ahmed();
        // 80,000 × 1.0333333 = 82,666.664 → 82,667
        LeaseDTO successor = renewal.renew(first, request(percent("3.33333"), null, null));
        assertThat(lines(successor.getId()).get(0).grossAmount()).isEqualByComparingTo("82667");
    }

    /**
     * #99 R1: after a three-month extension the lease runs 15 months, but its contract
     * rent still prices 12. A 12-month renewal is a like-for-like percentage (80,000 ×
     * 1.08); a 15-month one would stretch a year's rent over 15 months and is refused.
     */
    @Test
    void aPercentageAfterAnExtensionIsMeasuredAgainstTheContractRentsTerm() {
        UUID first = ahmed();
        LocalDate extendedEnd = LocalDate.of(2027, 12, 31);
        renewal.extend(first, new com.datagami.rentaxis.api.dto.lease.ExtendLeaseRequest(extendedEnd,
                LocalDate.of(2027, 9, 20), List.of(line("RENT", "20000")),
                List.of(LeaseTestFixtures.chequeRow("20000", LocalDate.of(2027, 10, 2)))));
        LocalDate contract = R_CONTRACT;
        LocalDate start = extendedEnd.plusDays(1);
        assertThatThrownBy(() -> renewal.renew(first, new RenewLeaseRequest(contract, start, LocalDate.of(2029, 3, 31),
                null, false, percent("8"), null, null)))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("term length changed");
        LeaseDTO successor = renewal.renew(first, new RenewLeaseRequest(contract, start, LocalDate.of(2028, 12, 31),
                null, false, percent("8"), null, null));
        assertThat(lines(successor.getId()).get(0).grossAmount()).isEqualByComparingTo("86400");
    }

    @Test
    void aPercentageIsRefusedWhenTheTermLengthChanges() {
        UUID first = ahmed();
        assertThatThrownBy(() -> renewal.renew(first,
                new RenewLeaseRequest(R_CONTRACT, R_START, R_END.plusMonths(6), null, false, percent("8"), null, null)))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("term length changed");
        // …but an exact amount is fine.
        LeaseDTO successor = renewal.renew(first, new RenewLeaseRequest(R_CONTRACT, R_START, R_END.plusMonths(6), null,
                false, new RentChange(RentChange.Mode.AMOUNT, null, new BigDecimal("130000")), null, null));
        assertThat(lines(successor.getId()).get(0).grossAmount()).isEqualByComparingTo("130000");
        assertThat(successor.getRenewalChangePercent()).isEqualByComparingTo("62.500");
    }

    @Test
    void aRenewalFeeIsChargedOnTheSuccessorAndNotCopiedByTheNextRenewal() {
        UUID first = ahmed();
        LeaseDTO successor = renewal.renew(first, request(null, "EJ-2027-777",
                List.of(line("RENEWAL_FEE", "1050"), line("SECURITY_DEPOSIT", "5000"))));
        assertThat(lines(successor.getId())).extracting(LeaseLineDTO::chargeTypeCode)
                .containsExactly("RENT", "RENEWAL_FEE", "SECURITY_DEPOSIT");
        assertThat(successor.getEjariNumber()).isEqualTo("EJ-2027-777");
        // Mode NONE: no revision recorded.
        assertThat(successor.getRenewalPreviousRent()).isNull();

        fixtures.generateGrid(successor.getId(), 4, R_START);
        PostLeaseResponse posted = posting.post(ContractStep.generated(successor.getId()));
        List<JournalLine> tco = tx.execute(s -> journalLines.findByEntry_IdOrderByLineNoAsc(posted.tcoJournalId()));
        UUID adminFeeLeaf = tx.execute(s -> resolver.resolve(AccountRole.ADMIN_FEE, fixtures.property().getId()).getId());
        assertThat(tco.stream().filter(l -> adminFeeLeaf.equals(l.getAccountId()))
                .map(JournalLine::getCredit).reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo("1050");

        // Contract date: at most a year ahead (break-it R4 money4 F2), so today's
        // renewal contract date rather than one a year before the third term.
        LeaseDTO third = renewal.renew(successor.getId(), new RenewLeaseRequest(R_CONTRACT,
                LocalDate.of(2028, 10, 2), LocalDate.of(2029, 10, 1), null, true));
        assertThat(third.getSkippedOneOffLines()).extracting(LeaseLineDTO::chargeTypeCode).containsExactly("RENEWAL_FEE");
    }

    @Test
    void aBlankEjariLeavesTheFollowUpOnTheDraftsHistory() {
        UUID first = ahmed();
        LeaseDTO successor = renewal.renew(first, request(null, "  ", null));
        assertThat(successor.getEjariNumber()).isNull();
        assertThat(jdbc.queryForList("select notes from lease_events where lease_id = ?", String.class, successor.getId()))
                .anyMatch(n -> n != null && n.contains("Ejari registration pending"));
    }

    @Test
    void thePreviewShowsTheChangeTheSkippedOneOffsAndTheNotice() {
        UUID first = ahmed();
        RentCollectionSettingsDTO settings = new RentCollectionSettingsDTO();
        settings.setRenewalIncreaseWarnPercent(new BigDecimal("5"));
        rentSettings.saveSettings(fixtures.property().getId(), settings);

        RenewalPreviewDTO preview = renewal.preview(first, request(percent("8"), null, null));
        assertThat(preview.baseRent()).isEqualByComparingTo("80000");
        assertThat(preview.newRent()).isEqualByComparingTo("86400");
        assertThat(preview.droppedDiscount()).isEqualByComparingTo("5000");
        assertThat(preview.changePercent()).isEqualByComparingTo("8");
        assertThat(preview.warnPercent()).isEqualByComparingTo("5");
        assertThat(preview.exceedsWarn()).isTrue();
        assertThat(preview.copiedLines()).extracting(RenewalPreviewDTO.Line::chargeTypeCode).containsExactly("RENT");
        assertThat(preview.skippedOneOffLines()).extracting(LeaseLineDTO::chargeTypeCode).containsExactly("ADMIN_FEE");
        // Nothing was written.
        assertThat(leaseRepo.findByRenewedFromLeaseId(first)).isEmpty();

        assertThat(renewal.preview(first, request(percent("4"), null, null)).exceedsWarn()).isFalse();
    }

    /**
     * PR #509 R2 #5: the notice threshold is a yearly increase, so when the term length
     * changes it is measured on annual rents. Base 80,000 a year; threshold 5%.
     * Six months (183 days) at 43,000 is 85,765.03 a year, +7.21%: it warns, though the
     * headline reads −46.25%. Fifteen months (458 days) at 100,000 is 79,694.32 a year,
     * −0.38%: it does not, though the headline reads +25%. The stored change stays headline.
     */
    @Test
    void theNoticeIsMeasuredOnAnnualRentsWhenTheTermLengthChanges() {
        UUID first = ahmed();
        RentCollectionSettingsDTO settings = new RentCollectionSettingsDTO();
        settings.setRenewalIncreaseWarnPercent(new BigDecimal("5"));
        rentSettings.saveSettings(fixtures.property().getId(), settings);

        RenewalPreviewDTO sixMonths = renewal.preview(first, new RenewLeaseRequest(R_CONTRACT, R_START,
                LocalDate.of(2028, 4, 1), null, false, amount("43000"), null, null));
        assertThat(sixMonths.changePercent()).isEqualByComparingTo("-46.25");
        assertThat(sixMonths.annualChangePercent()).isEqualByComparingTo("7.21");
        assertThat(sixMonths.exceedsWarn()).isTrue();

        RenewalPreviewDTO fifteenMonths = renewal.preview(first, new RenewLeaseRequest(R_CONTRACT, R_START,
                LocalDate.of(2029, 1, 1), null, false, amount("100000"), null, null));
        assertThat(fifteenMonths.changePercent()).isEqualByComparingTo("25");
        assertThat(fifteenMonths.annualChangePercent()).isEqualByComparingTo("-0.38");
        assertThat(fifteenMonths.exceedsWarn()).isFalse();

        // A full year is unchanged: headline to headline (+7.5% warns, +4% does not).
        assertThat(renewal.preview(first, request(amount("86000"), null, null)).exceedsWarn()).isTrue();
        assertThat(renewal.preview(first, request(amount("83200"), null, null)).exceedsWarn()).isFalse();
    }

    private static RentChange amount(String a) {
        return new RentChange(RentChange.Mode.AMOUNT, null, new BigDecimal(a));
    }

    /**
     * PR #358 R1 P2-3: "no change" keeps what the renter pays. The headline becomes
     * 80,000 with no discount, the preview names the 5,000 discount that does not
     * renew, and nothing reads as an increase.
     */
    @Test
    void noChangeKeepsWhatTheRenterPaysAndNamesTheDroppedDiscount() {
        UUID first = ahmed();
        RentCollectionSettingsDTO settings = new RentCollectionSettingsDTO();
        settings.setRenewalIncreaseWarnPercent(new BigDecimal("5"));
        rentSettings.saveSettings(fixtures.property().getId(), settings);

        RenewalPreviewDTO preview = renewal.preview(first, request(null, null, null));
        assertThat(preview.baseRent()).isEqualByComparingTo("80000");
        assertThat(preview.newRent()).isEqualByComparingTo("80000");
        assertThat(preview.changePercent()).isNull();
        assertThat(preview.droppedDiscount()).isEqualByComparingTo("5000");
        assertThat(preview.exceedsWarn()).isFalse();

        LeaseDTO successor = renewal.renew(first, request(null, null, null));
        LeaseLineDTO rent = lines(successor.getId()).get(0);
        assertThat(rent.grossAmount()).isEqualByComparingTo("80000");
        assertThat(rent.discountAmount()).isEqualByComparingTo("0");
        assertThat(successor.getRenewalChangePercent()).isNull();
    }

    @Test
    void linesAndARentChangeCannotBothBeSent() {
        UUID first = ahmed();
        assertThatThrownBy(() -> renewal.renew(first, new RenewLeaseRequest(R_CONTRACT, R_START, R_END,
                List.of(line("RENT", "90000")), false, percent("8"), null, null)))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("either the renewal's lines or a rent change");
    }
}
