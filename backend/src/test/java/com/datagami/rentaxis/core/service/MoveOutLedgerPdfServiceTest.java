package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.moveout.MoveOutCaseDTO;
import com.datagami.rentaxis.core.security.LeaseAccessPolicy;
import com.datagami.rentaxis.domain.entity.ChargeType;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.LandlordOrg;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.LeaseLine;
import com.datagami.rentaxis.domain.entity.LeaseSettlementDeduction;
import com.datagami.rentaxis.domain.entity.enums.AdditionCategory;
import com.datagami.rentaxis.domain.entity.enums.DeductionCategory;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.entity.enums.LineItemType;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.ChargeBehaviour;
import com.datagami.rentaxis.domain.entity.enums.ChequeMode;
import com.datagami.rentaxis.domain.entity.enums.ChequeRowKind;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import com.datagami.rentaxis.domain.entity.enums.MoveOutCaseStatus;
import com.datagami.rentaxis.domain.entity.enums.MoveOutKind;
import com.datagami.rentaxis.domain.entity.enums.MoveOutPenaltyBasis;
import com.datagami.rentaxis.domain.entity.enums.NoticeChannel;
import com.datagami.rentaxis.domain.entity.enums.UnitType;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.OnlinePaymentRepository;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * The move-out ledger in the client's final-settlement layout (23 Dec 2026): the figures
 * and the arithmetic the sheet prints. Fixtures are invented.
 *
 * <ul>
 *   <li>Normal vacating: rent 46,000 for 2026 (365 days), out on 15 Nov after 319 days —
 *       day rate 126.027397, occupied rent 40,202.74; a 5,000 deposit cheque of its own.</li>
 *   <li>Early termination: rent 36,000 for 2026, out on 30 Jun after 181 days — occupied rent
 *       17,852.05; the 3,000 deposit folded into cheque 1 (MIXED); a penalty and two PDCs held.</li>
 *   <li>Acquired: the 46,000 contract of a building bought on 1 Apr 2026, the previous owner
 *       having banked 23,000 on 1 Jan.</li>
 * </ul>
 */
class MoveOutLedgerPdfServiceTest {

    private static final LocalDate START = LocalDate.of(2026, 1, 1);
    private static final LocalDate END = LocalDate.of(2026, 12, 31);

    private final MoveOutLedgerPdfService service = new MoveOutLedgerPdfService(null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, Clock.fixed(LocalDate.of(2026, 12, 24).atStartOfDay().toInstant(ZoneOffset.UTC),
            ZoneOffset.UTC));

    // ------------------------------------------------------------------ normal vacating

    @Test
    void normalVacatingWorksThePerDayRentLessTheClearedRentThenTheDeposit() {
        Lease lease = lease("46000", null);
        List<LeaseLine> lines = List.of(line(ChargeBehaviour.RENT, "46000"), line(ChargeBehaviour.DEPOSIT, "5000"));
        List<Cheque> register = List.of(
                cheque(1, "100001", START, "5000", ChequeRowKind.DEPOSIT, ChequeStatus.CLEARED),
                cheque(2, "100002", START, "11500", ChequeRowKind.RENT, ChequeStatus.CLEARED),
                cheque(3, "100003", LocalDate.of(2026, 4, 1), "11500", ChequeRowKind.RENT, ChequeStatus.CLEARED),
                cheque(4, "100004", LocalDate.of(2026, 7, 1), "11500", ChequeRowKind.RENT, ChequeStatus.CLEARED),
                cheque(5, "100005", LocalDate.of(2026, 10, 1), "11500", ChequeRowKind.RENT, ChequeStatus.REGISTERED));
        MoveOutCaseDTO c = dto(MoveOutKind.NORMAL_VACATING, MoveOutCaseStatus.APPROVED, LocalDate.of(2026, 9, 1),
                LocalDate.of(2026, 11, 15), "46000", null, null, "0", 0, "0", "0", 1, "11500", null);

        MoveOutLedgerPdfService.Sheet s = sheet(c, lease, lines, register,
                new BigDecimal("5000"), BigDecimal.ZERO, new BigDecimal("750"));

        assertThat(s.occupiedFrom()).isEqualTo(START);
        assertThat(s.daysOccupied()).isEqualTo(319);
        assertThat(s.dayRate()).isEqualByComparingTo("126.027397");
        assertThat(s.termDays()).isEqualTo(365);
        assertThat(s.occupiedRent()).isEqualByComparingTo("40202.74");
        assertThat(s.occupiedVat()).isEqualByComparingTo("0");
        assertThat(s.clearedRows()).hasSize(4);
        assertThat(s.clearedTotal()).isEqualByComparingTo("39500");
        assertThat(s.clearedNotRent()).as("the deposit cheque is the deposit, not rent").isEqualByComparingTo("5000");
        assertThat(s.cleared()).isEqualByComparingTo("34500");
        assertThat(s.previousOwner()).isEqualByComparingTo("0");
        assertThat(s.balance()).isEqualByComparingTo("5702.74");
        assertThat(s.totalPayable()).isEqualByComparingTo("5702.74");
        assertThat(s.depositBalance()).isEqualByComparingTo("4250");
        assertThat(s.net()).isEqualByComparingTo("1452.74");
        assertThat(s.estimate()).isFalse();
        assertReconciles(s);

        String html = service.html(c, lease, s, org(), "");
        assertThat(html)
                .contains("Normal vacating / إخلاء عادي")
                .contains("No. of days occupied").contains("319 (01/01/2026 – 15/11/2026)")
                .contains("Rent per day").contains("46,000.00 ÷ 365 days").contains("126.027397")
                .contains("40,202.74")
                .contains("Less: cleared payments").contains("-34,500.00")
                .contains("Balance rent payable").contains("5,702.74")
                .contains("Total payable by the tenant")
                .contains("PDCs held with us").contains("1 — AED 11,500.00")
                .contains("Security deposit held").contains("5,000.00").contains("-750.00")
                .contains("Balance refundable").contains("4,250.00")
                .contains("1,452.74")
                .contains("TOTAL / الإجمالي").contains("39,500.00").contains("Toward rent")
                .contains("Prepared by").contains("Test Preparer")
                .contains("Checked by").contains("Verified by")
                .contains("Approved by").contains("Test Approver")
                .contains("APPROVED BY ACCOUNTS")
                .contains("1 BHK")
                .doesNotContain("Estimate:")
                .doesNotContain("previous owner")
                .doesNotContain("Cut-off date")
                .doesNotContain("{{");
    }

    // ------------------------------------------------------------------ early termination

    @Test
    void earlyTerminationAddsThePenaltyAndPullOutAndTakesTheFoldedDepositOutOfTheClearedRent() throws Exception {
        Lease lease = lease("36000", null);
        List<LeaseLine> lines = List.of(line(ChargeBehaviour.RENT, "36000"), line(ChargeBehaviour.DEPOSIT, "3000"));
        List<Cheque> register = List.of(
                cheque(1, "200001", START, "12000", ChequeRowKind.MIXED, ChequeStatus.CLEARED),
                cheque(2, "200002", LocalDate.of(2026, 4, 1), "9000", ChequeRowKind.RENT, ChequeStatus.CLEARED),
                cheque(3, "200003", LocalDate.of(2026, 7, 1), "9000", ChequeRowKind.RENT, ChequeStatus.REGISTERED),
                cheque(4, "200004", LocalDate.of(2026, 10, 1), "6000", ChequeRowKind.RENT, ChequeStatus.REGISTERED));
        MoveOutCaseDTO c = dto(MoveOutKind.EARLY_TERMINATION, MoveOutCaseStatus.SUBMITTED, LocalDate.of(2026, 6, 1),
                LocalDate.of(2026, 6, 30), "36000", "3000.00", 1, "3000", 2, "100", "200", 2, "15000",
                "Penalty waived in part for a long-standing tenant");

        MoveOutLedgerPdfService.Sheet s = sheet(c, lease, lines, register,
                new BigDecimal("3000"), new BigDecimal("500"), BigDecimal.ZERO);

        assertThat(s.daysOccupied()).isEqualTo(181);
        assertThat(s.occupiedRent()).isEqualByComparingTo("17852.05");
        assertThat(s.clearedTotal()).isEqualByComparingTo("21000");
        assertThat(s.clearedNotRent()).as("cheque 1 carried the deposit").isEqualByComparingTo("3000");
        assertThat(s.cleared()).isEqualByComparingTo("18000");
        assertThat(s.balance()).as("paid ahead").isEqualByComparingTo("-147.95");
        assertThat(s.penalty()).isEqualByComparingTo("3000");
        assertThat(s.pullout()).isEqualByComparingTo("200");
        assertThat(s.otherCharges()).isEqualByComparingTo("500");
        assertThat(s.totalPayable()).isEqualByComparingTo("3552.05");
        assertThat(s.pdcsHeldCount()).isEqualTo(2);
        assertThat(s.pdcsHeldAmount()).isEqualByComparingTo("15000");
        assertThat(s.depositBalance()).isEqualByComparingTo("3000");
        assertThat(s.net()).isEqualByComparingTo("552.05");
        assertThat(s.estimate()).isTrue();
        assertReconciles(s);

        String html = service.html(c, lease, s, org(), "");
        assertThat(html)
                .contains("Early termination / إنهاء مبكر")
                .contains("181 (01/01/2026 – 30/06/2026)")
                .contains("17,852.05")
                .contains("-18,000.00")
                .contains("Balance: rent paid ahead").contains("-147.95")
                .contains("Add: early termination penalty").contains("(1 × 3,000.00)")
                .contains("Add: cheque pull-out charge").contains("(2 × 100.00)").contains("200.00")
                .contains("Add: other charges outstanding").contains("500.00")
                .contains("Total payable by the tenant").contains("3,552.05")
                .contains("2 — AED 15,000.00")
                .contains("552.05")
                .contains("Estimate: the figures are provisional")
                .contains("SUBMITTED")
                .contains("Remark / ملاحظة:").contains("long-standing tenant")
                .doesNotContain("{{");

        // One A4 page.
        RentReceiptService renderer = new RentReceiptService(
                mock(ChequeRepository.class), mock(LandlordOrgRepository.class),
                mock(OnlinePaymentRepository.class), mock(LeaseAccessPolicy.class),
                mock(ApplicationEventPublisher.class), mock(BlobStorageService.class),
                mock(com.datagami.rentaxis.domain.repository.PenaltyAssessmentRepository.class),
                mock(com.datagami.rentaxis.domain.repository.BookingRequestRepository.class));
        byte[] pdf = renderer.renderPdf(html);
        try (var doc = org.apache.pdfbox.Loader.loadPDF(pdf)) {
            assertThat(doc.getNumberOfPages()).isEqualTo(1);
            String text = new org.apache.pdfbox.text.PDFTextStripper().getText(doc);
            assertThat(text).contains("17,852.05").contains("3,552.05");
        }
        String sample = System.getenv("MOVEOUT_SAMPLE_PDF");
        if (sample != null && !sample.isBlank()) Files.write(Path.of(sample), pdf);
    }

    // ------------------------------------------------------------------ acquired lease

    @Test
    void anAcquiredLeaseCountsFromTheCutOffAndTakesOffWhatThePreviousOwnerReceivedForOurDays() {
        Lease lease = lease("46000", LocalDate.of(2026, 4, 1));
        List<LeaseLine> lines = List.of(line(ChargeBehaviour.RENT, "46000"));
        Cheque theirs = cheque(1, "300001", START, "23000", ChequeRowKind.RENT, ChequeStatus.CLEARED);
        theirs.setSettledBeforeAcquisition(true);
        List<Cheque> register = List.of(theirs,
                cheque(2, "300002", LocalDate.of(2026, 7, 1), "11500", ChequeRowKind.RENT, ChequeStatus.CLEARED),
                cheque(3, "300003", LocalDate.of(2026, 10, 1), "11500", ChequeRowKind.RENT, ChequeStatus.REGISTERED));
        MoveOutCaseDTO c = dto(MoveOutKind.NORMAL_VACATING, MoveOutCaseStatus.DRAFT, LocalDate.of(2026, 9, 1),
                LocalDate.of(2026, 11, 15), "46000", null, null, "0", 0, "0", "0", 1, "11500", null);

        MoveOutLedgerPdfService.Sheet s = sheet(c, lease, lines, register,
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);

        assertThat(s.occupiedFrom()).isEqualTo(LocalDate.of(2026, 4, 1));
        assertThat(s.daysOccupied()).isEqualTo(229);
        assertThat(s.occupiedRent()).isEqualByComparingTo("28860.27");
        assertThat(s.clearedRows()).as("the previous owner's cheque is not ours").hasSize(1);
        assertThat(s.cleared()).isEqualByComparingTo("11500");
        // 23,000 banked less the rent of their own 90 days (126.027397 × 90 = 11,342.47).
        assertThat(s.previousOwner()).isEqualByComparingTo("11657.53");
        // The same balance as the whole contract worked from its start: 40,202.74 − 11,500 − 23,000.
        assertThat(s.balance()).isEqualByComparingTo("5702.74");
        assertThat(s.totalPayable()).isEqualByComparingTo("5702.74");
        assertReconciles(s);

        String html = service.html(c, lease, s, org(), "");
        assertThat(html)
                .contains("Cut-off date (building acquired)").contains("01/04/2026")
                .contains("229 (01/04/2026 – 15/11/2026)")
                .contains("28,860.27")
                .contains("Less: amount received from previous owner").contains("-11,657.53")
                .contains("DRAFT")
                .contains("Estimate:")
                .doesNotContain("300001");
    }

    @Test
    void anEscalatingContractSumsEachPeriodAtItsOwnDayRate() {
        Lease lease = lease("94000", null);
        lease.setEndDate(LocalDate.of(2027, 12, 31));
        LeaseLine y1 = line(ChargeBehaviour.RENT, "46000");
        y1.setPeriodStart(START);
        y1.setPeriodEnd(END);
        LeaseLine y2 = line(ChargeBehaviour.RENT, "48000");
        y2.setPeriodStart(LocalDate.of(2027, 1, 1));
        y2.setPeriodEnd(LocalDate.of(2027, 12, 31));
        MoveOutCaseDTO c = dto(MoveOutKind.EARLY_TERMINATION, MoveOutCaseStatus.DRAFT, LocalDate.of(2027, 1, 1),
                LocalDate.of(2027, 1, 31), "94000", "4000.00", 1, "4000", 0, "0", "0", 0, "0", null);

        MoveOutLedgerPdfService.Sheet s = sheet(c, lease, List.of(y1, y2), List.of(),
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);

        // 46,000 for 2026, then 48,000 ÷ 365 × 31 = 4,076.71.
        assertThat(s.daysOccupied()).isEqualTo(396);
        assertThat(s.occupiedRent()).isEqualByComparingTo("50076.71");
        assertThat(s.dayRate()).as("two rates: none is printed").isNull();
        assertThat(service.html(c, lease, s, org(), "")).doesNotContain("Rent per day (")
                .contains("each period's rent per day");
    }

    // ------------------------------------------------------------------ review r1

    @Test
    void deductionsCarryTheSettlementsVatAndAdditionsCountOnTheDepositSide() {
        Lease lease = lease("46000", null);
        LeaseLine rent = line(ChargeBehaviour.RENT, "46000");
        rent.setVatApplicable(true);
        List<LeaseLine> lines = List.of(rent, line(ChargeBehaviour.DEPOSIT, "5000"));
        LeaseSettlementDeduction casePenalty = deduction(DeductionCategory.NOTICE_PENALTY, "500");
        casePenalty.setMoveOutCaseId(UUID.randomUUID());
        MoveOutLedgerPdfService.Draft draft = new MoveOutLedgerPdfService.Draft(true, List.of(
                deduction(DeductionCategory.CLEANING, "1000"), addition("2650"), casePenalty), true, false, null);
        MoveOutCaseDTO c = dto(MoveOutKind.NORMAL_VACATING, MoveOutCaseStatus.APPROVED, LocalDate.of(2026, 9, 1),
                END, "46000", null, null, "500", 0, "0", "0", 0, "0", null);

        MoveOutLedgerPdfService.Sheet s = MoveOutLedgerPdfService.sheet(c, lease, new MoveOutLedgerPdfService.Inputs(
                lines, null, List.of(), new BigDecimal("5000"), BigDecimal.ZERO, BigDecimal.ZERO, draft));

        // As SettlementService.buildStatement: 5 % on a cleaning recharge of a VAT lease; the
        // case's own penalty line is on the sheet from the case, not again as a deduction.
        assertThat(s.deductions()).isEqualByComparingTo("1000");
        assertThat(s.deductionsVat()).isEqualByComparingTo("50");
        assertThat(s.credits()).isEqualByComparingTo("2650");
        assertThat(s.occupiedVat()).as("VAT on the rent of a VAT lease").isEqualByComparingTo("2300");
        assertThat(s.depositBalance()).isEqualByComparingTo("6600");
        assertReconciles(s);
        assertThat(service.html(c, lease, s, org(), ""))
                .contains("with VAT 50.00").contains("-1,050.00")
                .contains("Add: refunds / credits").contains("2,650.00")
                .contains("6,600.00");
    }

    @Test
    void aCreditAddendumCutsTheRentFromItsEffectiveDate() {
        Lease lease = lease("120000", null);
        LeaseLine rent = line(ChargeBehaviour.RENT, "120000");
        // Cut to 100,000 (over the whole window) from day 183; out on day 300.
        List<MoveOutLedgerPdfService.RentTerm> terms = List.of(
                new MoveOutLedgerPdfService.RentTerm(rent, null, new BigDecimal("120000")),
                new MoveOutLedgerPdfService.RentTerm(rent, START.plusDays(182), new BigDecimal("100000")));
        MoveOutCaseDTO c = dto(MoveOutKind.EARLY_TERMINATION, MoveOutCaseStatus.DRAFT, LocalDate.of(2026, 10, 1),
                START.plusDays(299), "120000", "8333.33", 1, "8333.33", 0, "0", "0", 0, "0", null);

        MoveOutLedgerPdfService.Sheet s = MoveOutLedgerPdfService.sheet(c, lease, new MoveOutLedgerPdfService.Inputs(
                List.of(rent), terms, List.of(), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, null));

        // 120,000 ÷ 365 × 182 + 100,000 ÷ 365 × 118, not 120,000 ÷ 365 × 300 = 98,630.14.
        assertThat(s.daysOccupied()).isEqualTo(300);
        assertThat(s.occupiedRent()).isEqualByComparingTo("92164.38");
        assertThat(s.dayRate()).as("two rates: none printed").isNull();
        assertReconciles(s);
    }

    @Test
    void creditNotesComeOffTheTotalPayable() {
        Lease lease = lease("46000", null);
        MoveOutCaseDTO c = dto(MoveOutKind.NORMAL_VACATING, MoveOutCaseStatus.APPROVED, LocalDate.of(2026, 9, 1),
                LocalDate.of(2026, 11, 15), "46000", null, null, "0", 0, "0", "0", 0, "0", null);

        MoveOutLedgerPdfService.Sheet s = MoveOutLedgerPdfService.sheet(c, lease, new MoveOutLedgerPdfService.Inputs(
                List.of(line(ChargeBehaviour.RENT, "46000")), null, List.of(), BigDecimal.ZERO, BigDecimal.ZERO,
                new BigDecimal("1200"), null));

        assertThat(s.creditNotes()).isEqualByComparingTo("1200");
        assertThat(s.totalPayable()).isEqualByComparingTo("39002.74");
        assertReconciles(s);
        assertThat(service.html(c, lease, s, org(), "")).contains("Less: credit notes").contains("-1,200.00");
    }

    @Test
    void aRowWithNoKindIsTheDepositOnlyWhenWeCanTell() {
        List<LeaseLine> lines = List.of(line(ChargeBehaviour.RENT, "46000"), line(ChargeBehaviour.DEPOSIT, "5000"));
        Cheque sd1 = narrated(cheque(1, "400001", START, "2500", null, ChequeStatus.CLEARED), "Security deposit");
        Cheque sd2 = narrated(cheque(2, "400002", START, "2500", null, ChequeStatus.CLEARED), "Security deposit");
        Cheque three = narrated(cheque(3, "400003", START, "5000", null, ChequeStatus.CLEARED), "Cheque 3");
        var shares = MoveOutLedgerPdfService.notRentShares(List.of(sd1, sd2, three), lines);
        assertThat(shares.get(sd1)).isEqualByComparingTo("2500");
        assertThat(shares.get(sd2)).isEqualByComparingTo("2500");
        assertThat(shares).as("'Cheque 3' is rent, though it is the deposit's amount").doesNotContainKey(three);

        // No explicit deposit row: the one row of the deposit's amount, unless it reads as an instalment.
        Cheque bare = cheque(1, "400011", START, "5000", null, ChequeStatus.CLEARED);
        assertThat(MoveOutLedgerPdfService.notRentShares(List.of(bare,
                cheque(2, "400012", START, "11500", null, ChequeStatus.CLEARED)), lines).get(bare))
                .isEqualByComparingTo("5000");
        Cheque chq1 = narrated(cheque(1, "400021", START, "5000", null, ChequeStatus.CLEARED), "Cheque 1");
        assertThat(MoveOutLedgerPdfService.notRentShares(List.of(chq1), lines)).doesNotContainKey(chq1);
        // One explicit deposit row short of the deposit: a bare row of the deposit's amount is not
        // taken for the rest of it.
        Cheque half = narrated(cheque(1, "400041", START, "2500", null, ChequeStatus.CLEARED), "Security deposit");
        Cheque blank = cheque(2, "400042", START, "5000", null, ChequeStatus.CLEARED);
        var partial = MoveOutLedgerPdfService.notRentShares(List.of(half, blank), lines);
        assertThat(partial.get(half)).isEqualByComparingTo("2500");
        assertThat(partial).doesNotContainKey(blank);
        // Two rows of the deposit's amount: we cannot tell, so both stay rent.
        Cheque a = cheque(1, "400031", START, "5000", null, ChequeStatus.CLEARED);
        Cheque b = cheque(2, "400032", START, "5000", null, ChequeStatus.CLEARED);
        assertThat(MoveOutLedgerPdfService.notRentShares(List.of(a, b), lines)).isEmpty();
    }

    @Test
    void aPenaltysOwnCollectionRowIsNotAPdcHeldNorAClearedRentPayment() {
        Lease lease = lease("46000", null);
        Cheque penaltyPdc = cheque(9, "900001", LocalDate.of(2026, 11, 1), "500", ChequeRowKind.FEE,
                ChequeStatus.REGISTERED);
        penaltyPdc.setPenaltyAssessmentId(UUID.randomUUID());
        Cheque penaltyPaid = cheque(10, "900002", LocalDate.of(2026, 10, 1), "300", ChequeRowKind.FEE,
                ChequeStatus.CLEARED);
        penaltyPaid.setPenaltyAssessmentId(UUID.randomUUID());
        List<Cheque> register = List.of(penaltyPdc, penaltyPaid,
                cheque(1, "100002", START, "11500", ChequeRowKind.RENT, ChequeStatus.CLEARED),
                cheque(2, "100005", LocalDate.of(2026, 10, 1), "11500", ChequeRowKind.RENT, ChequeStatus.REGISTERED));
        MoveOutCaseDTO c = dto(MoveOutKind.NORMAL_VACATING, MoveOutCaseStatus.APPROVED, LocalDate.of(2026, 9, 1),
                LocalDate.of(2026, 11, 15), "46000", null, null, "0", 0, "0", "0", 2, "12000", null);

        MoveOutLedgerPdfService.Sheet s = sheet(c, lease, List.of(line(ChargeBehaviour.RENT, "46000")), register,
                BigDecimal.ZERO, new BigDecimal("500"), BigDecimal.ZERO);

        assertThat(s.pdcsHeldCount()).isEqualTo(1);
        assertThat(s.pdcsHeldAmount()).isEqualByComparingTo("11500");
        assertThat(s.clearedRows()).hasSize(1);
        assertThat(s.otherCharges()).isEqualByComparingTo("500");
        assertReconciles(s);
    }

    @Test
    void aTerminatedContractUsesItsTerminationDate() {
        Lease lease = lease("36000", null);
        lease.setTerminatedOn(LocalDate.of(2026, 6, 15));
        lease.setStatus(LeaseStatus.TERMINATED);
        MoveOutCaseDTO c = dto(MoveOutKind.EARLY_TERMINATION, MoveOutCaseStatus.APPROVED, LocalDate.of(2026, 6, 1),
                LocalDate.of(2026, 6, 30), "36000", "3000.00", 1, "3000", 0, "0", "0", 0, "0", null);

        MoveOutLedgerPdfService.Sheet s = sheet(c, lease, List.of(line(ChargeBehaviour.RENT, "36000")), List.of(),
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);

        assertThat(s.moveOut()).isEqualTo(LocalDate.of(2026, 6, 15));
        assertThat(s.terminated()).isTrue();
        assertThat(s.daysOccupied()).isEqualTo(166);
        assertThat(service.html(c, lease, s, org(), ""))
                .contains("Move-out date (termination date)").contains("15/06/2026");
        MoveOutLedgerPdfService.Sheet requested = sheet(c, lease("36000", null), List.of(line(ChargeBehaviour.RENT, "36000")),
                List.of(), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        assertThat(requested.moveOut()).isEqualTo(LocalDate.of(2026, 6, 30));
        assertThat(service.html(c, lease("36000", null), requested, org(), "")).contains("Move-out date (requested)");
    }

    @Test
    void theDraftsApplyDepositAndForfeitChoicesAreFollowed() {
        Lease lease = lease("36000", null);
        lease.setTerminatedOn(LocalDate.of(2026, 6, 30));
        lease.setStatus(LeaseStatus.TERMINATED);
        List<LeaseLine> lines = List.of(line(ChargeBehaviour.RENT, "36000"), line(ChargeBehaviour.DEPOSIT, "3000"));
        List<Cheque> register = List.of(cheque(1, "200001", START, "12000", ChequeRowKind.MIXED, ChequeStatus.CLEARED),
                cheque(2, "200002", LocalDate.of(2026, 4, 1), "9000", ChequeRowKind.RENT, ChequeStatus.CLEARED));
        MoveOutCaseDTO c = dto(MoveOutKind.EARLY_TERMINATION, MoveOutCaseStatus.APPROVED, LocalDate.of(2026, 6, 1),
                LocalDate.of(2026, 6, 30), "36000", "3000.00", 1, "1000", 0, "0", "0", 0, "0", null);
        List<LeaseSettlementDeduction> damage = List.of(deduction(DeductionCategory.PROPERTY_DAMAGE, "400"));

        // Not applied: the deposit is refunded whole; the deductions add to what is collected.
        MoveOutLedgerPdfService.Sheet apart = MoveOutLedgerPdfService.sheet(c, lease, new MoveOutLedgerPdfService.Inputs(
                lines, null, register, new BigDecimal("3000"), BigDecimal.ZERO, BigDecimal.ZERO,
                new MoveOutLedgerPdfService.Draft(true, damage, false, false, null)));
        // total = 17,852.05 − 18,000 + 1,000 = 852.05; with the damage 1,252.05.
        assertThat(apart.totalPayable()).isEqualByComparingTo("852.05");
        assertThat(apart.depositApplied()).isFalse();
        assertThat(apart.depositBalance()).isEqualByComparingTo("3000");
        assertThat(apart.net()).isEqualByComparingTo("1252.05");
        assertReconciles(apart);
        assertThat(service.html(c, lease, apart, org(), "")).contains("deposit not applied")
                .contains("refunded separately").contains("1,252.05");

        // Applied and forfeited in full: what the balance leaves of the deposit (3,000 − 1,252.05).
        MoveOutLedgerPdfService.Sheet kept = MoveOutLedgerPdfService.sheet(c, lease, new MoveOutLedgerPdfService.Inputs(
                lines, null, register, new BigDecimal("3000"), BigDecimal.ZERO, BigDecimal.ZERO,
                new MoveOutLedgerPdfService.Draft(true, damage, true, true, null)));
        assertThat(kept.forfeited()).isEqualByComparingTo("1747.95");
        assertThat(kept.depositBalance()).isEqualByComparingTo("852.05");
        assertThat(kept.net()).isEqualByComparingTo("0");
        assertReconciles(kept);
        assertThat(service.html(c, lease, kept, org(), "")).contains("Less: deposit forfeited").contains("-1,747.95")
                .contains("deposit applied");
    }

    // ------------------------------------------------------------------ helpers

    /** No credit notes; the deductions (if any) as one non-VAT line on a draft that applies the deposit. */
    private static MoveOutLedgerPdfService.Sheet sheet(MoveOutCaseDTO c, Lease lease, List<LeaseLine> lines,
                                                       List<Cheque> register, BigDecimal held, BigDecimal other,
                                                       BigDecimal deductions) {
        MoveOutLedgerPdfService.Draft draft = deductions.signum() == 0 ? MoveOutLedgerPdfService.Draft.NONE
                : new MoveOutLedgerPdfService.Draft(true, List.of(deduction(DeductionCategory.OTHER, deductions.toPlainString())),
                true, false, null);
        return MoveOutLedgerPdfService.sheet(c, lease,
                new MoveOutLedgerPdfService.Inputs(lines, null, register, held, other, BigDecimal.ZERO, draft));
    }

    private static LeaseSettlementDeduction deduction(DeductionCategory category, String amount) {
        LeaseSettlementDeduction d = new LeaseSettlementDeduction();
        d.setType(LineItemType.DEDUCTION);
        d.setCategory(category);
        d.setAmount(new BigDecimal(amount));
        return d;
    }

    private static LeaseSettlementDeduction addition(String amount) {
        LeaseSettlementDeduction d = new LeaseSettlementDeduction();
        d.setType(LineItemType.ADDITION);
        d.setAdditionCategory(AdditionCategory.UNEARNED_FEE_REFUND);
        d.setAmount(new BigDecimal(amount));
        return d;
    }

    private static void assertReconciles(MoveOutLedgerPdfService.Sheet s) {
        assertThat(s.clearedTotal().subtract(s.clearedNotRent())).isEqualByComparingTo(s.cleared());
        assertThat(s.occupiedRent().add(s.occupiedVat()).subtract(s.cleared()).subtract(s.previousOwner()))
                .isEqualByComparingTo(s.balance());
        assertThat(s.balance().add(s.penalty()).add(s.pullout()).add(s.otherCharges()).subtract(s.creditNotes()))
                .isEqualByComparingTo(s.totalPayable());
        BigDecimal deductions = s.deductions().add(s.deductionsVat());
        if (s.depositApplied()) {
            assertThat(s.depositHeld().subtract(deductions).add(s.credits()).subtract(s.forfeited()))
                    .isEqualByComparingTo(s.depositBalance());
            assertThat(s.totalPayable().subtract(s.depositBalance())).isEqualByComparingTo(s.net());
        } else {
            assertThat(s.depositBalance()).isEqualByComparingTo(s.depositHeld());
            assertThat(s.totalPayable().add(deductions).subtract(s.credits())).isEqualByComparingTo(s.net());
        }
    }

    private static LandlordOrg org() {
        LandlordOrg org = new LandlordOrg();
        org.setName("Test Properties LLC");
        return org;
    }

    private static Lease lease(String rent, LocalDate acquiredOn) {
        Property property = new Property();
        property.setNameEn("Tower A");
        Unit unit = new Unit();
        unit.setUnitNumber("101");
        unit.setType(UnitType.BHK1);
        unit.setProperty(property);
        Lease lease = new Lease();
        lease.setId(UUID.randomUUID());
        lease.setUnit(unit);
        lease.setExternalContractRef("TA-101-2026");
        lease.setStartDate(START);
        lease.setEndDate(END);
        lease.setRentAmount(new BigDecimal(rent));
        lease.setAcquiredOn(acquiredOn);
        return lease;
    }

    private static LeaseLine line(ChargeBehaviour behaviour, String net) {
        ChargeType type = new ChargeType();
        type.setBehaviour(behaviour);
        LeaseLine l = new LeaseLine();
        l.setChargeType(type);
        l.setNetAmount(new BigDecimal(net));
        return l;
    }

    private static Cheque cheque(int seq, String number, LocalDate date, String amount, ChequeRowKind kind,
                                 ChequeStatus status) {
        Cheque c = new Cheque();
        c.setSeqNo(seq);
        c.setChequeNumber(number);
        c.setChequeDate(date);
        c.setAmount(new BigDecimal(amount));
        c.setRowKind(kind);
        c.setStatus(status);
        c.setMode(ChequeMode.PDC);
        c.setPayeeBank("Test Bank");
        if (status == ChequeStatus.CLEARED) c.setClearedAt(date.plusDays(2));
        return c;
    }

    private static Cheque narrated(Cheque c, String narration) {
        c.setNarration(narration);
        return c;
    }

    private static MoveOutCaseDTO dto(MoveOutKind kind, MoveOutCaseStatus status, LocalDate notice, LocalDate moveOut,
                                      String contractRent, String monthly, Integer penaltyMonths, String penalty,
                                      int pdcsReturned, String feeEach, String pullout, int heldCount, String heldAmount,
                                      String reason) {
        boolean early = kind == MoveOutKind.EARLY_TERMINATION;
        return new MoveOutCaseDTO(UUID.randomUUID(), UUID.randomUUID(), "TA-101-2026",
                UUID.randomUUID(), "Tower A", "101", "Test Tenant", null,
                kind, status, notice, NoticeChannel.APPLICATION, moveOut, START, END,
                new BigDecimal(contractRent), monthly == null ? null : new BigDecimal(monthly), null,
                null, null, null,
                0, early ? null : 60, null, penaltyMonths,
                early ? MoveOutPenaltyBasis.OPTION_A : null,
                reason == null ? new BigDecimal(penalty) : new BigDecimal(penalty).add(new BigDecimal("500")),
                new BigDecimal(penalty), reason,
                pdcsReturned, new BigDecimal(feeEach), new BigDecimal(pullout), new BigDecimal(pullout), null,
                new BigDecimal(penalty).add(new BigDecimal(pullout)), null,
                null, heldCount, new BigDecimal(heldAmount),
                List.of(), List.of(), false, List.of(),
                UUID.randomUUID(), "Test Preparer", null,
                null, null, null,
                status == MoveOutCaseStatus.APPROVED ? UUID.randomUUID() : null,
                status == MoveOutCaseStatus.APPROVED ? "Test Approver" : null, null,
                null, null, null, null,
                null, null, new ArrayList<>(),
                null, null, null, null);
    }
}
