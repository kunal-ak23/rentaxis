package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.lease.LeaseLineInput;
import com.datagami.rentaxis.api.dto.lease.RenewLeaseRequest;
import com.datagami.rentaxis.api.dto.lease.RenewalPreviewDTO;
import com.datagami.rentaxis.api.dto.LeaseDTO;
import com.datagami.rentaxis.core.service.ledger.AccountResolver;
import com.datagami.rentaxis.core.service.ledger.PostingRequest;
import com.datagami.rentaxis.core.service.ledger.PostingService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.service.lease.LeaseChequeRegistrar;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.service.lease.LeaseRenewalService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Account;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.RenewalIndexCheck;
import com.datagami.rentaxis.domain.entity.Renter;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.AccountRole;
import com.datagami.rentaxis.domain.entity.enums.JournalDocType;
import com.datagami.rentaxis.domain.entity.enums.JournalSourceType;
import com.datagami.rentaxis.domain.entity.enums.UnitType;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.RenewalIndexCheckRepository;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Client, 5 Dec 2026: "when we download the contract it must come as one pack" —
 * the tenancy form, the addendum, the lease agreement (saying New or Renewal, with
 * the unit type), then the new-lease approval sheet or the renewal approval form,
 * then the lease checklist, every field the system knows filled in. Synthetic
 * names and figures only.
 */
@SpringBootTest
class ContractPackIT extends AbstractPostgresIT {

    @Autowired LeaseService leaseService;
    @Autowired LeaseRenewalService renewal;
    @Autowired LeasePostingService posting;
    @Autowired ChequeGenerationService chequeGeneration;
    @Autowired ContractGenerationService contracts;
    @Autowired ContractPackService packs;
    @Autowired AccountService accountService;
    @Autowired LeaseRepository leaseRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired RenterRepository renterRepo;
    @Autowired RenewalIndexCheckRepository indexChecks;
    @Autowired PropertyService propertyService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired ChargeTypeService chargeTypeService;
    @Autowired AccountResolver resolver;
    @Autowired PostingService postingService;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;

    private static final LocalDate Y1_START = LocalDate.of(2027, 1, 1);
    private static final LocalDate Y1_END = LocalDate.of(2027, 12, 31);

    private LeaseTestFixtures fixtures;
    /** The unit's previous contract in {@link #newLeaseScene}. */
    private UUID previousId;

    @BeforeEach
    void setUp() {
        fixtures = newFixtures();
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

    // ---- the new-lease pack ------------------------------------------------

    /**
     * Unit 101 (1 bed) was let at 60,000 for 2027 and has stood empty since. The new
     * contract lets it from 15 Jan 2028 at 66,000. In the building: 102 (1 bed) at
     * 70,000 a year (plus a 5,000 step from July, which is not its contract rent), 103
     * (1 bed) at 40,000 for six months (80,662.98 a year), 104 (2 bed) at 90,000; 105
     * (1 bed) and 106 (2 bed) empty.
     */
    private Lease newLeaseScene() {
        Unit u101 = fixtures.unit();
        UUID previous = fixtures.postedLease(u101, fixtures.renter(), LocalDate.of(2026, 12, 10), Y1_START, Y1_END,
                List.of(line("RENT", "60000")), 4, null).lease().getId();
        jdbc.update("update leases set status = 'EXPIRED' where id = ?", previous);
        previousId = previous;
        jdbc.update("update units set status = 'VACANT' where id = ?", u101.getId());

        fixtures.postedLease(unit("102", UnitType.BHK1), fixtures.createRenter("Synthetic Renter 102"),
                LocalDate.of(2026, 12, 10), Y1_START, Y1_END,
                List.of(line("RENT", "70000"),
                        LeaseTestFixtures.linePeriod("RENT", "5000", LocalDate.of(2027, 7, 1), Y1_END)), 4, null);
        postedOn(unit("103", UnitType.BHK1), "40000", Y1_START, LocalDate.of(2027, 6, 30));
        postedOn(unit("104", UnitType.BHK2), "90000", Y1_START, Y1_END);
        unit("105", UnitType.BHK1);
        unit("106", UnitType.BHK2);

        Renter newcomer = fixtures.createRenter("Synthetic Newcomer");
        UUID id = fixtures.draftLease(u101, newcomer, LocalDate.of(2026, 12, 20),
                LocalDate.of(2028, 1, 15), LocalDate.of(2029, 1, 14),
                List.of(line("RENT", "66000"), line("ADMIN_FEE", "1050"), line("SECURITY_DEPOSIT", "5000")));
        fixtures.generateGrid(id, 4, LocalDate.of(2028, 1, 15));
        return leaseRepo.findById(id).orElseThrow();
    }

    @Test
    void theBuildingFiguresOfANewLeaseAreComputedFromTheBuilding() {
        Lease lease = newLeaseScene();

        ContractPackService.BuildingStats stats = inTx(lease, packs::buildingStats);
        // 102 and 103 are the live one-bed contracts; 103's six months are stated per year.
        assertThat(stats.comparables()).isEqualTo(2);
        assertThat(stats.averageRent()).isEqualByComparingTo("75331.49");
        assertThat(stats.maxRent()).isEqualByComparingTo("80662.98");
        assertThat(stats.minRent()).isEqualByComparingTo("70000.00");
        // 101 (this contract's unit, still empty), 105 and 106; of them 101 and 105 are one-beds.
        assertThat(stats.vacantAll()).isEqualTo(3);
        assertThat(stats.vacantSameType()).isEqualTo(2);

        ContractPackService.PreviousLetting prev = inTx(lease, l -> packs.previousLetting(l).orElseThrow());
        assertThat(prev.annualRent()).isEqualByComparingTo("60000");
        assertThat(prev.start()).isEqualTo(Y1_START);
        assertThat(prev.end()).isEqualTo(Y1_END);
        // Empty from 1 Jan 2028 to 14 Jan 2028.
        assertThat(prev.daysVacant()).isEqualTo(14L);
    }

    /** Review r1 #3: the outgoing tenant on notice on this very unit is not a comparable of it. */
    /** Review r2 #4: a live contract with no RENT line says nothing about rents; it is skipped, not averaged in as 0. */
    @Test
    void aLiveContractWithNoRentLineIsNotAComparable() {
        Lease lease = newLeaseScene();
        Renter r = fixtures.createRenter("Synthetic Renter 107");
        UUID noRent = fixtures.postedLease(unit("107", UnitType.BHK1), r, LocalDate.of(2026, 12, 10), Y1_START, Y1_END,
                List.of(line("RENT", "50000"), line("ADMIN_FEE", "500")), 4, null).lease().getId();
        jdbc.update("update lease_lines set charge_type_id = (select id from charge_types where tenant_id = ? and code = 'ADMIN_FEE')"
                + " where lease_id = ? and charge_type_id = (select id from charge_types where tenant_id = ? and code = 'RENT')",
                fixtures.tenantId(), noRent, fixtures.tenantId());

        ContractPackService.BuildingStats stats = inTx(lease, packs::buildingStats);
        assertThat(stats.comparables()).isEqualTo(2);
        assertThat(stats.averageRent()).isEqualByComparingTo("75331.49");
        assertThat(stats.minRent()).isEqualByComparingTo("70000.00");
    }

    @Test
    void theOutgoingTenantOnTheSameUnitIsNotAComparable() {
        Lease lease = newLeaseScene();
        jdbc.update("update leases set status = 'NOTICE_GIVEN' where id = ?", previousId);

        ContractPackService.BuildingStats stats = inTx(lease, packs::buildingStats);
        assertThat(stats.comparables()).isEqualTo(2);
        assertThat(stats.averageRent()).isEqualByComparingTo("75331.49");
        assertThat(stats.minRent()).isEqualByComparingTo("70000.00");
    }

    @Test
    void theNewLeaseSheetIsFilledFromTheContractAndTheBuilding() {
        Lease lease = newLeaseScene();
        String html = inTx(lease, l -> packs.approvalHtml(l, "77"));

        assertThat(html).contains("NEW LEASE RENT APPROVAL FORM").doesNotContain("RENEWAL APPROVAL FORM")
                .contains("Synthetic Newcomer")
                .contains("15 Jan 2028").contains("14 Jan 2029").contains("20 Dec 2026")
                .contains("1 Bedroom + Hall (1BHK)")
                .contains("75,331.49").contains("(2 active contracts)")
                // last rent, offered rent, and the deviation between them
                .contains("60,000.00").contains("66,000.00").contains("+6,000.00 (+10.00%)")
                .contains("01 Jan 2027").contains("31 Dec 2027")
                // professional fee as proposed
                .contains("1,050.00");
        assertThat(cell(html, "Vacant units - All")).isEqualTo("3");
        assertThat(cell(html, "Vacant units - Unit Type")).isEqualTo("2");
        assertThat(cell(html, "This Unit vacant for - Days")).isEqualTo("14");
    }

    @Test
    void theChecklistIsFilledAndTicksWhatTheSystemKnows() {
        Lease lease = newLeaseScene();
        String html = inTx(lease, l -> packs.checklistHtml(l, "77"));

        assertThat(html).contains("LEASE CONTRACT PREPARATION CHECKLIST")
                .contains("<span class=\"cb on\">X</span>New").contains("<span class=\"cb\">&#160;</span>Renewal")
                .contains("<span class=\"cb on\">X</span>Residential")
                .contains("Unit Type: <b>1 Bedroom + Hall (1BHK)</b>")
                .contains("Unit No.: <b>101</b>")
                .contains("Annual Rent: AED <b>66,000.00</b>")
                .contains("Security Deposit: AED <b>5,000.00</b>")
                .contains("Administration Fee: AED <b>1,050.00</b>")
                .contains("Previous Annual Rent: AED <b></b>")
                // four rent instalments by cheque, plus the fee and the deposit
                .contains("Rent Received: <b>6</b> Cheques")
                .contains("<span class=\"cb on\">X</span>4")
                // payee: the organisation's name (no payee names in Settings)
                .contains("Cheques payable to <b>" + orgName() + "</b>");
    }

    @Test
    void theNewLeasePackIsOnePdfInTheClientsOrder() throws Exception {
        Lease lease = newLeaseScene();
        byte[] pdf = packs.pack(lease.getId()).pdf();
        String text = text(pdf);

        assertInOrder(text, "TENANCY CONTRACT", "ADDITIONAL TERMS AND CONDITIONS", "LEASE AGREEMENT",
                "Contract Type : NEW", "Unit Type : 1 Bedroom + Hall (1BHK)",
                "NEW LEASE RENT APPROVAL FORM", "LEASE CONTRACT PREPARATION CHECKLIST");
        assertThat(text).doesNotContain("RENEWAL APPROVAL FORM").doesNotContain("Contract Type : RENEWAL");
        assertEachFormIsOnePage(lease, pdf);
        savePdf(pdf, "pack-sample-new.pdf");
    }

    // ---- the renewal pack --------------------------------------------------

    /** Whether the next renewalScene carries the previous deposit forward (default: no). */
    private boolean carryDeposit;

    /** 2027 at 60,000 on four cheques (one bounced); renewed for 2028 at 63,000 on six; index says 65,000 average, cap 63,000. */
    private Lease renewalScene() {
        return renewalScene(Y1_START, Y1_END, LocalDate.of(2027, 11, 20), LocalDate.of(2028, 1, 1),
                LocalDate.of(2028, 12, 31), "63000", true);
    }

    /**
     * A contract on unit 101 for {@code prevStart..prevEnd} (60,000 rent line, admin
     * fee 500, deposit 4,000, four cheques, the first bounced), renewed in AMOUNT mode
     * at {@code newRent} for {@code newStart..newEnd} on six cheques; unit 102 (1 bed)
     * let at 70,000 for the building figures.
     */
    private Lease renewalScene(LocalDate prevStart, LocalDate prevEnd, LocalDate renewedOn, LocalDate newStart,
                               LocalDate newEnd, String newRent, boolean indexCheck) {
        return renewalScene(prevStart, prevEnd, "60000", renewedOn, newStart, newEnd, newRent, indexCheck);
    }

    private Lease renewalScene(LocalDate prevStart, LocalDate prevEnd, String prevRent, LocalDate renewedOn,
                               LocalDate newStart, LocalDate newEnd, String newRent, boolean indexCheck) {
        UUID previous = fixtures.postedLease(LocalDate.of(2026, 12, 10), prevStart, prevEnd,
                List.of(line("RENT", prevRent), line("ADMIN_FEE", "500"), line("SECURITY_DEPOSIT", "4000")),
                4, null).lease().getId();
        jdbc.update("update cheques set status = 'BOUNCED', bounced_at = ? where lease_id = ? and seq_no ="
                + " (select min(seq_no) from cheques where lease_id = ?)", LocalDate.of(2027, 3, 1), previous, previous);
        postedOn(unit("102", UnitType.BHK1), "70000", Y1_START, Y1_END);

        UUID successor = renewal.renew(previous, new RenewLeaseRequest(renewedOn, newStart, newEnd, null, carryDeposit,
                new RenewLeaseRequest.RentChange(RenewLeaseRequest.RentChange.Mode.AMOUNT, null, new BigDecimal(newRent)),
                null, null)).getId();
        fixtures.generateGrid(successor, 6, newStart);

        if (indexCheck) {
            RenewalIndexCheck c = new RenewalIndexCheck();
            c.setTenantId(fixtures.tenantId());
            c.setLeaseId(previous);
            c.setSuccessorLeaseId(successor);
            c.setRateSource("RERA");
            c.setRateCheckedOn(LocalDate.of(2027, 11, 1));
            c.setBaseRent(new BigDecimal("60000"));
            c.setAverage(new BigDecimal("65000"));
            c.setGapPercent(new BigDecimal("-7.6923"));
            c.setAllowedPercent(5);
            c.setCapRent(new BigDecimal("63000"));
            c.setNewRent(new BigDecimal("63000"));
            c.setAboveCap(false);
            c.setDecidedAt(Instant.now());
            indexChecks.save(c);
        }
        return leaseRepo.findById(successor).orElseThrow();
    }

    @Test
    void theRenewalFormIsFilledFromBothContractsAndTheIndex() {
        Lease lease = renewalScene();
        String html = inTx(lease, l -> packs.approvalHtml(l, "78"));

        assertThat(html).contains("TENANT LEASE RENEWAL APPROVAL FORM").doesNotContain("NEW LEASE RENT APPROVAL FORM")
                .contains("Test Renter").contains("1 Bedroom + Hall (1BHK)")
                .contains("01 Jan 2028").contains("31 Dec 2028");
        assertThat(cell(html, "Current Annual Rent (AED)")).isEqualTo("60,000.00");
        assertThat(cell(html, "Current No. of Cheques")).isEqualTo("4");
        assertThat(cell(html, "Current Admin Fee (AED)")).isEqualTo("500.00");
        assertThat(cell(html, "Security Deposit (AED)")).isEqualTo("4,000.00");
        assertThat(cell(html, "Proposed Annual Rent (AED)")).isEqualTo("63,000.00");
        assertThat(cell(html, "Proposed No. of Cheques")).isEqualTo("6");
        assertThat(cell(html, "RERA Rental Reference (AED)")).isEqualTo("65,000.00");
        assertThat(cell(html, "Rent Increase")).isEqualTo("+5.00%");
        assertThat(cell(html, "Payment Status")).contains("bounced cheques: 1");
        // Not an extension: a full year.
        assertThat(cell(html, "Is it extension of the Contract (&lt;12 months)"))
                .contains("<span class=\"cb\">&#160;</span>Yes").contains("<span class=\"cb on\">X</span>No");
        // RERA cap against the proposed rent: on the cap.
        assertThat(html).contains("+0.00 (0.00%)");
        // Notice sent / days served are not held: blank.
        assertThat(cell(html, "Date of renewal notice sent to tenant")).isEqualTo("&#160;");
        assertThat(cell(html, "Tenant relationship period")).contains("01 Jan 2027");
        // Review r1 #3: the tenant's own (predecessor) contract is not a comparable; unit 102 is.
        assertThat(cell(html, "Average rent for same unit type")).startsWith("70,000.00").contains("(1)");
        assertThat(cell(html, "Minimum rent for same unit type")).isEqualTo("70,000.00");
    }

    /**
     * Review r1 #1: a year at 60,000 renewed for six months at 31,500 is 63,173.08 a
     * year — an increase of 5.29%, not the −47.50% of headline against headline.
     */
    @Test
    void anExtensionStatesItsIncreaseFromTheAnnualRents() throws Exception {
        Lease lease = renewalScene(Y1_START, Y1_END, LocalDate.of(2027, 11, 20), LocalDate.of(2028, 1, 1),
                LocalDate.of(2028, 6, 30), "31500", false);
        String html = inTx(lease, l -> packs.approvalHtml(l, "79"));

        assertThat(cell(html, "Current Annual Rent (AED)")).isEqualTo("60,000.00");
        assertThat(cell(html, "Proposed Annual Rent (AED)")).isEqualTo("63,173.08");
        assertThat(cell(html, "Rent Increase")).isEqualTo("+5.29%");
        assertThat(cell(html, "Is it extension of the Contract (&lt;12 months)"))
                .contains("<span class=\"cb on\">X</span>Yes");
        assertThat(cell(html, "Extension Period")).isEqualTo("6 months (01 Jan 2028 – 30 Jun 2028)");
        assertThat(cell(html, "Extension Rent (AED)")).isEqualTo("31,500.00");
        assertThat(cell(html, "Extension rent increment")).isEqualTo("+5.29%");
        savePdf(packs.pack(lease.getId()).pdf(), "pack-sample-renewal.pdf");
    }

    /**
     * Review r2 #3: the RERA cap is annualised by the rental index's rule, so the offered rent
     * beside it is too. 1 Jan – 29 Dec 2028 is 364 days: a year by the pack's 360–370-day
     * rule (62,800.00), but 62,972.53 by the index's (365 ÷ 364), which is what the check measured.
     */
    @Test
    void theReraRowStatesTheOfferedRentAsTheIndexAnnualisesIt() {
        Lease lease = renewalScene(Y1_START, Y1_END, LocalDate.of(2027, 11, 20), LocalDate.of(2028, 1, 1),
                LocalDate.of(2028, 12, 29), "62800", true);
        String html = inTx(lease, l -> packs.approvalHtml(l, "83"));

        assertThat(html).contains("<td class=\"k\">RERA approved rent Vs. Actual Rent</td><td>63,000.00</td>"
                + "<td>62,972.53</td><td>-27.47 (-0.04%)</td>");
        // The rest of the form keeps the pack's annual rent.
        assertThat(cell(html, "Proposed Annual Rent (AED)")).isEqualTo("62,800.00");
    }

    /**
     * Review r1 #2: six months at 30,000 is 60,497.24 a year; the checklist's previous
     * rent and the renewal form's current annual rent are that one figure (the stored
     * renewal base is the 30,000 headline).
     */
    @Test
    void thePreviousRentIsTheSameAnnualFigureOnBothForms() {
        Lease lease = renewalScene(Y1_START, LocalDate.of(2027, 6, 30), "30000", LocalDate.of(2027, 6, 1),
                LocalDate.of(2027, 7, 1), LocalDate.of(2028, 6, 30), "63000", false);
        String form = inTx(lease, l -> packs.approvalHtml(l, "80"));
        String checklist = inTx(lease, l -> packs.checklistHtml(l, "80"));

        assertThat(cell(form, "Current Annual Rent (AED)")).isEqualTo("60,497.24");
        assertThat(checklist).contains("Previous Annual Rent: AED <b>60,497.24</b>");
        assertThat(cell(form, "Rent Increase")).isEqualTo("+4.14%");
        assertThat(cell(form, "Is it extension of the Contract (&lt;12 months)"))
                .contains("<span class=\"cb on\">X</span>No");
    }

    @Test
    void theRenewalChecklistCarriesThePreviousRentAndTheIndex() {
        Lease lease = renewalScene();
        String html = inTx(lease, l -> packs.checklistHtml(l, "78"));

        assertThat(html).contains("<span class=\"cb\">&#160;</span>New").contains("<span class=\"cb on\">X</span>Renewal")
                .contains("Previous Annual Rent: AED <b>60,000.00</b>")
                .contains("RERA Rent: AED <b>65,000.00</b>")
                .contains("<b>5% / AED 3,000.00</b>")
                .contains("<span class=\"cb on\">X</span>6");
    }

    @Test
    void aCarriedDepositIsTheDepositTheRenewalHolds() {
        carryDeposit = true;
        Lease lease = renewalScene();
        String html = inTx(lease, l -> packs.checklistHtml(l, "79"));

        assertThat(html).contains("Security Deposit: AED <b>4,000.00 (carried forward)</b>");
    }

    /**
     * Review r2 #1: A (deposit 4,000) renewed as B carrying it, B renewed as C carrying it.
     * Neither B nor C has a DEPOSIT line, so reading C's predecessor's lines gave 0.00. The
     * deposit is what the ledger holds: on B while C is a draft, on C once C has posted
     * (the carry JV moved it there). A super admin (no tenant in context) reads the same.
     */
    @Test
    void aRenewalOfARenewalPrintsTheDepositHeld() {
        carryDeposit = true;
        Lease b = renewalScene();
        posting.post(b.getId());
        UUID c = renewal.renew(b.getId(), new RenewLeaseRequest(LocalDate.of(2027, 11, 25),
                LocalDate.of(2029, 1, 1), LocalDate.of(2029, 12, 31), null, true)).getId();
        fixtures.generateGrid(c, 4, LocalDate.of(2029, 1, 1));
        Lease cLease = leaseRepo.findById(c).orElseThrow();

        assertHolds(cLease, "4,000.00");
        posting.post(c);
        assertHolds(cLease, "4,000.00");

        UUID tenant = TenantContextHolder.getTenantId();
        TenantContextHolder.clear();
        try {
            assertThat(this.<String>inTx(cLease, l -> packs.checklistHtml(l, "81")))
                    .contains("Security Deposit: AED <b>4,000.00 (carried forward)</b>");
            assertThat(TenantContextHolder.getTenantId()).as("the tenant context is restored").isNull();
        } finally {
            TenantContextHolder.setTenantId(tenant);
        }
    }

    /** Review r2 #1: 1,500 of A's 4,000 forfeited before the renewal posts; 2,500 is what is carried. */
    @Test
    void aPartlyForfeitedDepositPrintsWhatIsLeft() {
        carryDeposit = true;
        Lease b = renewalScene();
        UUID a = b.getRenewedFromLeaseId();
        Account deposit = tx.execute(s -> resolver.resolve(AccountRole.SECURITY_DEPOSIT, fixtures.property().getId()));
        Account bank = tx.execute(s -> resolver.resolve(AccountRole.BANK, fixtures.property().getId()));
        tx.executeWithoutResult(s -> {
            PostingRequest.Dimensions dims = LeaseChequeRegistrar.dimensions(leaseRepo.findById(a).orElseThrow(), null);
            postingService.post(PostingRequest.ofPairs(JournalDocType.JV, LocalDate.of(2027, 6, 15),
                    "Part of the deposit forfeited", dims, JournalSourceType.LEASE, a, null,
                    List.of(PostingRequest.pair(
                            PostingRequest.dr(deposit.getId(), new BigDecimal("1500")).withDims(dims),
                            PostingRequest.cr(bank.getId(), new BigDecimal("1500")).withDims(dims)))));
        });

        assertHolds(b, "2,500.00");
        posting.post(b.getId());
        assertHolds(b, "2,500.00");
    }

    /**
     * Review r2 #2: a unit transfer's successor always carries the deposit
     * ({@code LeaseService.createTransferDraft}) and is not a renewal; it printed 0.00.
     * Drafted here in the transfer's shape: on another unit, transferred from A, carrying,
     * with no DEPOSIT line.
     */
    @Test
    void aTransfersChecklistPrintsTheDepositCarriedFromTheOldUnit() {
        UUID a = fixtures.postedLease(LocalDate.of(2026, 12, 10), Y1_START, Y1_END,
                List.of(line("RENT", "60000"), line("SECURITY_DEPOSIT", "4000")), 4, null).lease().getId();
        UUID b = fixtures.draftLease(unit("201", UnitType.BHK1), fixtures.renter(), LocalDate.of(2027, 5, 1),
                LocalDate.of(2027, 6, 1), LocalDate.of(2028, 5, 31), List.of(line("RENT", "62000")));
        jdbc.update("update leases set transferred_from_lease_id = ?, carry_deposit_forward = true where id = ?", a, b);
        Lease lease = leaseRepo.findById(b).orElseThrow();

        String html = inTx(lease, l -> packs.checklistHtml(l, "82"));
        assertThat(html).contains("<span class=\"cb on\">X</span>New")
                .contains("Security Deposit: AED <b>4,000.00 (carried forward)</b>");
    }

    /** The renewal form's current deposit and the checklist's deposit, both the held figure. */
    private void assertHolds(Lease lease, String amount) {
        String checklist = inTx(lease, l -> packs.checklistHtml(l, "81"));
        assertThat(checklist)
                .contains("Security Deposit: AED <b>" + amount + " (carried forward)</b>");
        assertThat(cell(inTx(lease, l -> packs.approvalHtml(l, "81")), "Security Deposit (AED)")).isEqualTo(amount);
    }

    @Test
    void theRenewalPackCarriesTheRenewalFormAndSaysRenewal() throws Exception {
        Lease lease = renewalScene();
        byte[] pdf = packs.pack(lease.getId()).pdf();
        String text = text(pdf);

        assertInOrder(text, "TENANCY CONTRACT", "ADDITIONAL TERMS AND CONDITIONS", "LEASE AGREEMENT",
                "Contract Type : RENEWAL", "Unit Type : 1 Bedroom + Hall (1BHK)",
                "TENANT LEASE RENEWAL APPROVAL FORM", "LEASE CONTRACT PREPARATION CHECKLIST");
        assertThat(text).doesNotContain("NEW LEASE RENT APPROVAL FORM");
        assertEachFormIsOnePage(lease, pdf);
    }

    // ---- the contract itself ------------------------------------------------

    @Test
    void theLeaseAgreementSaysNewOrRenewalAndCarriesTheUnitType() {
        Lease renewed = renewalScene();
        String html = inTx(renewed, l -> contracts.renderContractHtml(l, "T-1"));
        assertThat(html).contains("Contract Type :</span>&#160;<b>RENEWAL</b>")
                .contains("<td class=\"period-lbl\">Unit Type :</td>\n        <td>1 Bedroom + Hall (1BHK)</td>")
                // the DLD form's Property Type box: English, then Arabic under it
                .contains("<td class=\"k\">Property Type</td><td class=\"v\">1 Bedroom + Hall (1BHK)"
                        + "<div style=\"direction:rtl; text-align:left;\">غرفة نوم وصالة (1BHK)</div></td>");

        Lease predecessor = leaseRepo.findById(renewed.getRenewedFromLeaseId()).orElseThrow();
        String first = inTx(predecessor, l -> contracts.renderContractHtml(l, "T-0"));
        assertThat(first).contains("Contract Type :</span>&#160;<b>NEW</b>");
    }

    // ---- the "rent revised" note (contract, General tab, renew dialog) -------------

    /**
     * Coordinator, PR #509: an extension's contract said "Rent revised from AED
     * 60,000.00 to AED 31,500.00 (-47.50%)" — a year's rent against six months'. It
     * compares the two annual rents now, the renewal form's figures exactly.
     */
    @Test
    void anExtensionsRentRevisedNoteComparesAnnualRents() {
        Lease lease = renewalScene(Y1_START, Y1_END, LocalDate.of(2027, 11, 20), LocalDate.of(2028, 1, 1),
                LocalDate.of(2028, 6, 30), "31500", false);
        String html = inTx(lease, l -> contracts.renderContractHtml(l, "T-3"));
        String form = inTx(lease, l -> packs.approvalHtml(l, "T-3"));

        assertThat(html).contains("Annual rent revised from AED 60,000.00 to AED 63,173.08 (+5.29%)")
                .contains("تم تعديل الإيجار السنوي من 60,000.00 درهم إلى 63,173.08 درهم (+5.29%)")
                .doesNotContain("Rent revised from AED").doesNotContain("(-47");
        assertThat(cell(form, "Current Annual Rent (AED)")).isEqualTo("60,000.00");
        assertThat(cell(form, "Proposed Annual Rent (AED)")).isEqualTo("63,173.08");
        assertThat(cell(form, "Rent Increase")).isEqualTo("+5.29%");

        // The General tab reads the same figures off the contract's DTO.
        LeaseDTO dto = inTx(lease, l -> leaseService.getLeaseById(l.getId()));
        assertThat(dto.getRenewalAnnual()).isTrue();
        assertThat(dto.getRenewalAnnualFrom()).isEqualByComparingTo("60000.00");
        assertThat(dto.getRenewalAnnualTo()).isEqualByComparingTo("63173.08");
        assertThat(dto.getRenewalAnnualPercent()).isEqualByComparingTo("5.29");

        // And the renew dialog's preview of the same six months.
        RenewalPreviewDTO preview = inTx(lease, l -> renewal.preview(l.getRenewedFromLeaseId(),
                new RenewLeaseRequest(LocalDate.of(2027, 11, 20), LocalDate.of(2028, 1, 1), LocalDate.of(2028, 6, 30),
                        null, false, new RenewLeaseRequest.RentChange(RenewLeaseRequest.RentChange.Mode.AMOUNT, null,
                        new BigDecimal("31500")), null, null)));
        assertThat(preview.annualBaseRent()).isEqualByComparingTo("60000.00");
        assertThat(preview.annualNewRent()).isEqualByComparingTo("63173.08");
        assertThat(preview.annualChangePercent()).isEqualByComparingTo("5.29");
    }

    /** A full-year renewal of a full-year contract prints exactly what it printed before PR #509. */
    @Test
    void aFullYearRenewalsRentRevisedNoteIsUnchanged() {
        Lease lease = renewalScene();
        String html = inTx(lease, l -> contracts.renderContractHtml(l, "T-4"));

        assertThat(html).contains("Rent revised from AED 60,000.00 to AED 63,000.00 (+5.00%)")
                .contains("تم تعديل الإيجار من 60,000.00 درهم إلى 63,000.00 درهم (+5.00%)")
                .doesNotContain("Annual rent revised").doesNotContain("تم تعديل الإيجار السنوي");
        LeaseDTO dto = inTx(lease, l -> leaseService.getLeaseById(l.getId()));
        assertThat(dto.getRenewalAnnual()).isNull();
        assertThat(dto.getRenewalPreviousRent()).isEqualByComparingTo("60000");
        assertThat(dto.getRenewalChangePercent()).isEqualByComparingTo("5");

        RenewalPreviewDTO preview = inTx(lease, l -> renewal.preview(l.getRenewedFromLeaseId(),
                new RenewLeaseRequest(LocalDate.of(2027, 11, 20), LocalDate.of(2028, 1, 1), LocalDate.of(2028, 12, 31),
                        null, false, new RenewLeaseRequest.RentChange(RenewLeaseRequest.RentChange.Mode.AMOUNT, null,
                        new BigDecimal("63000")), null, null)));
        assertThat(preview.annualChangePercent()).isNull();
        assertThat(preview.changePercent()).isEqualByComparingTo("5");
    }

    @Test
    void figuresHaveTheirArithmetic() {
        assertThat(ContractPackService.increasePercent(new BigDecimal("60000"), new BigDecimal("63000")))
                .isEqualByComparingTo("5.00");
        assertThat(ContractPackService.increasePercent(new BigDecimal("80000"), new BigDecimal("76000")))
                .isEqualByComparingTo("-5.00");
        assertThat(ContractPackService.increasePercent(BigDecimal.ZERO, BigDecimal.ONE)).isNull();
        // Ends 31 Dec, next starts 1 Jan: not a day empty.
        assertThat(ContractPackService.daysVacant(LocalDate.of(2027, 12, 31), LocalDate.of(2028, 1, 1))).isZero();
        assertThat(ContractPackService.daysVacant(LocalDate.of(2027, 12, 31), LocalDate.of(2028, 3, 1))).isEqualTo(60L);
    }

    /** Review r1 #5: an extension is a term shorter than 12 months from its start; 2 Jan – 31 Dec is a year. */
    @Test
    void anExtensionIsATermShorterThanTwelveMonths() {
        assertThat(ContractPackService.isExtension(LocalDate.of(2027, 1, 1), LocalDate.of(2027, 12, 31))).isFalse();
        assertThat(ContractPackService.isExtension(LocalDate.of(2027, 1, 2), LocalDate.of(2027, 12, 31))).isFalse();
        assertThat(ContractPackService.isExtension(LocalDate.of(2027, 1, 2), LocalDate.of(2028, 1, 1))).isFalse();
        assertThat(ContractPackService.isExtension(LocalDate.of(2028, 2, 29), LocalDate.of(2029, 2, 28))).isFalse();
        assertThat(ContractPackService.isExtension(LocalDate.of(2027, 1, 1), LocalDate.of(2027, 11, 30))).isTrue();
        assertThat(ContractPackService.isExtension(LocalDate.of(2028, 1, 1), LocalDate.of(2028, 6, 30))).isTrue();
        assertThat(ContractPackService.isExtension(LocalDate.of(2027, 1, 15), LocalDate.of(2027, 12, 20))).isTrue();
    }

    // ---- tenant isolation --------------------------------------------------

    /**
     * Another organisation's contract and empty unit, planted in this building, never
     * count — with this organisation's context, and with none (a super admin, for
     * whom the Hibernate filter is off and only the queries' own tenant clause holds).
     */
    @Test
    void anotherOrganisationsContractsAndUnitsNeverCount() {
        UUID tenantA = fixtures.tenantId();
        Unit u102 = unit("102", UnitType.BHK1);
        postedOn(u102, "70000", Y1_START, Y1_END);
        UUID subject = fixtures.draftLease(LocalDate.of(2026, 12, 20), LocalDate.of(2027, 2, 1),
                LocalDate.of(2028, 1, 31), List.of(line("RENT", "66000")));

        LeaseTestFixtures other = newFixtures(); // org B, now current
        UUID foreignLease = other.postedLease(LocalDate.of(2026, 12, 10), Y1_START, Y1_END,
                List.of(line("RENT", "999000")), 4, null).lease().getId();
        Unit foreignVacant = other.createUnit(other.property(), "B-2");
        // On this organisation's unit 102 (dated clear of its own contract there, which
        // the per-unit overlap constraint would otherwise refuse).
        jdbc.update("update leases set unit_id = ?, start_date = ?, end_date = ? where id = ?", u102.getId(),
                LocalDate.of(2029, 1, 1), LocalDate.of(2029, 12, 31), foreignLease);
        jdbc.update("update units set property_id = ? where id = ?", fixtures.property().getId(), foreignVacant.getId());

        for (UUID context : new UUID[]{tenantA, null}) {
            if (context == null) TenantContextHolder.clear();
            else TenantContextHolder.setTenantId(context);
            ContractPackService.BuildingStats stats = tx.execute(s ->
                    packs.buildingStats(leaseRepo.findById(subject).orElseThrow()));
            assertThat(stats.comparables()).as("context %s", context).isEqualTo(1);
            assertThat(stats.averageRent()).as("context %s", context).isEqualByComparingTo("70000");
            // Only the subject's own unit (101) stands empty in this organisation.
            assertThat(stats.vacantAll()).as("context %s", context).isEqualTo(1);
        }
    }

    // ---- helpers -----------------------------------------------------------

    private Unit unit(String number, UnitType type) {
        Unit u = fixtures.createUnit(fixtures.property(), number);
        u.setType(type);
        return unitRepo.save(u);
    }

    private void postedOn(Unit unit, String rent, LocalDate start, LocalDate end) {
        Renter r = fixtures.createRenter("Synthetic Renter " + unit.getUnitNumber());
        fixtures.postedLease(unit, r, LocalDate.of(2026, 12, 10), start, end, List.<LeaseLineInput>of(line("RENT", rent)),
                4, null);
    }

    private String orgName() {
        return orgRepo.findById(fixtures.tenantId()).orElseThrow().getName();
    }

    private <T> T inTx(Lease lease, Function<Lease, T> f) {
        return tx.execute(s -> f.apply(leaseRepo.findById(lease.getId()).orElseThrow()));
    }

    /** The value cell after the label cell {@code label} in a form's HTML. */
    private static String cell(String html, String label) {
        String key = "<td class=\"k\">" + label + "</td>";
        int at = html.indexOf(key);
        assertThat(at).as("label %s", label).isGreaterThanOrEqualTo(0);
        int open = html.indexOf('>', html.indexOf("<td", at + key.length())) + 1;
        return html.substring(open, html.indexOf("</td>", open)).trim();
    }

    private static String text(byte[] pdf) throws Exception {
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            return new PDFTextStripper().getText(doc).replace('\u00a0', ' ').replaceAll("\\s+", " ");
        }
    }

    /** The pack is the contract plus exactly two pages: the approval form and the checklist fit one A4 each. */
    private void assertEachFormIsOnePage(Lease lease, byte[] pack) throws Exception {
        byte[] contract = inTx(lease, l -> contracts.renderPdf(contracts.renderContractHtml(l, "DRAFT")));
        try (PDDocument c = Loader.loadPDF(contract); PDDocument p = Loader.loadPDF(pack)) {
            assertThat(p.getNumberOfPages()).isEqualTo(c.getNumberOfPages() + 2);
        }
    }

    private static void assertInOrder(String text, String... parts) {
        int from = 0;
        for (String p : parts) {
            int at = text.indexOf(p, from);
            assertThat(at).as("\"%s\" after position %d", p, from).isGreaterThanOrEqualTo(0);
            from = at + p.length();
        }
    }

    /** A sample under build/ for eyeballing the layout (synthetic data; never committed). */
    private static void savePdf(byte[] pdf, String name) throws Exception {
        Path dir = Files.createDirectories(Path.of("build", "contract-pack-samples"));
        Files.write(dir.resolve(name), pdf);
    }
}
