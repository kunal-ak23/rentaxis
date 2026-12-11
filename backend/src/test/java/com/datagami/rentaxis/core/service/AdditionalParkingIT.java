package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.LeaseDocumentDTO;
import com.datagami.rentaxis.api.dto.ParkingSpotCreateRequest;
import com.datagami.rentaxis.api.dto.lease.LeaseLineDTO;
import com.datagami.rentaxis.api.dto.lease.LeaseLineInput;
import com.datagami.rentaxis.api.dto.lease.RenewLeaseRequest;
import com.datagami.rentaxis.api.dto.lease.RenewalPreviewDTO;
import com.datagami.rentaxis.api.dto.lease.TerminateLeaseRequest;
import com.datagami.rentaxis.api.dto.lease.TransferLeaseRequest;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.service.ledger.AccountResolver;
import com.datagami.rentaxis.core.service.ledger.LedgerQueryService;
import com.datagami.rentaxis.core.service.ledger.LedgerQueryService.LedgerFilter;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.ContractParkingService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.service.lease.LeaseRenewalService;
import com.datagami.rentaxis.core.service.lease.LeaseTerminationService;
import com.datagami.rentaxis.core.service.recognition.RecognitionService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Account;
import com.datagami.rentaxis.domain.entity.BookingRequest;
import com.datagami.rentaxis.domain.entity.JournalLine;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.ParkingSpot;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Renter;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.AccountRole;
import com.datagami.rentaxis.domain.entity.enums.BookingRequestStatus;
import com.datagami.rentaxis.domain.entity.enums.BookingResourceType;
import com.datagami.rentaxis.domain.entity.enums.DocumentType;
import com.datagami.rentaxis.domain.repository.BookingRequestRepository;
import com.datagami.rentaxis.domain.repository.JournalLineRepository;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.ParkingSpotRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import com.datagami.rentaxis.domain.repository.UserRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.datagami.rentaxis.testsupport.LeaseTestFixtures;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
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
import java.util.function.Function;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Additional parking on a contract (client answers #4, #6, #8, 11 Dec 2026): a bay
 * rented beyond the unit's free bays is an ADDITIONAL_PARKING_FEE line naming the
 * bay; it reserves the bay for its dates, posts to the property's "Additional
 * Parking Fee" leaf, and gets a parking contract of its own, while the DLD contract
 * prints only the free bays. Synthetic names and figures only.
 */
@SpringBootTest
class AdditionalParkingIT extends AbstractPostgresIT {

    @Autowired LeaseService leaseService;
    @Autowired LeaseRenewalService renewal;
    @Autowired LeasePostingService posting;
    @Autowired LeaseTerminationService termination;
    @Autowired com.datagami.rentaxis.core.service.lease.LeaseTransferService transfers;
    @Autowired com.datagami.rentaxis.core.service.lease.LeaseReductionService reductions;
    @Autowired com.datagami.rentaxis.core.service.lease.LeaseVariationService variations;
    @Autowired ChequeGenerationService chequeGeneration;
    @Autowired ContractGenerationService contracts;
    @Autowired ContractPackService packs;
    @Autowired ContractParkingService contractParking;
    @Autowired BookingService bookingService;
    @Autowired FacilityService facilities;
    @Autowired RecognitionService recognition;
    @Autowired LedgerQueryService ledger;
    @Autowired AccountResolver resolver;
    @Autowired AccountService accountService;
    @Autowired PropertyService propertyService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired ChargeTypeService chargeTypeService;
    @Autowired LeaseRepository leaseRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired ParkingSpotRepository spotRepo;
    @Autowired BookingRequestRepository bookings;
    @Autowired JournalLineRepository journalLines;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired RenterRepository renterRepo;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;

    private static final LocalDate CONTRACT_DATE = LocalDate.of(2027, 2, 20);
    private static final LocalDate START = LocalDate.of(2027, 3, 1);
    private static final LocalDate END = LocalDate.of(2028, 2, 29);   // 366 days

    private LeaseTestFixtures fx;

    @BeforeEach
    void setUp() {
        fx = newFixtures();
    }

    private LeaseTestFixtures newFixtures() {
        return new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo,
                propertyService, accountService, propertyAccountService, chargeTypeService)
                .bootstrap()
                .withLeaseServices(leaseService, chequeGeneration, posting);
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    // ---- helpers -----------------------------------------------------------

    private ParkingSpot bay(Property p, String number) {
        return facilities.createParkingSpot(fx.tenantId(),
                new ParkingSpotCreateRequest(p.getId(), number, "B1", null, null, null, null));
    }

    private ParkingSpot attachedBay(Unit unit, String number, String plate) {
        ParkingSpot s = facilities.createParkingSpot(fx.tenantId(),
                new ParkingSpotCreateRequest(unit.getProperty().getId(), number, "B1", null, null, unit.getId(), null));
        if (plate != null) {
            s.setVehiclePlate(plate);
            s = spotRepo.save(s);
        }
        return s;
    }

    private static LeaseLineInput bayLine(String gross, UUID spotId, LocalDate from, LocalDate to) {
        return new LeaseLineInput(null, "ADDITIONAL_PARKING_FEE", new BigDecimal(gross), BigDecimal.ZERO,
                null, null, null, from, to, null, spotId);
    }

    private Unit unit(String number) {
        return tx.execute(s -> fx.createUnit(fx.property(), number));
    }

    private UUID draft(Unit unit, Renter renter, List<LeaseLineInput> lines) {
        return fx.draftLease(unit, renter, CONTRACT_DATE, START, END, lines);
    }

    private List<BookingRequest> reservations(UUID leaseId) {
        return tx.execute(s -> bookings.findContractParking(fx.tenantId(), leaseId));
    }

    private Account leaf(AccountRole role, UUID propertyId) {
        return tx.execute(s -> resolver.resolve(role, propertyId));
    }

    private BigDecimal balanceOf(UUID accountId, UUID leaseId) {
        return tx.execute(s -> ledger.accountLedger(accountId,
                new LedgerFilter(null, null, null, null, leaseId, null)).closingBalance());
    }

    private <T> T inTx(UUID leaseId, Function<Lease, T> f) {
        return tx.execute(s -> f.apply(leaseRepo.findById(leaseId).orElseThrow()));
    }

    private static String code(Throwable t) {
        return ((BusinessRuleViolationException) t).getCode();
    }

    private static String text(byte[] pdf) throws Exception {
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            return new PDFTextStripper().getText(doc).replace(' ', ' ').replaceAll("\\s+", " ");
        }
    }

    // ---- the charge type and the account -----------------------------------

    @Test
    void theChargeTypeCreditsItsOwnRoleWithVatAndIsEarnedOverTheBaysPeriod() {
        var type = tx.execute(s -> chargeTypeService.getByCode("ADDITIONAL_PARKING_FEE"));
        assertThat(type.getRole()).isEqualTo(AccountRole.ADDITIONAL_PARKING_INCOME);
        assertThat(type.isVatApplicableDefault()).isTrue();
        assertThat(type.getRecognition().name()).isEqualTo("RENT_LIKE");

        Account leaf = leaf(AccountRole.ADDITIONAL_PARKING_INCOME, fx.property().getId());
        assertThat(leaf.getName()).isEqualTo("Additional Parking Fee - " + fx.propertyName());
        String parent = tx.execute(s -> leaf(AccountRole.ADDITIONAL_PARKING_INCOME, fx.property().getId())
                .getParent().getCode());
        assertThat(parent).isEqualTo("C-01-01");
        assertThat(leaf.getId()).isNotEqualTo(leaf(AccountRole.PARKING_INCOME, fx.property().getId()).getId());
    }

    // ---- posting -----------------------------------------------------------

    @Test
    void theFeePostsToTheAdditionalParkingLeafOfTheContractsOwnProperty() {
        Property other = fx.createProperty("OTH");
        ParkingSpot b7 = bay(fx.property(), "B-07");
        // 3,660 over 366 days: 10.00 a day.
        UUID leaseId = fx.postedLease(fx.unit(), fx.renter(), CONTRACT_DATE, START, END,
                List.of(line("RENT", "60000"), bayLine("3660", b7.getId(), START, END)), 4, null).lease().getId();

        Account mine = leaf(AccountRole.ADDITIONAL_PARKING_INCOME, fx.property().getId());
        Account theirs = leaf(AccountRole.ADDITIONAL_PARKING_INCOME, other.getId());
        assertThat(mine.getId()).isNotEqualTo(theirs.getId());

        // At posting: deferred to Unearned charges, with 5% VAT charged on top.
        UUID tcoId = inTx(leaseId, Lease::getPostingJournalId);
        List<JournalLine> tco = tx.execute(s -> journalLines.findByEntry_IdOrderByLineNoAsc(tcoId));
        UUID unearned = leaf(AccountRole.UNEARNED_CHARGES, fx.property().getId()).getId();
        assertThat(tco.stream().filter(l -> unearned.equals(l.getAccountId()))
                .map(JournalLine::getCredit).reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo("3660");
        LeaseLineDTO line = leaseService.getLines(leaseId).stream()
                .filter(l -> "ADDITIONAL_PARKING_FEE".equals(l.chargeTypeCode())).findFirst().orElseThrow();
        assertThat(line.vatApplicable()).isTrue();
        assertThat(line.parkingSpotId()).isEqualTo(b7.getId());
        assertThat(line.parkingSpotNumber()).isEqualTo("B-07");

        // March and April earned: 31 + 30 days at 10.00.
        recognition.runTo(LocalDate.of(2027, 4, 30), false);
        assertThat(balanceOf(mine.getId(), leaseId)).isEqualByComparingTo("-610");
        assertThat(balanceOf(theirs.getId(), leaseId)).isEqualByComparingTo("0");
        assertThat(balanceOf(leaf(AccountRole.PARKING_INCOME, fx.property().getId()).getId(), leaseId))
                .isEqualByComparingTo("0");
    }

    // ---- the reservation ---------------------------------------------------

    @Test
    void aBayLineReservesTheBayForItsPeriod_andReSendingTheLinesMovesTheReservation() {
        ParkingSpot b7 = bay(fx.property(), "B-07");
        ParkingSpot b8 = bay(fx.property(), "B-08");
        LocalDate from = LocalDate.of(2027, 6, 1);
        UUID leaseId = draft(fx.unit(), fx.renter(), List.of(line("RENT", "60000"),
                bayLine("1500", b7.getId(), from, END)));

        assertThat(reservations(leaseId)).singleElement().satisfies(b -> {
            assertThat(b.getParkingSpotId()).isEqualTo(b7.getId());
            assertThat(b.getStatus()).isEqualTo(BookingRequestStatus.APPROVED);
            assertThat(b.getPreferredDate()).isEqualTo(from);
            assertThat(b.getPreferredEndDate()).isEqualTo(END);
            assertThat(b.getRenterUserId()).isNull();
            assertThat(b.getUnitId()).isEqualTo(fx.unit().getId());
        });

        // An undated bay line takes the contract's term.
        var dto = fx.draftDto(START, END, List.of(line("RENT", "60000"), bayLine("3000", b8.getId(), null, null)));
        dto.setContractDate(CONTRACT_DATE);
        leaseService.updateDraftLease(leaseId, dto);
        assertThat(reservations(leaseId)).singleElement().satisfies(b -> {
            assertThat(b.getParkingSpotId()).isEqualTo(b8.getId());
            assertThat(b.getPreferredDate()).isEqualTo(START);
            assertThat(b.getPreferredEndDate()).isEqualTo(END);
        });

        // Deleting the draft frees the bay.
        leaseService.deleteDraftLease(leaseId);
        assertThat(jdbc.queryForObject("select count(*) from booking_requests where parking_spot_id = ?",
                Long.class, b8.getId())).isZero();
    }

    @Test
    void aBayBookedOverThePeriodIsRefused_byAnotherContractOrARenterBooking() {
        ParkingSpot b7 = bay(fx.property(), "B-07");
        draft(fx.unit(), fx.renter(), List.of(line("RENT", "60000"),
                bayLine("1500", b7.getId(), START, LocalDate.of(2027, 8, 31))));
        Unit u102 = unit("102");
        Renter second = fx.createRenter("Synthetic Second");

        assertThatThrownBy(() -> draft(u102, second, List.of(line("RENT", "50000"),
                bayLine("1500", b7.getId(), LocalDate.of(2027, 8, 31), END))))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("B-07 is already booked from 01/03/2027 to 31/08/2027")
                .extracting(AdditionalParkingIT::code).isEqualTo("parking.contractBayBooked");

        // The day after is free.
        UUID ok = draft(u102, second, List.of(line("RENT", "50000"),
                bayLine("1500", b7.getId(), LocalDate.of(2027, 9, 1), END)));
        assertThat(reservations(ok)).hasSize(1);

        // A renter's approved booking holds a bay too.
        ParkingSpot b9 = bay(fx.property(), "B-09");
        BookingRequest renterBooking = new BookingRequest();
        renterBooking.setTenantId(fx.tenantId());
        renterBooking.setPropertyId(fx.property().getId());
        renterBooking.setResourceType(BookingResourceType.PARKING_SPOT);
        renterBooking.setParkingSpotId(b9.getId());
        renterBooking.setUnitId(u102.getId());
        renterBooking.setRenterUserId(second.getUserId());
        renterBooking.setPreferredDate(LocalDate.of(2027, 12, 1));
        renterBooking.setPreferredEndDate(LocalDate.of(2027, 12, 31));
        renterBooking.setStatus(BookingRequestStatus.APPROVED);
        bookings.saveAndFlush(renterBooking);
        Unit u103 = unit("103");
        assertThatThrownBy(() -> draft(u103, fx.createRenter("Synthetic Third"), List.of(line("RENT", "50000"),
                bayLine("3000", b9.getId(), START, END))))
                .extracting(AdditionalParkingIT::code).isEqualTo("parking.contractBayBooked");

        // And the database refuses an overlap that skipped the check.
        BookingRequest sneaky = new BookingRequest();
        sneaky.setTenantId(fx.tenantId());
        sneaky.setPropertyId(fx.property().getId());
        sneaky.setResourceType(BookingResourceType.PARKING_SPOT);
        sneaky.setParkingSpotId(b7.getId());
        sneaky.setUnitId(u103.getId());
        sneaky.setRenterUserId(second.getUserId());
        sneaky.setPreferredDate(LocalDate.of(2027, 5, 1));
        sneaky.setPreferredEndDate(LocalDate.of(2027, 5, 2));
        sneaky.setStatus(BookingRequestStatus.APPROVED);
        assertThatThrownBy(() -> bookings.saveAndFlush(sneaky))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    }

    @Test
    void theSameBayTwiceOverOverlappingDatesIsRefused() {
        ParkingSpot b7 = bay(fx.property(), "B-07");
        assertThatThrownBy(() -> draft(fx.unit(), fx.renter(), List.of(line("RENT", "60000"),
                bayLine("1500", b7.getId(), START, LocalDate.of(2027, 8, 31)),
                bayLine("1500", b7.getId(), LocalDate.of(2027, 8, 31), END))))
                .extracting(AdditionalParkingIT::code).isEqualTo("parking.contractBayTwice");
    }

    @Test
    void anAttachedBayIsRefused() {
        ParkingSpot free = attachedBay(fx.unit(), "F-01", null);
        assertThatThrownBy(() -> draft(fx.unit(), fx.renter(), List.of(line("RENT", "60000"),
                bayLine("1500", free.getId(), START, END))))
                .extracting(AdditionalParkingIT::code).isEqualTo("parking.contractBayAttached");
        assertNoReservations();
    }

    @Test
    void aBayInAnotherPropertyIsRefused() {
        Property other = fx.createProperty("OTH");
        ParkingSpot elsewhere = bay(other, "X-01");
        assertThatThrownBy(() -> draft(fx.unit(), fx.renter(), List.of(line("RENT", "60000"),
                bayLine("1500", elsewhere.getId(), START, END))))
                .extracting(AdditionalParkingIT::code).isEqualTo("parking.contractOtherProperty");
        assertNoReservations();
    }

    @Test
    void aVisitorOrInactiveBayIsRefused() {
        ParkingSpot visitor = bay(fx.property(), "V-01");
        visitor.setVisitor(true);
        spotRepo.save(visitor);
        assertThatThrownBy(() -> draft(fx.unit(), fx.renter(), List.of(line("RENT", "60000"),
                bayLine("1500", visitor.getId(), START, END))))
                .extracting(AdditionalParkingIT::code).isEqualTo("parking.contractBayUnavailable");
        ParkingSpot off = bay(fx.property(), "B-09");
        off.setActive(false);
        spotRepo.save(off);
        assertThatThrownBy(() -> draft(fx.unit(), fx.renter(), List.of(line("RENT", "60000"),
                bayLine("1500", off.getId(), START, END))))
                .extracting(AdditionalParkingIT::code).isEqualTo("parking.contractBayUnavailable");
        assertNoReservations();
    }

    @Test
    void aBayPeriodEndingAfterTheTermIsRefused() {
        ParkingSpot b7 = bay(fx.property(), "B-07");
        assertThatThrownBy(() -> draft(fx.unit(), fx.renter(), List.of(line("RENT", "60000"),
                bayLine("1500", b7.getId(), START, END.plusDays(1)))))
                .extracting(AdditionalParkingIT::code).isEqualTo("parking.contractOutsideTerm");
        assertNoReservations();
    }

    @Test
    void aBayPeriodStartingBeforeTheTermIsRefused() {
        ParkingSpot b7 = bay(fx.property(), "B-07");
        assertThatThrownBy(() -> draft(fx.unit(), fx.renter(), List.of(line("RENT", "60000"),
                bayLine("1500", b7.getId(), START.minusDays(1), END))))
                .extracting(AdditionalParkingIT::code).isEqualTo("parking.contractOutsideTerm");
        assertNoReservations();
    }

    @Test
    void onlyAnAdditionalParkingLineMayNameABay() {
        ParkingSpot b7 = bay(fx.property(), "B-07");
        LeaseLineInput onParkingFee = new LeaseLineInput(null, "PARKING_FEE", new BigDecimal("1500"), BigDecimal.ZERO,
                null, null, null, START, END, null, b7.getId());
        assertThatThrownBy(() -> draft(fx.unit(), fx.renter(), List.of(line("RENT", "60000"), onParkingFee)))
                .extracting(AdditionalParkingIT::code).isEqualTo("parking.contractLineType");
        assertNoReservations();
    }

    private void assertNoReservations() {
        assertThat(jdbc.queryForObject("select count(*) from booking_requests where tenant_id = ?",
                Long.class, fx.tenantId())).isZero();
    }

    @Test
    void anotherOrganisationsBayIsNotFound() {
        ParkingSpot theirs = bay(fx.property(), "B-07");
        LeaseTestFixtures other = newFixtures();
        assertThatThrownBy(() -> other.draftLease(other.unit(), other.renter(), CONTRACT_DATE, START, END,
                List.of(line("RENT", "60000"), bayLine("1500", theirs.getId(), START, END))))
                .isInstanceOf(NotFoundException.class);
        // Nor does the other organisation see it among the bays it could rent.
        assertThat(contractParking.availableBays(fx.property().getId(), START, END, null)).isEmpty();
    }

    @Test
    void theOfficeCannotCancelOrReleaseAContractsReservation() {
        ParkingSpot b7 = bay(fx.property(), "B-07");
        UUID leaseId = draft(fx.unit(), fx.renter(), List.of(line("RENT", "60000"),
                bayLine("1500", b7.getId(), START, END)));
        UUID bookingId = reservations(leaseId).get(0).getId();
        assertThatThrownBy(() -> bookingService.cancelByStaff(fx.tenantId(), bookingId, UUID.randomUUID(), "Need it"))
                .extracting(AdditionalParkingIT::code).isEqualTo("booking.contractParking");
        assertThatThrownBy(() -> bookingService.release(fx.tenantId(), bookingId, UUID.randomUUID(), true))
                .extracting(AdditionalParkingIT::code).isEqualTo("booking.contractParking");
    }

    @Test
    void theBaysAContractMayRentLeaveOutAttachedAndBookedBays_butNotItsOwn() {
        ParkingSpot b7 = bay(fx.property(), "B-07");
        ParkingSpot b8 = bay(fx.property(), "B-08");
        attachedBay(fx.unit(), "F-01", null);
        UUID leaseId = draft(fx.unit(), fx.renter(), List.of(line("RENT", "60000"),
                bayLine("1500", b7.getId(), START, END)));

        assertThat(contractParking.availableBays(fx.property().getId(), START, END, null))
                .extracting(ParkingSpot::getSpotNumber).containsExactly("B-08");
        assertThat(contractParking.availableBays(fx.property().getId(), START, END, leaseId))
                .extracting(ParkingSpot::getSpotNumber).containsExactly("B-07", "B-08");
    }

    @Test
    void anEarlyTerminationEndsTheReservationOnTheLastDay() {
        ParkingSpot b7 = bay(fx.property(), "B-07");
        UUID leaseId = fx.postedLease(fx.unit(), fx.renter(), CONTRACT_DATE, START, END,
                List.of(line("RENT", "60000"), bayLine("3660", b7.getId(), START, END)), 4, null).lease().getId();
        LocalDate t = LocalDate.of(2027, 9, 15);
        termination.terminate(leaseId, new TerminateLeaseRequest(t, null, null, "Early exit"), null);
        assertThat(reservations(leaseId)).singleElement()
                .satisfies(b -> assertThat(b.getPreferredEndDate()).isEqualTo(t));
    }

    @Test
    void aTransferEndsTheReservationOnTheMoveDate() {
        ParkingSpot b7 = bay(fx.property(), "B-07");
        UUID a = fx.postedLease(fx.unit(), fx.renter(), CONTRACT_DATE, START, END,
                List.of(line("RENT", "60000"), bayLine("3660", b7.getId(), START, END)), 4, null).lease().getId();
        LocalDate t = LocalDate.of(2027, 6, 30);
        Unit target = unit("205");
        UUID b = transfers.draft(a, new TransferLeaseRequest(t, target.getId(), null, null,
                List.of(line("RENT", "40000")), null), posting).getId();
        // What posting the transfer draft does to the old contract (LeaseTransferService.completeForPosting).
        tx.execute(st -> {
            leaseService.markTransferredOut(leaseRepo.findById(a).orElseThrow(), t,
                    leaseRepo.findById(b).orElseThrow(), null);
            return null;
        });
        assertThat(reservations(a)).singleElement()
                .satisfies(r -> assertThat(r.getPreferredEndDate()).isEqualTo(t));
        // The bay is free again after the move.
        assertThat(contractParking.availableBays(fx.property().getId(), t.plusDays(1), END, null))
                .extracting(ParkingSpot::getSpotNumber).contains("B-07");
    }

    // ---- renewal -----------------------------------------------------------

    @Test
    void aRenewalProposesTheBayForTheNewTermAtItsDayRate() {
        ParkingSpot b7 = bay(fx.property(), "B-07");
        LocalDate from = LocalDate.of(2027, 9, 1);    // 182 days to 29 Feb 2028
        UUID leaseId = fx.postedLease(fx.unit(), fx.renter(), CONTRACT_DATE, START, END,
                List.of(line("RENT", "60000"), bayLine("1820", b7.getId(), from, END)), 4, null).lease().getId();
        LocalDate newStart = LocalDate.of(2028, 3, 1);
        LocalDate newEnd = LocalDate.of(2029, 2, 28);  // 365 days

        RenewLeaseRequest req = new RenewLeaseRequest(LocalDate.of(2027, 12, 1), newStart, newEnd, null, true);
        RenewalPreviewDTO preview = inTx(leaseId, l -> renewal.preview(leaseId, req));
        assertThat(preview.copiedLines()).anySatisfy(l -> {
            assertThat(l.chargeTypeCode()).isEqualTo("ADDITIONAL_PARKING_FEE");
            assertThat(l.parkingSpotNumber()).isEqualTo("B-07");
            assertThat(l.periodStart()).isEqualTo(newStart);
            assertThat(l.periodEnd()).isEqualTo(newEnd);
            assertThat(l.grossAmount()).isEqualByComparingTo("3650.00");
        });

        UUID successor = renewal.renew(leaseId, req).getId();
        assertThat(reservations(successor)).singleElement().satisfies(b -> {
            assertThat(b.getParkingSpotId()).isEqualTo(b7.getId());
            assertThat(b.getPreferredDate()).isEqualTo(newStart);
            assertThat(b.getPreferredEndDate()).isEqualTo(newEnd);
        });
    }

    // ---- the documents -----------------------------------------------------

    /** One free bay (attached to the unit) and one additional bay. */
    private UUID freeAndAdditional() {
        attachedBay(fx.unit(), "F-01", "Dubai A 12345");
        ParkingSpot b7 = bay(fx.property(), "B-07");
        b7.setVehiclePlate("Dubai B 67890");
        spotRepo.save(b7);
        UUID leaseId = draft(fx.unit(), fx.renter(), List.of(line("RENT", "60000"),
                bayLine("1830", b7.getId(), LocalDate.of(2027, 9, 1), END)));
        fx.generateGrid(leaseId, 4, START);
        return leaseId;
    }

    @Test
    void theDldContractPrintsOnlyTheFreeBay() {
        UUID leaseId = freeAndAdditional();
        String html = inTx(leaseId, l -> contracts.renderContractHtml(l, "T-9"));
        assertThat(html).contains("Bay F-01").doesNotContain("B-07");
        // One free bay: clause 17 is the shipped sentence.
        assertThat(html).contains(ContractGenerationService.CLAUSE_17_EN);
    }

    @Test
    void clause17StatesTheFreeBayCountFromTwoBays() {
        attachedBay(fx.unit(), "F-01", null);
        attachedBay(fx.unit(), "F-02", null);
        UUID leaseId = draft(fx.unit(), fx.renter(), List.of(line("RENT", "60000")));
        String html = inTx(leaseId, l -> contracts.renderContractHtml(l, "T-9"));
        assertThat(html).contains("2 Parking Spaces will be allotted with this Flat.")
                .contains("يتم تخصيص موقفين للسيارات لهذه الشقة")
                .doesNotContain(ContractGenerationService.CLAUSE_17_EN)
                .doesNotContain(ContractGenerationService.CLAUSE_17_AR);
        assertThat(ContractGenerationService.freeParkingClause("x " + ContractGenerationService.CLAUSE_17_EN, 0))
                .isEqualTo("x " + ContractGenerationService.CLAUSE_17_EN);
        // One free bay is what the shipped sentence already says: it stays word for word.
        assertThat(ContractGenerationService.freeParkingClause("x " + ContractGenerationService.CLAUSE_17_EN, 1))
                .isEqualTo("x " + ContractGenerationService.CLAUSE_17_EN);
        assertThat(ContractGenerationService.freeParkingClause(ContractGenerationService.CLAUSE_17_AR, 3))
                .isEqualTo("يتم تخصيص 3 مواقف سيارات لهذه الشقة");
    }

    @Test
    void generatingTheContractStoresAParkingContractPerAdditionalBay() throws Exception {
        UUID leaseId = freeAndAdditional();
        contracts.generateContract(leaseId);
        Long number = inTx(leaseId, Lease::getContractNumber);

        List<LeaseDocumentDTO> docs = contracts.getDocuments(leaseId);
        assertThat(docs).extracting(LeaseDocumentDTO::getType)
                .containsExactly(DocumentType.CONTRACT, DocumentType.PARKING_CONTRACT);
        LeaseDocumentDTO parking = docs.get(1);
        assertThat(parking.getReference()).isEqualTo(number + "-P1 · B-07");
        assertThat(parking.getLabel()).isEqualTo("Parking contract " + number + "-P1 · B-07");

        String pdf = text(contracts.getDocumentContent(parking.getId()));
        assertThat(pdf).contains("Parking Contract No. : " + number + "-P1")
                .contains("Tenancy Contract No. : " + number)
                .contains("B-07").contains("Dubai B 67890")
                .contains("01 Sep 2027").contains("29 Feb 2028")
                .contains("1,830.00").contains("91.50").contains("1,921.50")
                .contains(fx.renter().getNameEn())
                .doesNotContain("F-01");

        // Regenerating replaces it rather than adding a second.
        contracts.generateContract(leaseId);
        assertThat(contracts.getDocuments(leaseId)).extracting(LeaseDocumentDTO::getType)
                .containsExactly(DocumentType.CONTRACT, DocumentType.PARKING_CONTRACT);
    }

    @Test
    void thePackCarriesTheParkingContractAndItsFeeByRole() throws Exception {
        UUID leaseId = freeAndAdditional();
        byte[] pack = packs.pack(leaseId).pdf();
        String all = text(pack);
        assertThat(all).contains("Parking Contract No. : DRAFT-P1");

        ContractPackService.Terms terms = inTx(leaseId, packs::terms);
        assertThat(terms.additionalParkingFee()).isEqualByComparingTo("1830");
        assertThat(terms.parkingFee()).isEqualByComparingTo("0");

        // A plain parking-role line is the parking fee; one an organisation named "additional"
        // before changeset 219 still counts as additional parking.
        Unit u102 = unit("102");
        UUID other = draft(u102, fx.createRenter("Synthetic Other"), List.of(line("RENT", "50000"),
                line("PARKING_FEE", "1200")));
        ContractPackService.Terms otherTerms = inTx(other, packs::terms);
        assertThat(otherTerms.parkingFee()).isEqualByComparingTo("1200");
        assertThat(otherTerms.additionalParkingFee()).isEqualByComparingTo("0");
        jdbc.update("update charge_types set name_en = 'Additional parking (old)' where tenant_id = ? and code = 'PARKING_FEE'",
                fx.tenantId());
        ContractPackService.Terms legacy = inTx(other, packs::terms);
        assertThat(legacy.parkingFee()).isEqualByComparingTo("0");
        assertThat(legacy.additionalParkingFee()).isEqualByComparingTo("1200");
    }

    // ---- PR #533 review round 1 ---------------------------------------------

    /** I1: a transfer that sends no lines carries the rent, not the bay's fee: the move frees the bay. */
    @Test
    void aTransferWithNoLinesSentCarriesNeitherTheBayNorItsFee() {
        ParkingSpot b7 = bay(fx.property(), "B-07");
        UUID a = fx.postedLease(fx.unit(), fx.renter(), CONTRACT_DATE, START, END,
                List.of(line("RENT", "60000"), bayLine("3660", b7.getId(), START, END)), 4, null).lease().getId();
        LocalDate t = LocalDate.of(2027, 6, 30);
        Unit target = unit("205");
        UUID b = transfers.draft(a, new TransferLeaseRequest(t, target.getId(), null, null, null, null), posting).getId();

        assertThat(leaseService.getLines(b)).extracting(LeaseLineDTO::chargeTypeCode)
                .contains("RENT").doesNotContain("ADDITIONAL_PARKING_FEE");
        assertThat(leaseService.getLines(b)).allSatisfy(l -> assertThat(l.parkingSpotId()).isNull());
        assertThat(reservations(b)).isEmpty();
        tx.execute(st -> {
            leaseService.markTransferredOut(leaseRepo.findById(a).orElseThrow(), t,
                    leaseRepo.findById(b).orElseThrow(), null);
            return null;
        });
        assertThat(contractParking.availableBays(fx.property().getId(), t.plusDays(1), END, null))
                .extracting(ParkingSpot::getSpotNumber).contains("B-07");
    }

    /** M1: an additional-parking line must name its bay; a bay on any other line stays refused. */
    @Test
    void anAdditionalParkingLineWithoutABayIsRefused() {
        assertThatThrownBy(() -> draft(fx.unit(), fx.renter(), List.of(line("RENT", "60000"),
                bayLine("1500", null, START, END))))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("must name the bay it rents")
                .extracting(AdditionalParkingIT::code).isEqualTo("parking.contractBayRequired");
        ParkingSpot b7 = bay(fx.property(), "B-07");
        assertThatThrownBy(() -> draft(fx.unit(), fx.renter(), List.of(line("RENT", "60000"),
                new LeaseLineInput(null, "PARKING_FEE", new BigDecimal("1500"), BigDecimal.ZERO,
                        null, null, null, START, END, null, b7.getId()))))
                .extracting(AdditionalParkingIT::code).isEqualTo("parking.contractLineType");
    }

    private UUID lineIdOf(UUID leaseId, String code) {
        return leaseService.getLines(leaseId).stream().filter(l -> code.equals(l.chargeTypeCode()))
                .map(LeaseLineDTO::id).findFirst().orElseThrow();
    }

    /** M2: a credit addendum that takes the bay's fee to zero frees the bay from its effective date. */
    @Test
    void aCreditAddendumThatZeroesTheBayFreesItFromItsEffectiveDate() {
        ParkingSpot b7 = bay(fx.property(), "B-07");
        UUID leaseId = fx.postedLease(fx.unit(), fx.renter(), CONTRACT_DATE, START, END,
                List.of(line("RENT", "60000"), bayLine("3660", b7.getId(), START, END)), 4, null).lease().getId();
        LocalDate e = LocalDate.of(2027, 9, 1);
        reductions.reduce(leaseId, new com.datagami.rentaxis.api.dto.lease.ReduceLeaseRequest(e,
                LocalDate.of(2027, 8, 20), "Bay handed back", null,
                List.of(new com.datagami.rentaxis.api.dto.lease.ReduceLeaseRequest.LineReduction(
                        lineIdOf(leaseId, "ADDITIONAL_PARKING_FEE"), BigDecimal.ZERO)),
                "CREDIT", List.of(), List.of()));

        assertThat(reservations(leaseId)).singleElement().satisfies(r -> {
            assertThat(r.getPreferredDate()).isEqualTo(START);
            assertThat(r.getPreferredEndDate()).isEqualTo(e.minusDays(1));
        });
        assertThat(contractParking.availableBays(fx.property().getId(), e, END, null))
                .extracting(ParkingSpot::getSpotNumber).contains("B-07");
        // Another contract may rent it from that day.
        Unit u102 = unit("102");
        UUID next = draft(u102, fx.createRenter("Synthetic Next"), List.of(line("RENT", "50000"),
                bayLine("1500", b7.getId(), e, END)));
        assertThat(reservations(next)).hasSize(1);
    }

    /**
     * M3: a bay the contract already holds is not checked for rentable again on a
     * re-save with the same bay and dates, so a bay deactivated since (before the
     * refusal below existed) does not block every later amendment.
     */
    @Test
    void aHeldBayDeactivatedSinceDoesNotBlockAReSave_butANewOneIsStillChecked() {
        ParkingSpot b7 = bay(fx.property(), "B-07");
        UUID leaseId = draft(fx.unit(), fx.renter(), List.of(line("RENT", "60000"),
                bayLine("1500", b7.getId(), START, END)));
        jdbc.update("update parking_spots set active = false where id = ?", b7.getId());

        var same = fx.draftDto(START, END, List.of(line("RENT", "61000"), bayLine("1500", b7.getId(), START, END)));
        same.setContractDate(CONTRACT_DATE);
        leaseService.updateDraftLease(leaseId, same);
        assertThat(reservations(leaseId)).singleElement()
                .satisfies(r -> assertThat(r.getPreferredEndDate()).isEqualTo(END));

        // A different start is a new rental of an inactive bay: checked, and refused.
        var moved = fx.draftDto(START, END, List.of(line("RENT", "61000"),
                bayLine("1500", b7.getId(), START.plusDays(1), END)));
        moved.setContractDate(CONTRACT_DATE);
        assertThatThrownBy(() -> leaseService.updateDraftLease(leaseId, moved))
                .extracting(AdditionalParkingIT::code).isEqualTo("parking.contractBayUnavailable");
    }

    /** M3: a bay a contract rents today or later cannot be deactivated, by either door. */
    @Test
    void aBayAContractRentsCannotBeDeactivated() {
        ParkingSpot b7 = bay(fx.property(), "B-07");
        draft(fx.unit(), fx.renter(), List.of(line("RENT", "60000"), bayLine("1500", b7.getId(), START, END)));
        assertThatThrownBy(() -> facilities.deactivateParkingSpot(fx.tenantId(), b7.getId()))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("B-07 is rented on contract")
                .hasMessageContaining("until 29/02/2028")
                .extracting(AdditionalParkingIT::code).isEqualTo("parking.contractBayHeld");
        assertThatThrownBy(() -> facilities.updateParkingSpot(fx.tenantId(), b7.getId(),
                new com.datagami.rentaxis.api.dto.ParkingSpotUpdateRequest(null, null, null, false, null, null,
                        null, null, null, null, null, null, null, null)))
                .extracting(AdditionalParkingIT::code).isEqualTo("parking.contractBayHeld");
        assertThat(jdbc.queryForObject("select active from parking_spots where id = ?", Boolean.class, b7.getId())).isTrue();
        // A bay no contract rents deactivates as before.
        ParkingSpot b8 = bay(fx.property(), "B-08");
        facilities.deactivateParkingSpot(fx.tenantId(), b8.getId());
        assertThat(jdbc.queryForObject("select active from parking_spots where id = ?", Boolean.class, b8.getId())).isFalse();
    }

    private List<Integer> parkingSeqs(UUID leaseId) {
        return jdbc.queryForList("select l.parking_seq from lease_lines l join parking_spots s on s.id = l.parking_spot_id"
                + " where l.lease_id = ? order by s.spot_number", Integer.class, leaseId);
    }

    /** M5: a bay's parking-contract number is its own: removing another never renumbers it, nor is a number reused. */
    @Test
    void aBaysParkingContractNumberSurvivesTheRemovalOfAnother() {
        ParkingSpot b7 = bay(fx.property(), "B-07");
        ParkingSpot b8 = bay(fx.property(), "B-08");
        ParkingSpot b9 = bay(fx.property(), "B-09");
        UUID leaseId = draft(fx.unit(), fx.renter(), List.of(line("RENT", "60000"),
                bayLine("1500", b7.getId(), START, END), bayLine("1500", b8.getId(), START, END)));
        assertThat(parkingSeqs(leaseId)).containsExactly(1, 2);

        var without7 = fx.draftDto(START, END, List.of(line("RENT", "60000"),
                bayLine("1500", b8.getId(), START, END), bayLine("1500", b9.getId(), START, END)));
        without7.setContractDate(CONTRACT_DATE);
        leaseService.updateDraftLease(leaseId, without7);
        // B-08 keeps P2; B-09 is new and takes P3, not B-07's P1.
        assertThat(parkingSeqs(leaseId)).containsExactly(2, 3);
        List<String> numbers = inTx(leaseId, l -> contracts.renderParkingContracts(l, "40", false))
                .stream().map(r -> r.number() + " " + r.bay()).toList();
        assertThat(numbers).containsExactly("40-P2 B-08", "40-P3 B-09");
    }

    /** M5: an addendum that rents a bay on a signed contract stores that bay's parking contract. */
    @Test
    void anAddendumThatRentsABayStoresItsParkingContract() throws Exception {
        ParkingSpot b7 = bay(fx.property(), "B-07");
        ParkingSpot b8 = bay(fx.property(), "B-08");
        UUID leaseId = fx.postedLease(fx.unit(), fx.renter(), CONTRACT_DATE, START, END,
                List.of(line("RENT", "60000"), bayLine("3660", b7.getId(), START, END)), 4, null).lease().getId();
        Long number = inTx(leaseId, Lease::getContractNumber);
        LocalDate from = LocalDate.of(2027, 9, 1);   // 182 days at 10.00 = 1,820 + 91 VAT
        variations.addCharge(leaseId, new com.datagami.rentaxis.api.dto.lease.AddChargeRequest(from,
                LocalDate.of(2027, 8, 20), null, "Second bay",
                List.of(bayLine("1820", b8.getId(), from, END)),
                List.of(LeaseTestFixtures.chequeRow("1911", from))));

        assertThat(reservations(leaseId)).extracting(BookingRequest::getParkingSpotId)
                .containsExactlyInAnyOrder(b7.getId(), b8.getId());
        List<LeaseDocumentDTO> parking = contracts.getDocuments(leaseId).stream()
                .filter(d -> d.getType() == DocumentType.PARKING_CONTRACT).toList();
        // B-07's from the signed contract saved at posting; B-08's from the addendum, numbered after it.
        assertThat(parking).extracting(LeaseDocumentDTO::getReference)
                .containsExactly(number + "-P1 · B-07", number + "-P2 · B-08");
        assertThat(text(contracts.getDocumentContent(parking.get(1).getId())))
                .contains("Parking Contract No. : " + number + "-P2").contains("B-08").doesNotContain("B-07");
    }

    /** An extension cannot rent a bay: refused with its own sentence, not "outside the term". */
    @Test
    void anExtensionThatNamesABayIsRefused() {
        ParkingSpot b7 = bay(fx.property(), "B-07");
        UUID leaseId = fx.postedLease(fx.unit(), fx.renter(), CONTRACT_DATE, START, END,
                List.of(line("RENT", "60000")), 4, null).lease().getId();
        LocalDate newEnd = LocalDate.of(2028, 5, 31);
        assertThatThrownBy(() -> renewal.extend(leaseId, new com.datagami.rentaxis.api.dto.lease.ExtendLeaseRequest(
                newEnd, LocalDate.of(2027, 12, 1),
                List.of(line("RENT", "15000"), bayLine("920", b7.getId(), END.plusDays(1), newEnd)),
                List.of(LeaseTestFixtures.chequeRow("15966", END.plusDays(1))))))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessage("An extension cannot rent a parking bay. Add the bay with an addendum.")
                .extracting(AdditionalParkingIT::code).isEqualTo("parking.extensionBay");
        assertThat(reservations(leaseId)).isEmpty();
    }

    // ---- changeset 219 -----------------------------------------------------

    @Test
    void changeset219GivesAnExistingPropertyItsLeafAndAnExistingCatalogueTheChargeType() throws Exception {
        UUID t = fx.tenantId();
        UUID propertyId = fx.property().getId();
        // As before changeset 219: no template row, no leaf, no mapping, no charge type.
        jdbc.update("delete from property_account_mappings where tenant_id = ? and role = 'ADDITIONAL_PARKING_INCOME'", t);
        jdbc.update("delete from property_account_template_rows where tenant_id = ? and role = 'ADDITIONAL_PARKING_INCOME'", t);
        jdbc.update("delete from accounts where tenant_id = ? and report_line = 'ADDITIONAL_PARKING_INCOME'", t);
        jdbc.update("delete from charge_types where tenant_id = ? and code = 'ADDITIONAL_PARKING_FEE'", t);

        assertThat(runChangeset219Backfill()).isEqualTo(3);

        assertThat(jdbc.queryForObject("select count(*) from charge_types where tenant_id = ? and code = 'ADDITIONAL_PARKING_FEE'"
                + " and role = 'ADDITIONAL_PARKING_INCOME' and vat_applicable_default and recognition = 'RENT_LIKE'",
                Long.class, t)).isEqualTo(1L);
        Account leaf = leaf(AccountRole.ADDITIONAL_PARKING_INCOME, propertyId);
        assertThat(leaf.getName()).isEqualTo("Additional Parking Fee - " + fx.propertyName());
        assertThat(leaf.getCode()).isEqualTo("C-01-01-AP001");
        assertThat(jdbc.queryForObject("select report_line from accounts where id = ?", String.class, leaf.getId()))
                .isEqualTo("ADDITIONAL_PARKING_INCOME");
        // A property created afterwards gets its leaf from the template row.
        Property later = fx.createProperty("LTR");
        assertThat(leaf(AccountRole.ADDITIONAL_PARKING_INCOME, later.getId()).getName())
                .isEqualTo("Additional Parking Fee - " + later.getNameEn());
    }

    /** Re-runs changeset 219's three backfill steps (charge type, template row, leaves) as SQL; the count run. */
    private int runChangeset219Backfill() throws Exception {
        String yaml = new String(getClass().getResourceAsStream(
                "/db/changelog/changesets/219-additional-parking.yaml").readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?s)comment: (ADDITIONAL_PARKING_FEE for|ADDITIONAL_PARKING_INCOME template|One leaf per)[^\\n]*\\n\\s+sql: \\|\\n(.*?)(?=\\n        - sql:|\\n      rollback:)")
                .matcher(yaml);
        int run = 0;
        while (m.find()) {
            for (String stmt : m.group(2).split(";\\s*\\n")) if (!stmt.isBlank()) jdbc.update(stmt);
            run++;
        }
        return run;
    }

    /** As before changeset 219: no template row, no leaf, no mapping, no additional-parking charge type. */
    private void unprovision(UUID t) {
        jdbc.update("delete from property_account_mappings where tenant_id = ? and role = 'ADDITIONAL_PARKING_INCOME'", t);
        jdbc.update("delete from property_account_template_rows where tenant_id = ? and role = 'ADDITIONAL_PARKING_INCOME'", t);
        jdbc.update("delete from accounts where tenant_id = ? and report_line = 'ADDITIONAL_PARKING_INCOME'", t);
        jdbc.update("delete from charge_types where tenant_id = ? and role = 'ADDITIONAL_PARKING_INCOME'", t);
    }

    /**
     * Review M7b: an organisation whose own ADDITIONAL_PARKING_FEE code is on another role
     * gets the type by role under ADDITIONAL_BAY_FEE — from the changeset and from the
     * seeder — and its own row is left alone; a bay line on the new type works.
     */
    @Test
    void changeset219MatchesTheTypeByRole_soAnOrganisationsOwnCodeOnAnotherRoleIsLeftAlone() throws Exception {
        UUID t = fx.tenantId();
        unprovision(t);
        jdbc.update("insert into charge_types (id, tenant_id, code, name_en, role, behaviour, recognition,"
                + " vat_applicable_default, active, display_order) values (gen_random_uuid(), ?, 'ADDITIONAL_PARKING_FEE',"
                + " 'Our extra parking', 'PARKING_INCOME', 'FEE', 'RENT_LIKE', false, true, 61)", t);

        runChangeset219Backfill();
        assertThat(jdbc.queryForList("select code || ':' || role from charge_types where tenant_id = ?"
                + " and code in ('ADDITIONAL_PARKING_FEE', 'ADDITIONAL_BAY_FEE') order by code", String.class, t))
                .containsExactly("ADDITIONAL_BAY_FEE:ADDITIONAL_PARKING_INCOME", "ADDITIONAL_PARKING_FEE:PARKING_INCOME");
        // Run again: nothing more.
        runChangeset219Backfill();
        assertThat(jdbc.queryForObject("select count(*) from charge_types where tenant_id = ? and role = 'ADDITIONAL_PARKING_INCOME'",
                Long.class, t)).isEqualTo(1L);

        // The seeder does the same for an organisation it finds that way.
        jdbc.update("delete from charge_types where tenant_id = ? and role = 'ADDITIONAL_PARKING_INCOME'", t);
        tx.executeWithoutResult(s -> chargeTypeService.seedDefaults());
        assertThat(jdbc.queryForObject("select code from charge_types where tenant_id = ? and role = 'ADDITIONAL_PARKING_INCOME'",
                String.class, t)).isEqualTo("ADDITIONAL_BAY_FEE");

        // A bay is rented on the role's type, whatever its code.
        ParkingSpot b7 = bay(fx.property(), "B-07");
        UUID leaseId = draft(fx.unit(), fx.renter(), List.of(line("RENT", "60000"),
                new LeaseLineInput(null, "ADDITIONAL_BAY_FEE", new BigDecimal("1500"), BigDecimal.ZERO,
                        null, null, null, START, END, null, b7.getId())));
        assertThat(reservations(leaseId)).hasSize(1);
    }

    /** Review M7a/c: an organisation whose C-01-01 group is missing or archived gets no type it could never post. */
    @Test
    void changeset219SkipsAnOrganisationWhoseIncomeGroupIsArchived() throws Exception {
        UUID t = fx.tenantId();
        unprovision(t);
        jdbc.update("update accounts set is_active = false where tenant_id = ? and code = 'C-01-01'", t);
        runChangeset219Backfill();
        assertThat(jdbc.queryForObject("select count(*) from charge_types where tenant_id = ? and role = 'ADDITIONAL_PARKING_INCOME'",
                Long.class, t)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from accounts where tenant_id = ? and report_line = 'ADDITIONAL_PARKING_INCOME'",
                Long.class, t)).isZero();
        jdbc.update("update accounts set is_active = true where tenant_id = ? and code = 'C-01-01'", t);
    }
}
