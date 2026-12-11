package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.LeaseDocumentDTO;
import com.datagami.rentaxis.domain.entity.LandlordOrg;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.ChargeType;
import com.datagami.rentaxis.domain.entity.LeaseDocument;
import com.datagami.rentaxis.domain.entity.LeaseLine;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Renter;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.ChargeBehaviour;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import com.datagami.rentaxis.domain.entity.enums.DocumentType;
import com.datagami.rentaxis.domain.entity.enums.Emirate;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.entity.enums.PropertyType;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.LeaseLineRepository;
import com.datagami.rentaxis.domain.repository.LeaseDocumentRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ContractGenerationServiceTest {

    private ContractGenerationService service;
    private LeaseLineRepository leaseLineRepository;

    @BeforeEach
    void setUp() {
        leaseLineRepository = mock(LeaseLineRepository.class);
        when(leaseLineRepository.findByLease_IdOrderBySeqNoAsc(any())).thenReturn(Collections.emptyList());
        service = new ContractGenerationService(
                mock(LeaseRepository.class),
                // Pass-through: these tests are about contract rendering, not
                // authorization. LeaseAccessPolicyTest covers the scoping.
                mock(com.datagami.rentaxis.core.security.LeaseAccessPolicy.class),
                mock(LeaseDocumentRepository.class),
                mock(LandlordOrgRepository.class),
                mock(ChequeRepository.class),
                leaseLineRepository,
                mock(ApplicationEventPublisher.class));
    }

    /**
     * Section 3 is built from the lease's charge lines now. Nothing writes
     * LeaseCharge any more, so a contract that still read that table rendered no
     * fee rows at all and a total that was short by every fee on the lease.
     */
    private static LeaseLine leaseLine(int seqNo, String particular, ChargeBehaviour behaviour,
                                       BigDecimal net, boolean vat) {
        ChargeType type = new ChargeType();
        type.setCode(particular.toUpperCase(java.util.Locale.ROOT).replace(' ', '_'));
        type.setNameEn(particular);
        type.setBehaviour(behaviour);

        LeaseLine l = new LeaseLine();
        l.setSeqNo(seqNo);
        l.setChargeType(type);
        l.setGrossAmount(net);
        l.setDiscountAmount(BigDecimal.ZERO);
        l.setNetAmount(net);
        l.setVatApplicable(vat);
        return l;
    }

    /** Stub the line repo to return the given lines for any lease id. */
    private void stubLines(LeaseLine... lines) {
        when(leaseLineRepository.findByLease_IdOrderBySeqNoAsc(any())).thenReturn(List.of(lines));
    }

    /** Rent + (optional) deposit lines, the shape every lease has at minimum. */
    private Lease leaseWith(BigDecimal rent, BigDecimal deposit, boolean rentVat) {
        Lease l = new Lease();
        l.setId(UUID.randomUUID());
        l.setRentAmount(rent);
        l.setDepositAmount(deposit);
        l.setRentVatApplicable(rentVat);
        return l;
    }

    /** The lines a {@link #leaseWith} lease would carry, plus any extra fee lines. */
    private void stubRentDepositAnd(BigDecimal rent, boolean rentVat, BigDecimal deposit, LeaseLine... extra) {
        List<LeaseLine> lines = new ArrayList<>();
        lines.add(leaseLine(1, "Rent", ChargeBehaviour.RENT, rent, rentVat));
        if (deposit != null && deposit.signum() > 0) {
            lines.add(leaseLine(2, "Security Deposit", ChargeBehaviour.DEPOSIT, deposit, false));
        }
        for (LeaseLine e : extra) {
            e.setSeqNo(lines.size() + 1);
            lines.add(e);
        }
        when(leaseLineRepository.findByLease_IdOrderBySeqNoAsc(any())).thenReturn(lines);
    }

    private static LeaseLine fee(String name, BigDecimal amount, boolean vat) {
        return leaseLine(0, name, ChargeBehaviour.FEE, amount, vat);
    }

    @Test
    void section3HidesZeroAmountRows() {
        // Rent 55000 (no VAT), deposit 3000, plus an Admin Fee 2000 charge.
        Lease lease = leaseWith(new BigDecimal("55000"), new BigDecimal("3000"), false);
        stubRentDepositAnd(new BigDecimal("55000"), false, new BigDecimal("3000"),
                fee("Admin Fee", new BigDecimal("2000"), false));
        String html = service.buildSection3Rows(lease);
        assertThat(html).contains("Rent").contains("55,000.00").contains("Exempt");
        assertThat(html).contains("Admin Fee").contains("2,000.00");
        assertThat(html).contains("Security Deposit").contains("3,000.00");
        assertThat(html).doesNotContain("Parking");
    }

    @Test
    void section3RendersVatAt5PercentWhenApplicable() {
        Lease lease = leaseWith(new BigDecimal("55000"), BigDecimal.ZERO, true);
        stubRentDepositAnd(new BigDecimal("55000"), true, BigDecimal.ZERO);
        String html = service.buildSection3Rows(lease);
        assertThat(html).contains("5%").contains("2,750.00").contains("57,750.00");
    }

    /**
     * The regression this whole change exists for. Fee lines used to be read from
     * {@code lease_charges}, which nothing writes any more, so every fee silently
     * vanished from Section 3 and the grand total came up short by exactly the
     * fees. Rent 51,000 + admin 2,000 + deposit 3,000 must render three rows and
     * total 56,000.
     */
    @Test
    void section3AndItsTotalComeFromTheLeaseLines() {
        Lease lease = leaseWith(new BigDecimal("51000"), new BigDecimal("3000"), false);
        stubLines(
                leaseLine(1, "Rent", ChargeBehaviour.RENT, new BigDecimal("51000"), false),
                leaseLine(2, "Admin Fee", ChargeBehaviour.FEE, new BigDecimal("2000"), false),
                leaseLine(3, "Security Deposit", ChargeBehaviour.DEPOSIT, new BigDecimal("3000"), false));

        String rows = service.buildSection3Rows(lease);
        assertThat(rows).contains("Rent").contains("51,000.00");
        assertThat(rows).contains("Admin Fee").contains("2,000.00");
        assertThat(rows).contains("Security Deposit").contains("3,000.00");
        // Lines are numbered in the order they were entered.
        assertThat(rows.indexOf("Rent")).isLessThan(rows.indexOf("Admin Fee"));
        assertThat(rows.indexOf("Admin Fee")).isLessThan(rows.indexOf("Security Deposit"));

        assertThat(service.buildSection3Total(lease)).contains("TOTAL").contains("56,000.00");
    }

    /**
     * QA-16: a refundable deposit is held, not earned. With one on the lines the
     * PDF states the contract value without it and labels the 56,000 as the total
     * payable, so the contract never presents the deposit as part of its value.
     */
    @Test
    void section3StatesTheContractValueWithoutTheRefundableDeposit() {
        Lease lease = leaseWith(new BigDecimal("51000"), new BigDecimal("3000"), false);
        stubLines(
                leaseLine(1, "Rent", ChargeBehaviour.RENT, new BigDecimal("51000"), false),
                leaseLine(2, "Admin Fee", ChargeBehaviour.FEE, new BigDecimal("2000"), false),
                leaseLine(3, "Security Deposit", ChargeBehaviour.DEPOSIT, new BigDecimal("3000"), false));

        String total = service.buildSection3Total(lease);
        assertThat(total).contains("CONTRACT VALUE (excl. refundable deposit)").contains("53,000.00");
        assertThat(total).contains("TOTAL PAYABLE (incl. refundable deposit)").contains("56,000.00");
        assertThat(total.indexOf("53,000.00")).isLessThan(total.indexOf("56,000.00"));
    }

    /** Without a deposit the total is the contract value: one plain TOTAL row, as before. */
    @Test
    void section3WithoutADepositKeepsOnePlainTotal() {
        Lease lease = leaseWith(new BigDecimal("50000"), BigDecimal.ZERO, false);
        stubLines(leaseLine(1, "Rent", ChargeBehaviour.RENT, new BigDecimal("50000"), false));

        assertThat(service.buildSection3Total(lease)).contains(">TOTAL<").doesNotContain("CONTRACT VALUE")
                .doesNotContain("PAYABLE");
    }

    /** A discounted line contributes its net, which is what the renter owes. */
    @Test
    void section3UsesTheNetAmountNotTheGross() {
        Lease lease = leaseWith(new BigDecimal("50000"), BigDecimal.ZERO, false);
        LeaseLine discounted = leaseLine(1, "Rent", ChargeBehaviour.RENT, new BigDecimal("51000"), false);
        discounted.setDiscountAmount(new BigDecimal("1000"));
        discounted.setNetAmount(new BigDecimal("50000"));
        stubLines(discounted);

        assertThat(service.buildSection3Rows(lease)).contains("50,000.00").doesNotContain("51,000.00");
        assertThat(service.buildSection3Total(lease)).contains("50,000.00");
    }

    @Test
    void section3AllRowsExemptByDefault() {
        // Rent + deposit + 2 charges, all VAT off → 4 "Exempt" rows.
        Lease lease = leaseWith(new BigDecimal("55000"), new BigDecimal("3000"), false);
        stubRentDepositAnd(new BigDecimal("55000"), false, new BigDecimal("3000"),
                fee("Admin Fee", new BigDecimal("2000"), false),
                fee("Parking / Remote", new BigDecimal("300"), false));
        String html = service.buildSection3Rows(lease);
        int count = html.split("Exempt", -1).length - 1;
        assertThat(count).isEqualTo(4);
    }

    @Test
    void section3DepositNeverVatEvenWhenChargesAreVat() {
        // Rent VAT on, charges VAT on, but the Security Deposit row is always Exempt.
        Lease lease = leaseWith(new BigDecimal("55000"), new BigDecimal("3000"), true);
        // The deposit line is stubbed with vatApplicable = true on purpose: the
        // service must refuse VAT on a DEPOSIT line whatever the row says.
        stubRentDepositAnd(new BigDecimal("55000"), true, null,
                leaseLine(0, "Security Deposit", ChargeBehaviour.DEPOSIT, new BigDecimal("3000"), true),
                fee("Admin Fee", new BigDecimal("2000"), true),
                fee("Parking / Remote", new BigDecimal("300"), true));
        String html = service.buildSection3Rows(lease);
        // Rent + 2 charges = 3 rows at 5%; deposit row Exempt.
        int vatCount = html.split("5%", -1).length - 1;
        assertThat(vatCount).isEqualTo(3);
        int exemptCount = html.split("Exempt", -1).length - 1;
        assertThat(exemptCount).isEqualTo(1);
    }

    /**
     * One DRAFT register row, which is what a contract for a DRAFT lease prints.
     * {@code seqNo} only breaks ties between rows sharing a date.
     */
    private Cheque chq(int seqNo, LocalDate chequeDate, String chqNo, String bank, BigDecimal amount,
                       String narration) {
        Cheque c = new Cheque();
        c.setSeqNo(seqNo);
        c.setChequeDate(chequeDate);
        c.setChequeNumber(chqNo);
        c.setPayeeBank(bank);
        c.setAmount(amount);
        c.setNarration(narration);
        c.setStatus(ChequeStatus.DRAFT);
        return c;
    }

    private static Lease draftLease() {
        Lease l = new Lease();
        l.setStatus(LeaseStatus.DRAFT);
        return l;
    }

    /**
     * The register's own order, not the calendar's. A booking cheque and a deposit
     * are both dated at signing, so a date sort would lift them above the rent
     * instalments they were agreed alongside.
     */
    @Test
    void section4PrintsTheRegisterInScheduleOrder() {
        Cheque c1 = chq(1, LocalDate.of(2026, 4, 18), "TT", "TRANSFER", new BigDecimal("18050"),
                "RENT - 1ST INSTALLMENT");
        Cheque c2 = chq(2, LocalDate.of(2026, 7, 24), "000001", "ENBD", new BigDecimal("13750"),
                "RENT - 2ND INSTALLMENT");
        Cheque booking = chq(3, LocalDate.of(2026, 4, 14), "TT", "TRANSFER", new BigDecimal("1000"),
                "BOOKING RECEIVED");

        // Passed in random order; the method sorts.
        String html = service.buildSection4Rows(draftLease(), List.of(c2, booking, c1));

        int idxC1 = html.indexOf("18,050.00");
        int idxC2 = html.indexOf("13,750.00");
        // QA-18: the narration is no longer printed; the booking row is found by its amount.
        int idxBooking = html.indexOf("1,000.00");
        assertThat(idxC1).isPositive();
        assertThat(idxC2).isPositive();
        assertThat(idxBooking).isPositive();
        assertThat(idxC1).isLessThan(idxC2);
        assertThat(idxBooking).isGreaterThan(idxC2);
    }

    /**
     * A contract prints the instruments it is collected through, not the history of
     * the ones that failed.
     */
    @Test
    void section4OnAPostedLeaseSkipsCancelledAndSupersededRows() {
        Cheque live = chq(1, LocalDate.of(2026, 4, 18), "000001", "ENBD", new BigDecimal("18050"),
                "RENT - 1ST INSTALLMENT");
        live.setStatus(ChequeStatus.REGISTERED);
        Cheque bounced = chq(2, LocalDate.of(2026, 5, 18), "000002", "ENBD", new BigDecimal("13750"),
                "RENT - 2ND INSTALLMENT");
        bounced.setStatus(ChequeStatus.REPLACED);

        Lease posted = new Lease();
        posted.setStatus(LeaseStatus.ACTIVE);
        String html = service.buildSection4Rows(posted, List.of(live, bounced));

        assertThat(html).contains("18,050.00");
        assertThat(html).doesNotContain("13,750.00");
    }

    /** QA-18: "In Favour Of" is the payee (the landlord), not the cheque's narration. */
    @Test
    void section4PrintsThePayeeInFavourOf() {
        Cheque c = chq(1, LocalDate.of(2026, 12, 1), "100201", "PDC", new BigDecimal("21250"),
                "Rent - 1st Installment");
        c.setPayeeBank("Specimen Bank of the Gulf");
        String html = service.buildSection4Rows(draftLease(), List.of(c), "QA Walkthrough & Sons");

        assertThat(html).contains("<td>QA Walkthrough &amp; Sons</td><td>Specimen Bank of the Gulf</td>")
                .doesNotContain("Rent - 1st Installment");
    }

    @Test
    void section4FormatsDateAsDayMonthYear() {
        Cheque c = chq(1, LocalDate.of(2026, 4, 18), "TT", "TRANSFER", new BigDecimal("100"),
                "RENT - 1ST INSTALLMENT");
        String html = service.buildSection4Rows(draftLease(), List.of(c));
        assertThat(html).contains("18 Apr 2026");
    }

    @Test
    void assignsNextContractNumberWhenNull() {
        Lease lease = new Lease();
        lease.setTenantId(UUID.randomUUID());
        // Default new lease has contractNumber == null

        // Re-create service with controllable mock
        LeaseRepository leaseRepo = mock(LeaseRepository.class);
        when(leaseRepo.findMaxContractNumberForTenant(lease.getTenantId())).thenReturn(1750L);
        ContractGenerationService svc = new ContractGenerationService(
                leaseRepo,
                mock(com.datagami.rentaxis.core.security.LeaseAccessPolicy.class),
                mock(LeaseDocumentRepository.class), mock(LandlordOrgRepository.class),
                mock(ChequeRepository.class),
                mock(LeaseLineRepository.class), mock(ApplicationEventPublisher.class));

        svc.assignContractNumberIfNull(lease);
        assertThat(lease.getContractNumber()).isEqualTo(1751L);
    }

    @Test
    void doesNotReassignExistingContractNumber() {
        Lease lease = new Lease();
        lease.setTenantId(UUID.randomUUID());
        lease.setContractNumber(42L);
        service.assignContractNumberIfNull(lease);
        assertThat(lease.getContractNumber()).isEqualTo(42L);
    }

    // -------------------------------------------------------------------------
    // Full-flow tests: build → render → assert
    // -------------------------------------------------------------------------

    private static final byte[] STUB_PDF_BYTES = "%PDF-1.4 stub".getBytes();

    private LandlordOrg buildLandlordOrg(UUID tenantId) {
        LandlordOrg org = new LandlordOrg();
        org.setId(tenantId);
        org.setName("MIFTAH DEMO PROPERTIES");
        org.setAddress("P.O.Box: 366, Dubai Silicon Oasis, Dubai, U.A.E.");
        org.setPhone("+971 4 272 7070");
        org.setStampImageUrl(null);
        return org;
    }

    private Property buildProperty(UUID tenantId, PropertyType type) {
        Property p = new Property();
        p.setTenantId(tenantId);
        p.setNameEn("SAMPLE RESIDENCES 2");
        p.setEmirate(Emirate.DUBAI);
        p.setType(type);
        return p;
    }

    private Unit buildUnit(UUID tenantId, Property property) {
        Unit u = new Unit();
        u.setTenantId(tenantId);
        u.setProperty(property);
        u.setUnitNumber("SR2-603");
        return u;
    }

    private Renter buildRenter(UUID tenantId) {
        Renter r = new Renter();
        r.setTenantId(tenantId);
        r.setNameEn("SAMPLE TENANT ALPHA");
        r.setEmail("sample.tenant@example.com");
        r.setPhone("050 000 0001");
        return r;
    }

    private Lease buildLease(UUID tenantId, Unit unit, Renter renter, boolean rentVat) {
        Lease lease = new Lease();
        lease.setId(UUID.randomUUID());
        lease.setTenantId(tenantId);
        lease.setUnit(unit);
        lease.setRenter(renter);
        lease.setStartDate(LocalDate.of(2026, 4, 24));
        lease.setEndDate(LocalDate.of(2027, 4, 23));
        lease.setRentAmount(new BigDecimal("55000"));
        lease.setDepositAmount(new BigDecimal("3000"));
        lease.setRentVatApplicable(rentVat);
        lease.setStatus(LeaseStatus.DRAFT);
        return lease;
    }

    /** Rent 55,000 + deposit 3,000 + admin 2,000 + parking 300 as charge lines. */
    private List<LeaseLine> buildLines(boolean vat) {
        List<LeaseLine> lines = new ArrayList<>();
        lines.add(leaseLine(1, "Rent", ChargeBehaviour.RENT, new BigDecimal("55000"), vat));
        lines.add(leaseLine(2, "Security Deposit", ChargeBehaviour.DEPOSIT, new BigDecimal("3000"), false));
        lines.add(leaseLine(3, "Admin Fee", ChargeBehaviour.FEE, new BigDecimal("2000"), vat));
        lines.add(leaseLine(4, "Parking / Remote", ChargeBehaviour.FEE, new BigDecimal("300"), vat));
        return lines;
    }

    private List<Cheque> buildRegister() {
        return List.of(
                chq(1, LocalDate.of(2026, 4, 18), "TT", "TRANSFER", new BigDecimal("18050"),
                        "RENT - 1ST INSTALLMENT"),
                chq(2, LocalDate.of(2026, 7, 24), "000001", "ENBD", new BigDecimal("13750"),
                        "RENT - 2ND INSTALLMENT"),
                chq(3, LocalDate.of(2026, 4, 14), "TT", "TRANSFER", new BigDecimal("1000"),
                        "BOOKING RECEIVED"));
    }

    /**
     * Build a service spy wired up with mock repos for the given lease/landlord/schedules.
     * Stubs out renderPdf() and the local-disk storage path so the test doesn't actually
     * render a PDF or write to disk under the project root.
     */
    private ContractGenerationService buildSpyForFullFlow(Lease lease, LandlordOrg org,
                                                         List<Cheque> register,
                                                         List<LeaseLine> lines,
                                                         Long maxContractNumber,
                                                         Path tmpStorage) throws Exception {
        LeaseRepository leaseRepo = mock(LeaseRepository.class);
        LeaseDocumentRepository docRepo = mock(LeaseDocumentRepository.class);
        LandlordOrgRepository orgRepo = mock(LandlordOrgRepository.class);
        ChequeRepository chequeRepo = mock(ChequeRepository.class);
        LeaseLineRepository lineRepo = mock(LeaseLineRepository.class);

        when(leaseRepo.findById(lease.getId())).thenReturn(Optional.of(lease));
        lenient().when(leaseRepo.findByIdForUpdate(lease.getId())).thenReturn(Optional.of(lease));
        when(leaseRepo.findMaxContractNumberForTenant(lease.getTenantId())).thenReturn(maxContractNumber);
        when(leaseRepo.save(any(Lease.class))).thenAnswer(inv -> inv.getArgument(0));

        when(orgRepo.findById(lease.getTenantId())).thenReturn(Optional.of(org));

        when(chequeRepo.findByLease_IdOrderBySeqNoAsc(lease.getId())).thenReturn(register);
        when(lineRepo.findByLease_IdOrderBySeqNoAsc(lease.getId())).thenReturn(lines);

        when(docRepo.findByLeaseId(lease.getId())).thenReturn(Collections.emptyList());
        when(docRepo.save(any(LeaseDocument.class))).thenAnswer(inv -> {
            LeaseDocument d = inv.getArgument(0);
            // Give the saved doc an id so mapToDTO() doesn't NPE.
            d.setId(UUID.randomUUID());
            return d;
        });

        ContractGenerationService realSvc = new ContractGenerationService(
                leaseRepo,
                mock(com.datagami.rentaxis.core.security.LeaseAccessPolicy.class),
                docRepo, orgRepo, chequeRepo,
                lineRepo, mock(ApplicationEventPublisher.class));
        // Inject the temp storage path (since @Value isn't processed in plain unit tests).
        Field storagePathField = ContractGenerationService.class.getDeclaredField("storagePath");
        storagePathField.setAccessible(true);
        storagePathField.set(realSvc, tmpStorage.toString());
        Field azureField = ContractGenerationService.class.getDeclaredField("azureConnectionString");
        azureField.setAccessible(true);
        azureField.set(realSvc, "");
        Field prefixField = ContractGenerationService.class.getDeclaredField("containerPrefix");
        prefixField.setAccessible(true);
        prefixField.set(realSvc, "tenant-");

        ContractGenerationService svc = spy(realSvc);
        // Stub PDF rendering so the test stays fast and font-independent.
        doReturn(STUB_PDF_BYTES).when(svc).renderPdf(any(String.class));
        return svc;
    }

    /**
     * Section 4 is the lease's register, printed.
     *
     * <p>It was empty for the whole of plan 2 until the contract stopped reading
     * payment schedules — a contract that lists no instruments tells the renter
     * nothing about what they have handed over, and the omission is invisible
     * unless something asserts the total.</p>
     */
    @Test
    void generateContract_printsTheRegisterInSection4WithItsTotal() throws Exception {
        UUID tenantId = UUID.randomUUID();
        LandlordOrg org = buildLandlordOrg(tenantId);
        Property property = buildProperty(tenantId, PropertyType.RESIDENTIAL);
        Unit unit = buildUnit(tenantId, property);
        Renter renter = buildRenter(tenantId);
        Lease lease = buildLease(tenantId, unit, renter, false);

        Path tmpStorage = Files.createTempDirectory("contract-section4-");
        ContractGenerationService svc = buildSpyForFullFlow(
                lease, org, buildRegister(), buildLines(false), 1750L, tmpStorage);

        ArgumentCaptor<String> htmlCaptor = ArgumentCaptor.forClass(String.class);
        svc.generateContract(lease.getId());
        verify(svc).renderPdf(htmlCaptor.capture());
        String html = htmlCaptor.getValue();

        // Every instrument, with its number, its bank and its money.
        assertThat(html).contains("18,050.00").contains("13,750.00").contains("1,000.00");
        assertThat(html).contains("000001").contains("ENBD");
        // QA-18: "In Favour Of" carries the payee, not the narration.
        assertThat(html).doesNotContain("RENT - 1ST INSTALLMENT").doesNotContain("BOOKING RECEIVED");

        // Σ of the printed rows is the register's total: 18,050 + 13,750 + 1,000.
        String section4 = service.buildSection4Rows(lease, buildRegister());
        assertThat(section4).isNotEmpty();
        BigDecimal printed = java.util.regex.Pattern.compile("class=\"num\">([0-9,]+\\.[0-9]{2})<")
                .matcher(section4).results()
                .map(m -> new BigDecimal(m.group(1).replace(",", "")))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(printed).isEqualByComparingTo("32800.00");
    }

    @Test
    void generateContract_residentialFullFlow_substitutesAllPlaceholders() throws Exception {
        UUID tenantId = UUID.randomUUID();
        LandlordOrg org = buildLandlordOrg(tenantId);
        Property property = buildProperty(tenantId, PropertyType.RESIDENTIAL);
        Unit unit = buildUnit(tenantId, property);
        Renter renter = buildRenter(tenantId);
        Lease lease = buildLease(tenantId, unit, renter, false);

        Path tmpStorage = Files.createTempDirectory("contract-test-");
        ContractGenerationService svc = buildSpyForFullFlow(
                lease, org, buildRegister(), buildLines(false), 1750L, tmpStorage);

        // Capture the HTML passed to renderPdf so we can assert on it.
        ArgumentCaptor<String> htmlCaptor = ArgumentCaptor.forClass(String.class);

        LeaseDocumentDTO dto = svc.generateContract(lease.getId());
        assertThat(dto).isNotNull();
        assertThat(dto.getType()).isEqualTo(DocumentType.CONTRACT);

        verify(svc).renderPdf(htmlCaptor.capture());
        String html = htmlCaptor.getValue();

        // ---- Content assertions ----
        assertThat(html).contains("MIFTAH DEMO PROPERTIES");
        assertThat(html).contains("P.O.Box: 366, Dubai Silicon Oasis, Dubai, U.A.E.");
        assertThat(html).contains("+971 4 272 7070");
        // Contract number is max+1 = 1751
        assertThat(html).contains("1751");
        assertThat(html).contains("SAMPLE RESIDENCES 2");
        assertThat(html).contains("SAMPLE TENANT ALPHA");
        assertThat(html).contains("sample.tenant@example.com");
        assertThat(html).contains("050 000 0001");
        assertThat(html).contains("SR2-603");

        // Section 3 amounts
        assertThat(html).contains("55,000.00");
        assertThat(html).contains("2,000.00");
        assertThat(html).contains("3,000.00");
        assertThat(html).contains("300.00");

        // Residential lease, all VAT off → "Exempt" per row (Rent + Deposit + 2 charges = 4 rows)
        int exemptCount = html.split("Exempt", -1).length - 1;
        assertThat(exemptCount).isEqualTo(4);

        // Grand total: 55000 + 3000 + 2000 + 300 = 60300
        assertThat(html).contains("60,300.00");
        assertThat(html).contains("AED Sixty Thousand Three Hundred Only");

        // Section 4 rows (QA-18: the narration is not printed, only the payee)
        assertThat(html).doesNotContain("RENT - 1ST INSTALLMENT");
        assertThat(html).contains("18,050.00");
        assertThat(html).contains("13,750.00");
        assertThat(html).contains("1,000.00");

        // Booking row sorted last (after the regular installments)
        String section4 = service.buildSection4Rows(lease, buildRegister());
        int idxFirstInstallment = section4.indexOf("18,050.00");
        int idxSecondInstallment = section4.indexOf("13,750.00");
        int idxBooking = section4.indexOf("1,000.00");
        assertThat(idxFirstInstallment).isPositive();
        assertThat(idxSecondInstallment).isPositive();
        assertThat(idxBooking).isPositive();
        assertThat(idxFirstInstallment).isLessThan(idxSecondInstallment);
        assertThat(idxBooking).isGreaterThan(idxSecondInstallment);

        // Catch-all: no unsubstituted placeholders remain.
        assertThat(html).doesNotContain("{{");
        assertThat(html).doesNotContain("}}");

        // Lease formatting
        assertThat(html).contains("24 Apr 2026"); // start date
        assertThat(html).contains("23 Apr 2027"); // end date

        // ---- Side effects ----
        assertThat(lease.getContractNumber()).isEqualTo(1751L);
        assertThat(lease.getAgreementDate()).isEqualTo(LocalDate.now());
        assertThat(lease.getStatus()).isEqualTo(LeaseStatus.PENDING_SIGNATURE);

        // Verify the LeaseDocument that was saved has type CONTRACT and points to the lease.
        ArgumentCaptor<LeaseDocument> docCaptor = ArgumentCaptor.forClass(LeaseDocument.class);
        LeaseDocumentRepository docRepoMock = extractDocRepo(svc);
        verify(docRepoMock).save(docCaptor.capture());
        LeaseDocument savedDoc = docCaptor.getValue();
        assertThat(savedDoc.getType()).isEqualTo(DocumentType.CONTRACT);
        assertThat(savedDoc.getLease()).isSameAs(lease);
        assertThat(savedDoc.getDocumentUrl()).isNotBlank();
        // The PDF was written to the temp dir; verify the file exists and matches our stub bytes.
        Path savedFile = Path.of(savedDoc.getDocumentUrl());
        assertThat(Files.exists(savedFile)).isTrue();
        assertThat(Files.readAllBytes(savedFile)).isEqualTo(STUB_PDF_BYTES);
    }

    @Test
    void generateContract_commercialAllVatApplied() throws Exception {
        UUID tenantId = UUID.randomUUID();
        LandlordOrg org = buildLandlordOrg(tenantId);
        Property property = buildProperty(tenantId, PropertyType.COMMERCIAL);
        Unit unit = buildUnit(tenantId, property);
        Renter renter = buildRenter(tenantId);
        Lease lease = buildLease(tenantId, unit, renter, true);

        Path tmpStorage = Files.createTempDirectory("contract-test-");
        ContractGenerationService svc = buildSpyForFullFlow(
                lease, org, buildRegister(), buildLines(true), 1750L, tmpStorage);

        ArgumentCaptor<String> htmlCaptor = ArgumentCaptor.forClass(String.class);
        svc.generateContract(lease.getId());
        verify(svc).renderPdf(htmlCaptor.capture());
        String html = htmlCaptor.getValue();

        // VAT-on rows: Rent + Admin Fee + Parking = 3 rows at "5%". The Security
        // Deposit row is always Exempt (refundable, never VAT).
        int vatPercentCount = html.split(">5%<", -1).length - 1;
        assertThat(vatPercentCount).isEqualTo(3);

        // VAT amounts (5%):
        //   rent 55000 × 5% = 2750.00
        //   admin 2000 × 5% = 100.00
        //   parking 300 × 5% = 15.00
        assertThat(html).contains("2,750.00"); // rent VAT
        assertThat(html).contains("100.00");   // admin VAT
        assertThat(html).contains("15.00");    // parking VAT

        // Amount-with-VAT per row:
        //   55000 + 2750 = 57,750.00
        //   2000 + 100   = 2,100.00
        //   300  + 15    = 315.00
        assertThat(html).contains("57,750.00");
        assertThat(html).contains("2,100.00");
        assertThat(html).contains("315.00");

        // No unsubstituted placeholders.
        assertThat(html).doesNotContain("{{");
    }

    @Test
    void previewContract_doesNotPersist() throws Exception {
        UUID tenantId = UUID.randomUUID();
        LandlordOrg org = buildLandlordOrg(tenantId);
        Property property = buildProperty(tenantId, PropertyType.RESIDENTIAL);
        Unit unit = buildUnit(tenantId, property);
        Renter renter = buildRenter(tenantId);
        Lease lease = buildLease(tenantId, unit, renter, false);
        // Preview path: no contract number assigned → "DRAFT"
        lease.setContractNumber(null);

        Path tmpStorage = Files.createTempDirectory("contract-test-");
        ContractGenerationService svc = buildSpyForFullFlow(
                lease, org, buildRegister(), buildLines(false), 1750L, tmpStorage);

        ArgumentCaptor<String> htmlCaptor = ArgumentCaptor.forClass(String.class);
        byte[] bytes = svc.previewContract(lease.getId());
        assertThat(bytes).isNotEmpty();
        verify(svc).renderPdf(htmlCaptor.capture());
        String html = htmlCaptor.getValue();

        // Preview uses "DRAFT" placeholder for the contract number.
        assertThat(html).contains("DRAFT");
        assertThat(html).doesNotContain("{{");

        // No persistence side-effects.
        LeaseDocumentRepository docRepoMock = extractDocRepo(svc);
        LeaseRepository leaseRepoMock = extractLeaseRepo(svc);
        verify(docRepoMock, never()).save(any(LeaseDocument.class));
        verify(leaseRepoMock, never()).save(any(Lease.class));

        // Lease state unchanged.
        assertThat(lease.getContractNumber()).isNull();
        assertThat(lease.getStatus()).isEqualTo(LeaseStatus.DRAFT);
    }

    /**
     * PR #489 review: a lease with no contract rent line (here its only rent line
     * belongs to an addendum) states its total rent per year over the lease dates,
     * not the two years' total as "Annual rent".
     */
    @Test
    void annualRentWithoutAContractRentLineIsStatedPerYear() throws Exception {
        UUID tenantId = UUID.randomUUID();
        LandlordOrg landlord = buildLandlordOrg(tenantId);
        Property property = buildProperty(tenantId, PropertyType.RESIDENTIAL);
        Unit unit = buildUnit(tenantId, property);
        Lease lease = buildLease(tenantId, unit, buildRenter(tenantId), false);
        lease.setStartDate(LocalDate.of(2026, 1, 1));
        lease.setEndDate(LocalDate.of(2027, 12, 31)); // 730 days
        List<LeaseLine> lines = new ArrayList<>();
        LeaseLine rent = leaseLine(1, "Rent", ChargeBehaviour.RENT, new BigDecimal("110000"), false);
        rent.setAddendumId(UUID.randomUUID());
        lines.add(rent);
        ContractGenerationService svc = buildSpyForFullFlow(
                lease, landlord, List.of(), lines, 1L, Files.createTempDirectory("contract-test-"));
        var v = svc.tenancyFormValues(lease, unit, property, List.of());
        assertThat(v.get("FORM_ANNUAL_RENT")).contains("55,000.00");
        assertThat(v.get("FORM_CONTRACT_VALUE")).contains("110,000.00");
    }

    /**
     * 27 Nov: the client's contracts open with the bilingual tenancy form, then the
     * additional terms (with the parties block), and end with the Lease Agreement
     * schedule. Renders the real PDF; RENTAXIS_CONTRACT_SAMPLE writes it out for a look.
     */
    @Test
    void contractOpensWithTheTenancyFormAndEndsWithTheSchedule() throws Exception {
        UUID tenantId = UUID.randomUUID();
        LandlordOrg landlord = buildLandlordOrg(tenantId);
        Property property = buildProperty(tenantId, PropertyType.RESIDENTIAL);
        property.setAddress("Al Barsha South, Dubai");
        property.setMakaniNumber("12345 67890");
        Unit unit = buildUnit(tenantId, property);
        unit.setSizeSqft(new BigDecimal("758"));
        unit.setDewaPremiseNumber("624159108");
        Renter renter = buildRenter(tenantId);
        Lease lease = buildLease(tenantId, unit, renter, false);
        lease.setContractNumber(3934L);

        // The form counts the rows Section 4 prints: a cancelled row is not a
        // cheque, and a transfer is named as a transfer, not counted as one.
        List<Cheque> register = new java.util.ArrayList<>(buildRegister());
        register.get(0).setMode(com.datagami.rentaxis.domain.entity.enums.ChequeMode.TRANSFER);
        register.get(2).setMode(com.datagami.rentaxis.domain.entity.enums.ChequeMode.TRANSFER);
        Cheque cancelled = chq(4, LocalDate.of(2026, 10, 24), "000002", "ENBD", new BigDecimal("13750"), "RENT");
        cancelled.setStatus(ChequeStatus.CANCELLED);
        register.add(cancelled);
        Path tmpStorage = Files.createTempDirectory("contract-test-");
        ContractGenerationService svc = buildSpyForFullFlow(
                lease, landlord, register, buildLines(false), 3933L, tmpStorage);
        ArgumentCaptor<String> htmlCaptor = ArgumentCaptor.forClass(String.class);
        svc.previewContract(lease.getId());
        verify(svc).renderPdf(htmlCaptor.capture());
        String html = htmlCaptor.getValue();

        assertThat(html).doesNotContain("{{");
        int form = html.indexOf("TENANCY CONTRACT</div>");
        int terms = html.indexOf("ADDITIONAL TERMS AND CONDITIONS");
        int schedule = html.indexOf("LEASE AGREEMENT</div>");
        assertThat(form).isPositive().isLessThan(terms);
        assertThat(terms).isLessThan(schedule);
        assertThat(html).contains("70.42").contains("624159108").contains("12345 67890")
                .contains("Al Barsha South, Dubai").contains("tc-dot on\"></span>Residential")
                .contains("1 cheque + Bank transfer").doesNotContain("2 cheques");
        assertThat(html).doesNotContainIgnoringCase("Land Department").doesNotContainIgnoringCase("Government of Dubai");

        org.mockito.Mockito.doCallRealMethod().when(svc).renderPdf(any(String.class));
        byte[] pdf = svc.renderPdf(html);
        try (var doc = org.apache.pdfbox.Loader.loadPDF(pdf)) {
            String first = new org.apache.pdfbox.text.PDFTextStripper() {{ setStartPage(1); setEndPage(1); }}.getText(doc);
            assertThat(first).contains("TENANCY CONTRACT").contains("Property Information");
            String last = new org.apache.pdfbox.text.PDFTextStripper() {{
                setStartPage(doc.getNumberOfPages()); setEndPage(doc.getNumberOfPages()); }}.getText(doc);
            assertThat(last).contains("LEASE AGREEMENT").contains("Payment Details");
        }
        String out = System.getenv("RENTAXIS_CONTRACT_SAMPLE");
        if (out != null) Files.write(Path.of(out), pdf);
    }

    /**
     * A2 (30 Nov): a cash, transfer or online instalment prints its mode, its due date
     * and its amount, never blank (or stale) cheque details; cheque rows keep their
     * number and bank. And the words beside a figure carry its fils.
     */
    @Test
    void mixedGridPrintsEachModeAndWordsCarryTheFils() throws Exception {
        UUID tenantId = UUID.randomUUID();
        LandlordOrg landlord = buildLandlordOrg(tenantId);
        Property property = buildProperty(tenantId, PropertyType.RESIDENTIAL);
        Unit unit = buildUnit(tenantId, property);
        Lease lease = buildLease(tenantId, unit, buildRenter(tenantId), false);
        lease.setContractNumber(4100L);
        List<LeaseLine> lines = List.of(
                leaseLine(1, "Rent", ChargeBehaviour.RENT, new BigDecimal("47000.50"), false),
                leaseLine(2, "Security Deposit", ChargeBehaviour.DEPOSIT, new BigDecimal("3000"), false));

        Cheque cash = chq(1, LocalDate.of(2026, 4, 20), null, null, new BigDecimal("3000"), "DEPOSIT");
        cash.setMode(com.datagami.rentaxis.domain.entity.enums.ChequeMode.CASH);
        // A transfer row typed with placeholder cheque details: none of them may print.
        Cheque tt = chq(2, LocalDate.of(2026, 4, 24), "TT", "TRANSFER", new BigDecimal("15000.50"), "RENT 1");
        tt.setMode(com.datagami.rentaxis.domain.entity.enums.ChequeMode.TRANSFER);
        Cheque pdc1 = chq(3, LocalDate.of(2026, 8, 24), "100201", "Specimen Bank", new BigDecimal("16000"), "RENT 2");
        Cheque pdc2 = chq(4, LocalDate.of(2026, 12, 24), "100202", "Specimen Bank", new BigDecimal("16000"), "RENT 3");
        List<Cheque> register = List.of(cash, tt, pdc1, pdc2);

        String section4 = service.buildSection4Rows(lease, register, landlord.getName());
        String[] rows = section4.split("</tr>");
        assertThat(rows).hasSize(4);
        assertThat(rows[0]).contains("<td>Cash</td><td>20 Apr 2026</td>").contains("3,000.00")
                .contains("<td></td><td class=\"num\">");
        assertThat(rows[1]).contains("<td>Bank transfer</td><td>24 Apr 2026</td>").contains("15,000.50")
                .contains("<td></td><td class=\"num\">")
                .doesNotContain("TT<").doesNotContain("TRANSFER");
        for (String nonCheque : new String[]{rows[0], rows[1]}) {
            assertThat(nonCheque).doesNotContainIgnoringCase("cheque").doesNotContainIgnoringCase("chq")
                    .doesNotContain("Specimen Bank");
        }
        assertThat(rows[2]).contains("<td>100201</td><td>24 Aug 2026</td>").contains("<td>Specimen Bank</td>");
        assertThat(rows[3]).contains("<td>100202</td><td>24 Dec 2026</td>").contains("<td>Specimen Bank</td>");

        ContractGenerationService svc = buildSpyForFullFlow(
                lease, landlord, register, lines, 4099L, Files.createTempDirectory("contract-test-"));
        ArgumentCaptor<String> htmlCaptor = ArgumentCaptor.forClass(String.class);
        svc.previewContract(lease.getId());
        verify(svc).renderPdf(htmlCaptor.capture());
        String html = htmlCaptor.getValue();

        // Grand total 50,000.50 and its words, fils included.
        assertThat(html).contains("50,000.50").contains("AED Fifty Thousand and Fifty Fils Only");
        // The tenancy form: contract value with fils in words, and the bilingual mode.
        assertThat(html).contains("47,000.50 AED (AED Forty Seven Thousand and Fifty Fils Only)")
                .contains("2 cheques + Cash, Bank transfer")
                .contains("شيكان + نقداً، تحويل بنكي");

        org.mockito.Mockito.doCallRealMethod().when(svc).renderPdf(any(String.class));
        byte[] pdf = svc.renderPdf(html);
        try (var doc = org.apache.pdfbox.Loader.loadPDF(pdf)) {
            String last = new org.apache.pdfbox.text.PDFTextStripper() {{
                setStartPage(doc.getNumberOfPages()); setEndPage(doc.getNumberOfPages()); }}.getText(doc);
            assertThat(last).contains("Cash").contains("Bank transfer").contains("100201")
                    .contains("Fifty Fils");
        }
        String out = System.getenv("RENTAXIS_CONTRACT_MIXED_SAMPLE");
        if (out != null) Files.write(Path.of(out), pdf);
    }

    @Test
    void renderedHtml_isWellFormedForOpenHtmlToPdfXmlParser() throws Exception {
        // OpenHtmlToPdf 1.1.37 parses input HTML through a TRaX (Xalan) XSLT
        // identity transform, which uses the JDK's standard XML SAX parser
        // configured to NOT load external DTDs. That config rejects:
        //   - bare '&' not followed by a valid entity reference
        //   - any named entity reference other than amp/lt/gt/quot/apos
        //   - the substring "--" inside an XML <!-- comment -->
        //   - unclosed/mismatched tags, missing attribute quotes, etc.
        UUID tenantId = UUID.randomUUID();
        LandlordOrg org = buildLandlordOrg(tenantId);
        // Address + name with HTML special chars to ensure the user-text path
        // is also XML-safe through escapeUserText.
        org.setAddress("PO Box 366, Dubai & UAE <main>");
        Property property = buildProperty(tenantId, PropertyType.RESIDENTIAL);
        Unit unit = buildUnit(tenantId, property);
        Renter renter = buildRenter(tenantId);
        renter.setNameEn("Jane & John Doe");
        Lease lease = buildLease(tenantId, unit, renter, false);
        lease.setContractNumber(1751L);

        Path tmpStorage = Files.createTempDirectory("contract-test-");
        ContractGenerationService svc = buildSpyForFullFlow(
                lease, org, buildRegister(), buildLines(false), 1750L, tmpStorage);

        ArgumentCaptor<String> htmlCaptor = ArgumentCaptor.forClass(String.class);
        svc.previewContract(lease.getId());
        verify(svc).renderPdf(htmlCaptor.capture());
        String html = htmlCaptor.getValue();

        // Replicate openhtmltopdf's parser config: no external DTD, no entity
        // resolution beyond the five built-ins.
        javax.xml.parsers.SAXParserFactory spf = javax.xml.parsers.SAXParserFactory.newInstance();
        spf.setNamespaceAware(false);
        spf.setValidating(false);
        spf.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        spf.setFeature("http://xml.org/sax/features/external-general-entities", false);
        spf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        javax.xml.parsers.SAXParser parser = spf.newSAXParser();
        try {
            parser.parse(
                    new java.io.ByteArrayInputStream(html.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                    new org.xml.sax.helpers.DefaultHandler());
        } catch (org.xml.sax.SAXParseException ex) {
            int ctxStart = 0, ctxEnd = Math.min(html.length(), 200);
            int lineNum = ex.getLineNumber();
            if (lineNum > 0) {
                int idx = -1;
                for (int i = 0, line = 1; i < html.length() && line <= lineNum; i++) {
                    if (line == lineNum) { idx = i; break; }
                    if (html.charAt(i) == '\n') line++;
                }
                if (idx > 0) {
                    ctxStart = Math.max(0, idx - 40);
                    ctxEnd = Math.min(html.length(), idx + 120);
                }
            }
            throw new AssertionError(
                    "Rendered contract HTML is not well-formed XML at line "
                            + ex.getLineNumber() + " col " + ex.getColumnNumber()
                            + ": " + ex.getMessage()
                            + "\nContext: " + html.substring(ctxStart, ctxEnd).replace("\n", "\\n"),
                    ex);
        }
    }

    @Test
    void renderContractHtml_escapesUserTextAndIgnoresInjectedPlaceholders() throws Exception {
        UUID tenantId = UUID.randomUUID();
        LandlordOrg org = buildLandlordOrg(tenantId);
        // Address contains both a literal placeholder string and HTML-special chars.
        org.setAddress("P.O.Box 366, {{TENANT_PHONE}} <Dubai> & UAE");
        Property property = buildProperty(tenantId, PropertyType.RESIDENTIAL);
        Unit unit = buildUnit(tenantId, property);
        Renter renter = buildRenter(tenantId);
        renter.setNameEn("Bob & <script>alert(1)</script>");
        Lease lease = buildLease(tenantId, unit, renter, false);
        lease.setContractNumber(1751L);

        Path tmpStorage = Files.createTempDirectory("contract-test-");
        ContractGenerationService svc = buildSpyForFullFlow(
                lease, org, buildRegister(), buildLines(false), 1750L, tmpStorage);

        ArgumentCaptor<String> htmlCaptor = ArgumentCaptor.forClass(String.class);
        svc.previewContract(lease.getId());
        verify(svc).renderPdf(htmlCaptor.capture());
        String html = htmlCaptor.getValue();

        // The literal {{TENANT_PHONE}} embedded in the address must not be substituted
        // — it should appear escaped in the output.
        assertThat(html).contains("{{TENANT_PHONE}}");
        // No remaining real placeholders.
        assertThat(html).doesNotContain("{{LANDLORD_NAME}}");
        assertThat(html).doesNotContain("{{TENANT_NAME}}");
        // HTML-escape the angle brackets and ampersand from user-controlled text.
        assertThat(html).contains("&lt;Dubai&gt;");
        assertThat(html).contains("Bob &amp; &lt;script&gt;alert(1)&lt;/script&gt;");
        // The raw <script>...</script> from the renter name must not appear unescaped.
        assertThat(html).doesNotContain("<script>alert(1)</script>");
    }

    @Test
    void cleanupTenantDocuments_deletesOnlyFilesInsideConfiguredContractRoot() throws Exception {
        Path contractRoot = Files.createTempDirectory("contract-cleanup-root-");
        Path inside = Files.writeString(contractRoot.resolve("inside.pdf"), "contract");
        Path outside = Files.writeString(
                Files.createTempDirectory("contract-cleanup-outside-").resolve("outside.pdf"),
                "keep");

        Field storagePathField = ContractGenerationService.class.getDeclaredField("storagePath");
        storagePathField.setAccessible(true);
        storagePathField.set(service, contractRoot.toString());
        Field azureField = ContractGenerationService.class.getDeclaredField("azureConnectionString");
        azureField.setAccessible(true);
        azureField.set(service, "");

        service.cleanupTenantDocuments(UUID.randomUUID(), List.of(inside.toString(), outside.toString()));

        assertThat(inside).doesNotExist();
        assertThat(outside).exists();
    }

    @Test
    void azureBlobLocation_excludesSasQueryFromEncodedBlobPath() {
        String url = "https://files.blob.core.windows.net/tenant-123/"
                + "contracts%2FRA-1.pdf?sv=2025-01-05&se=2026-09-24T00%3A00%3A00Z&sp=r&sig=secret";

        assertThat(service.extractContainerName(url)).isEqualTo("tenant-123");
        assertThat(service.extractBlobPath(url)).isEqualTo("contracts/RA-1.pdf");
    }

    @Test
    void azureBlobLocation_rejectsNonAzureHosts() {
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> service.extractBlobPath("https://example.com/tenant/contracts%2FRA-1.pdf?sig=secret"))
                .isInstanceOf(RuntimeException.class)
                .hasMessage("Invalid Azure Blob URL");
    }

    @Test
    void generateContract_replacesRejectedDraftDocumentWithoutLeavingOldFile() throws Exception {
        UUID tenantId = UUID.randomUUID();
        LandlordOrg org = buildLandlordOrg(tenantId);
        Property property = buildProperty(tenantId, PropertyType.RESIDENTIAL);
        Unit unit = buildUnit(tenantId, property);
        Renter renter = buildRenter(tenantId);
        Lease lease = buildLease(tenantId, unit, renter, false);
        lease.setStatus(LeaseStatus.DRAFT);

        Path contractRoot = Files.createTempDirectory("contract-rejected-regenerate-");
        Path rejectedPdf = Files.writeString(contractRoot.resolve("rejected.pdf"), "old");
        LeaseDocument rejectedDocument = new LeaseDocument();
        rejectedDocument.setId(UUID.randomUUID());
        rejectedDocument.setLease(lease);
        rejectedDocument.setType(DocumentType.CONTRACT);
        rejectedDocument.setDocumentUrl(rejectedPdf.toString());

        ContractGenerationService svc = buildSpyForFullFlow(
                lease, org, buildRegister(), buildLines(false), 1750L, contractRoot);
        LeaseDocumentRepository docRepo = extractDocRepo(svc);
        when(docRepo.findByLeaseId(lease.getId())).thenReturn(List.of(rejectedDocument));

        LeaseDocumentDTO replacement = svc.generateContract(lease.getId());

        verify(docRepo).deleteAll(List.of(rejectedDocument));
        assertThat(rejectedPdf).doesNotExist();
        assertThat(replacement.getDocumentUrl()).isNotEqualTo(rejectedPdf.toString());
        assertThat(Path.of(replacement.getDocumentUrl())).exists();
        assertThat(lease.getStatus()).isEqualTo(LeaseStatus.PENDING_SIGNATURE);
    }

    /** Reflectively read the LeaseDocumentRepository mock out of the spied service. */
    private LeaseDocumentRepository extractDocRepo(ContractGenerationService svc) throws Exception {
        Field f = ContractGenerationService.class.getDeclaredField("leaseDocumentRepository");
        f.setAccessible(true);
        return (LeaseDocumentRepository) f.get(svc);
    }

    private LeaseRepository extractLeaseRepo(ContractGenerationService svc) throws Exception {
        Field f = ContractGenerationService.class.getDeclaredField("leaseRepository");
        f.setAccessible(true);
        return (LeaseRepository) f.get(svc);
    }

    /**
     * A charge-type name is catalogue text a TENANT_ADMIN or accountant edits, and
     * Section 3 used to print it raw. With markup in it, the renderer fetched
     * whatever the markup pointed at — a cloud-metadata URL, a local file. The name
     * must come out as text, and the renderer itself must not fetch even when a
     * value slips through unescaped.
     */
    @Test
    void chargeTypeNameWithMarkup_isEscapedAndNothingIsFetched() throws Exception {
        java.util.concurrent.atomic.AtomicInteger hits = new java.util.concurrent.atomic.AtomicInteger();
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> { hits.incrementAndGet(); ex.sendResponseHeaders(404, -1); ex.close(); });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/latest/meta-data";
            String name = "Maintenance & Repairs <img src=\"" + url + "\"/> <img src=\"file:///etc/passwd\"/>";

            UUID tenantId = UUID.randomUUID();
            Lease lease = buildLease(tenantId, buildUnit(tenantId, buildProperty(tenantId, PropertyType.RESIDENTIAL)),
                    buildRenter(tenantId), false);
            lease.setContractNumber(9L);
            List<LeaseLine> lines = new ArrayList<>(buildLines(false));
            lines.add(leaseLine(5, name, ChargeBehaviour.FEE, new BigDecimal("150"), false));
            ContractGenerationService svc = buildSpyForFullFlow(lease, buildLandlordOrg(tenantId),
                    buildRegister(), lines, 8L, Files.createTempDirectory("contract-test-"));

            ArgumentCaptor<String> htmlCaptor = ArgumentCaptor.forClass(String.class);
            svc.previewContract(lease.getId());
            verify(svc).renderPdf(htmlCaptor.capture());
            String html = htmlCaptor.getValue();

            assertThat(html).contains("Maintenance &amp; Repairs &lt;img src=&quot;" + url + "&quot;/&gt;");
            assertThat(html).contains("&lt;img src=&quot;file:///etc/passwd&quot;/&gt;");
            assertThat(html).doesNotContain("<img");

            // The escaped contract renders, and makes no request.
            byte[] pdf = service.renderPdf(html);
            assertThat(new String(pdf, 0, 5, java.nio.charset.StandardCharsets.ISO_8859_1)).isEqualTo("%PDF-");
            assertThat(hits.get()).isZero();

            // Defence in depth: the same markup unescaped still fetches nothing.
            String raw = "<html><head><link rel=\"stylesheet\" href=\"" + url + "/c.css\"/></head><body>"
                    + "<img src=\"" + url + "\"/><img src=\"file:///etc/passwd\"/></body></html>";
            service.renderPdf(raw);
            assertThat(hits.get()).isZero();
        } finally {
            server.stop(0);
        }
    }
    /**
     * Break-it R3 portal3 F11: a renter name carrying Arabic, an emoji and bidi
     * controls. The emoji used to print as '#', the controls as stray glyphs, and
     * the Arabic (not in Noto Sans) as '#' too. Now the controls and the emoji are
     * gone and the Arabic prints with the Arabic font, joined (shaped) letters.
     */
    @Test
    void aRenterNameWithArabicEmojiAndBidiControlsPrintsCleanly() throws Exception {
        UUID tenantId = UUID.randomUUID();
        Renter renter = buildRenter(tenantId);
        renter.setNameEn("O'Neil \u200F\u202Eevil\u202C \uD83C\uDFE0 \u0633\u0644\u0627\u0645");
        Lease lease = buildLease(tenantId, buildUnit(tenantId, buildProperty(tenantId, PropertyType.RESIDENTIAL)),
                renter, false);
        lease.setContractNumber(9L);
        ContractGenerationService svc = buildSpyForFullFlow(lease, buildLandlordOrg(tenantId),
                buildRegister(), buildLines(false), 8L, Files.createTempDirectory("contract-test-"));

        ArgumentCaptor<String> htmlCaptor = ArgumentCaptor.forClass(String.class);
        svc.previewContract(lease.getId());
        verify(svc).renderPdf(htmlCaptor.capture());
        byte[] pdf = service.renderPdf(htmlCaptor.getValue());

        String text;
        // The glyphs drawn on the renter-name line, by the Unicode each maps back to.
        List<Integer> nameGlyphs = new ArrayList<>();
        try (org.apache.pdfbox.pdmodel.PDDocument doc = org.apache.pdfbox.Loader.loadPDF(pdf)) {
            text = new org.apache.pdfbox.text.PDFTextStripper() {
                @Override
                protected void writeString(String s, List<org.apache.pdfbox.text.TextPosition> positions)
                        throws java.io.IOException {
                    if (s.contains("O'Neil")) {
                        for (org.apache.pdfbox.text.TextPosition p : positions) {
                            if (p.getUnicode() != null && !p.getUnicode().isEmpty()) {
                                nameGlyphs.add(p.getUnicode().codePointAt(0));
                            }
                        }
                    }
                    super.writeString(s, positions);
                }
            }.getText(doc);
        }
        String nameLine = text.lines().filter(l -> l.contains("O'Neil")).findFirst().orElseThrow();
        System.out.println("F11 name line: " + nameLine.codePoints()
                .mapToObj(cp -> cp < 0x80 ? String.valueOf((char) cp) : String.format("<U+%04X>", cp))
                .collect(java.util.stream.Collectors.joining()));
        assertThat(nameLine).contains("O'Neil").contains("evil");
        assertThat(nameLine).doesNotContain("#");
        assertThat(nameLine.codePoints().filter(com.datagami.rentaxis.core.util.UnicodeText::isInvisibleControl))
                .isEmpty();
        assertThat(nameLine).doesNotContain("\uD83C\uDFE0");
        // The Arabic word is printed in the Arabic font and shaped: its glyphs are the
        // contextual (joined) presentation forms, which fold back to the word in reading
        // order — not '#'s, and not isolated letters printed left to right.
        assertThat(nameLine).contains("\u0633\u0644\u0627\u0645");
        // Shaped: the word is drawn with contextual (joined) presentation-form glyphs —
        // initial seen U+FEB3 and the lam-alef ligature U+FEFC — not isolated letters.
        assertThat(nameGlyphs).contains(0xFEB3, 0xFEFC);
    }

    // ------------------------------------------------------------------
    // Client meeting 7 Dec 2026: total rent on a short term, cash as cash,
    // the unit's parking bays and vehicles on the contract.
    // ------------------------------------------------------------------

    /** The rendered contract HTML for {@code lease} with these lines and this register. */
    private String renderedHtml(ContractGenerationService svc, Lease lease) {
        ArgumentCaptor<String> htmlCaptor = ArgumentCaptor.forClass(String.class);
        svc.previewContract(lease.getId());
        verify(svc).renderPdf(htmlCaptor.capture());
        return htmlCaptor.getValue();
    }

    private static String pdfText(ContractGenerationService svc, String html) throws Exception {
        org.mockito.Mockito.doCallRealMethod().when(svc).renderPdf(any(String.class));
        byte[] pdf = svc.renderPdf(html);
        try (var doc = org.apache.pdfbox.Loader.loadPDF(pdf)) {
            // Whitespace folded: a narrow cell may wrap its words onto two lines.
            return new org.apache.pdfbox.text.PDFTextStripper().getText(doc).replaceAll("\\s+", " ");
        }
    }

    /**
     * Client meeting, 7 Dec: an 82-day cut-off contract's page 1 said "Annual Rent". A term
     * shorter than a year states the rent it charges, with the term, in both
     * languages; the figure is that rent, not a per-year figure nobody pays.
     */
    @Test
    void aShortTermStatesTheTotalRentForTheTermNotAnAnnualRent() throws Exception {
        UUID tenantId = UUID.randomUUID();
        LandlordOrg landlord = buildLandlordOrg(tenantId);
        Property property = buildProperty(tenantId, PropertyType.RESIDENTIAL);
        Unit unit = buildUnit(tenantId, property);
        Lease lease = buildLease(tenantId, unit, buildRenter(tenantId), false);
        lease.setStartDate(LocalDate.of(2026, 10, 1));
        lease.setEndDate(LocalDate.of(2026, 12, 21)); // 82 days
        lease.setContractNumber(77L);
        List<LeaseLine> lines = List.of(leaseLine(1, "Rent", ChargeBehaviour.RENT, new BigDecimal("12350"), false));
        ContractGenerationService svc = buildSpyForFullFlow(
                lease, landlord, List.of(), lines, 76L, Files.createTempDirectory("contract-test-"));

        var v = svc.tenancyFormValues(lease, unit, property, List.of());
        assertThat(v.get("FORM_RENT_LABEL")).isEqualTo("Total Rent (82 days)");
        assertThat(v.get("FORM_RENT_LABEL_AR")).isEqualTo("إجمالي الإيجار (82 يوماً)");
        assertThat(v.get("FORM_ANNUAL_RENT")).startsWith("12,350.00 AED");

        String html = renderedHtml(svc, lease);
        // The label cell (clause 42 of the terms speaks of "Annual Rent" as a measure, and stays).
        assertThat(html).contains("<td class=\"k\">Total Rent (82 days)</td>")
                .doesNotContain(">Annual Rent<").doesNotContain("الإيجار السنوي");
        assertThat(pdfText(svc, html)).contains("Total Rent (82 days)");
    }

    /** A twelve-month term keeps "Annual Rent" and its figure. */
    @Test
    void aTwelveMonthTermKeepsTheAnnualRent() throws Exception {
        UUID tenantId = UUID.randomUUID();
        Property property = buildProperty(tenantId, PropertyType.RESIDENTIAL);
        Unit unit = buildUnit(tenantId, property);
        Lease lease = buildLease(tenantId, unit, buildRenter(tenantId), false); // 24 Apr 2026 - 23 Apr 2027
        ContractGenerationService svc = buildSpyForFullFlow(lease, buildLandlordOrg(tenantId), List.of(),
                buildLines(false), 1L, Files.createTempDirectory("contract-test-"));

        var v = svc.tenancyFormValues(lease, unit, property, List.of());
        assertThat(v.get("FORM_RENT_LABEL")).isEqualTo("Annual Rent");
        assertThat(v.get("FORM_RENT_LABEL_AR")).isEqualTo("الإيجار السنوي");
        assertThat(v.get("FORM_ANNUAL_RENT")).startsWith("55,000.00 AED");
    }

    /**
     * Client meeting, 7 Dec: cash must show as cash. One PDC, one rent instalment in cash and a
     * deposit paid in cash: Section 4 names each cash row Cash, and page 1 states the
     * deposit's own mode beside its amount and counts the cash in the mode of payment.
     */
    @Test
    void cashRentAndACashDepositPrintAsCashAndTheDepositStatesItsMode() throws Exception {
        UUID tenantId = UUID.randomUUID();
        LandlordOrg landlord = buildLandlordOrg(tenantId);
        Property property = buildProperty(tenantId, PropertyType.RESIDENTIAL);
        Unit unit = buildUnit(tenantId, property);
        Lease lease = buildLease(tenantId, unit, buildRenter(tenantId), false);
        lease.setContractNumber(500L);
        List<LeaseLine> lines = List.of(
                leaseLine(1, "Rent", ChargeBehaviour.RENT, new BigDecimal("55000"), false),
                leaseLine(2, "Security Deposit", ChargeBehaviour.DEPOSIT, new BigDecimal("3000"), false));
        Cheque pdc = chq(1, LocalDate.of(2026, 4, 24), "300101", "Specimen Bank", new BigDecimal("27500"), "Rent - 1st");
        pdc.setRowKind(com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.RENT);
        Cheque cashRent = chq(2, LocalDate.of(2026, 10, 24), null, null, new BigDecimal("27500"), "Rent - 2nd");
        cashRent.setMode(com.datagami.rentaxis.domain.entity.enums.ChequeMode.CASH);
        cashRent.setRowKind(com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.RENT);
        Cheque cashDeposit = chq(3, LocalDate.of(2026, 4, 20), null, null, new BigDecimal("3000"), "Security Deposit");
        cashDeposit.setMode(com.datagami.rentaxis.domain.entity.enums.ChequeMode.CASH);
        cashDeposit.setRowKind(com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.DEPOSIT);
        List<Cheque> register = List.of(pdc, cashRent, cashDeposit);
        ContractGenerationService svc = buildSpyForFullFlow(
                lease, landlord, register, lines, 499L, Files.createTempDirectory("contract-test-"));

        String html = renderedHtml(svc, lease);
        assertThat(html).contains("3,000.00 AED (Cash)").contains("1 cheque + Cash");
        String[] rows = svc.buildSection4Rows(lease, register, landlord.getName()).split("</tr>");
        assertThat(rows[0]).contains("<td>300101</td>");
        assertThat(rows[1]).contains("<td>Cash</td>").contains("27,500.00");
        assertThat(rows[2]).contains("<td>Cash</td>").contains("3,000.00");

        String text = pdfText(svc, html);
        assertThat(text).contains("3,000.00 AED (Cash)").contains("1 cheque + Cash");
        String schedule = text.substring(text.indexOf("Payment Details"));
        assertThat(schedule.split("Cash", -1)).hasSize(3);
    }

    /** A deposit paid by cheque says so too; a register with no deposit row adds nothing. */
    @Test
    void theDepositModeComesFromItsOwnRows() throws Exception {
        UUID tenantId = UUID.randomUUID();
        Property property = buildProperty(tenantId, PropertyType.RESIDENTIAL);
        Unit unit = buildUnit(tenantId, property);
        Lease lease = buildLease(tenantId, unit, buildRenter(tenantId), false);
        ContractGenerationService svc = buildSpyForFullFlow(lease, buildLandlordOrg(tenantId), List.of(),
                buildLines(false), 1L, Files.createTempDirectory("contract-test-"));
        Cheque deposit = chq(1, LocalDate.of(2026, 4, 20), "1", "B", new BigDecimal("3000"), "Security Deposit");
        deposit.setRowKind(com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.DEPOSIT);

        assertThat(svc.tenancyFormValues(lease, unit, property, List.of(deposit)).get("FORM_DEPOSIT"))
                .startsWith("3,000.00 AED (Cheque)");
        assertThat(svc.tenancyFormValues(lease, unit, property, List.of()).get("FORM_DEPOSIT"))
                .isEqualTo("3,000.00 AED");
    }

    private static com.datagami.rentaxis.domain.entity.ParkingSpot bay(String number, String plate) {
        com.datagami.rentaxis.domain.entity.ParkingSpot s = new com.datagami.rentaxis.domain.entity.ParkingSpot();
        s.setId(UUID.randomUUID());
        s.setSpotNumber(number);
        s.setVehiclePlate(plate);
        return s;
    }

    /**
     * Client meeting, 7 Dec: the unit's parking on the contract. Every bay attached to the unit,
     * with the vehicle plate when one is recorded, on page 1 and in the schedule;
     * nothing at all when the unit has no bay. The bays are read for the lease's own
     * organisation.
     */
    @Test
    void theUnitsAttachedBaysAndVehiclesPrintOnTheContract() throws Exception {
        UUID tenantId = UUID.randomUUID();
        Property property = buildProperty(tenantId, PropertyType.RESIDENTIAL);
        Unit unit = buildUnit(tenantId, property);
        unit.setId(UUID.randomUUID());
        Lease lease = buildLease(tenantId, unit, buildRenter(tenantId), false);
        lease.setContractNumber(9L);
        ContractGenerationService svc = buildSpyForFullFlow(lease, buildLandlordOrg(tenantId), buildRegister(),
                buildLines(false), 8L, Files.createTempDirectory("contract-test-"));
        com.datagami.rentaxis.domain.repository.ParkingSpotRepository spots =
                mock(com.datagami.rentaxis.domain.repository.ParkingSpotRepository.class);
        when(spots.findActiveAttachedTo(tenantId, List.of(unit.getId())))
                .thenReturn(List.of(bay("P-12", "Dubai A 12345"), bay("P-13", null)));
        svc.setParkingSpots(spots);

        String html = renderedHtml(svc, lease);
        String parking = "Bay P-12 (Vehicle: Dubai A 12345), Bay P-13";
        assertThat(html.split(java.util.regex.Pattern.quote(parking), -1)).hasSize(3);
        String text = pdfText(svc, html);
        assertThat(text).contains("Bay P-12 (Vehicle: Dubai A 12345)");

        when(spots.findActiveAttachedTo(tenantId, List.of(unit.getId()))).thenReturn(List.of());
        org.mockito.Mockito.clearInvocations(svc);
        doReturn(STUB_PDF_BYTES).when(svc).renderPdf(any(String.class));
        String none = renderedHtml(svc, lease);
        assertThat(none).doesNotContain("Bay ").doesNotContain("Vehicle:").doesNotContain("{{");
    }

    /**
     * Review of #527: the rent label turns at 360 days — the window {@code annualise}
     * treats as a year. 359 days is a short term; 360 is a year.
     */
    @Test
    void theRentLabelTurnsAnnualAt360Days() {
        UUID tenantId = UUID.randomUUID();
        Property property = buildProperty(tenantId, PropertyType.RESIDENTIAL);
        Lease lease = buildLease(tenantId, buildUnit(tenantId, property), buildRenter(tenantId), false);
        List<LeaseLine> lines = List.of(leaseLine(1, "Rent", ChargeBehaviour.RENT, new BigDecimal("59000"), false));
        lease.setStartDate(LocalDate.of(2027, 1, 1));

        lease.setEndDate(LocalDate.of(2027, 1, 1).plusDays(358)); // 359 days
        var shortTerm = ContractGenerationService.rentRow(lease, lines);
        assertThat(shortTerm.labelEn()).isEqualTo("Total Rent (359 days)");
        assertThat(shortTerm.labelAr()).isEqualTo("إجمالي الإيجار (359 يوماً)");
        assertThat(shortTerm.amount()).isEqualByComparingTo("59000");

        lease.setEndDate(LocalDate.of(2027, 1, 1).plusDays(359)); // 360 days
        var year = ContractGenerationService.rentRow(lease, lines);
        assertThat(year.labelEn()).isEqualTo("Annual Rent");
        assertThat(year.labelAr()).isEqualTo("الإيجار السنوي");
    }

    /** Review of #527: the Arabic noun agrees with the last two digits past 100 too. */
    @Test
    void daysInArabicAgreeWithTheCount() {
        assertThat(ContractGenerationService.daysAr(1)).isEqualTo("يوم واحد");
        assertThat(ContractGenerationService.daysAr(2)).isEqualTo("يومان");
        assertThat(ContractGenerationService.daysAr(3)).isEqualTo("3 أيام");
        assertThat(ContractGenerationService.daysAr(10)).isEqualTo("10 أيام");
        assertThat(ContractGenerationService.daysAr(11)).isEqualTo("11 يوماً");
        assertThat(ContractGenerationService.daysAr(82)).isEqualTo("82 يوماً");
        assertThat(ContractGenerationService.daysAr(99)).isEqualTo("99 يوماً");
        assertThat(ContractGenerationService.daysAr(100)).isEqualTo("100 يوم");
        assertThat(ContractGenerationService.daysAr(102)).isEqualTo("102 يوم");
        assertThat(ContractGenerationService.daysAr(105)).isEqualTo("105 أيام");
        assertThat(ContractGenerationService.daysAr(111)).isEqualTo("111 يوماً");
        assertThat(ContractGenerationService.daysAr(200)).isEqualTo("200 يوم");
        assertThat(ContractGenerationService.daysAr(359)).isEqualTo("359 يوماً");
    }

    /**
     * Review of #527: the parking row's Arabic side reads in Arabic — "موقف" and
     * "المركبة" — on page 1 and in the schedule; bay and plate as typed, escaped.
     */
    @Test
    void theParkingRowHasAnArabicLine() throws Exception {
        assertThat(ContractGenerationService.parkingTextAr(List.of(bay("P-12", " Dubai A 12345 "), bay("P<13", null))))
                .isEqualTo("موقف P-12 (المركبة: Dubai A 12345)، موقف P&lt;13");
        assertThat(ContractGenerationService.parkingTextAr(List.of())).isEmpty();

        UUID tenantId = UUID.randomUUID();
        Property property = buildProperty(tenantId, PropertyType.RESIDENTIAL);
        Unit unit = buildUnit(tenantId, property);
        unit.setId(UUID.randomUUID());
        Lease lease = buildLease(tenantId, unit, buildRenter(tenantId), false);
        lease.setContractNumber(9L);
        ContractGenerationService svc = buildSpyForFullFlow(lease, buildLandlordOrg(tenantId), buildRegister(),
                buildLines(false), 8L, Files.createTempDirectory("contract-test-"));
        com.datagami.rentaxis.domain.repository.ParkingSpotRepository spots =
                mock(com.datagami.rentaxis.domain.repository.ParkingSpotRepository.class);
        when(spots.findActiveAttachedTo(tenantId, List.of(unit.getId())))
                .thenReturn(List.of(bay("P-12", "Dubai A 12345")));
        svc.setParkingSpots(spots);

        String html = renderedHtml(svc, lease);
        String ar = "موقف P-12 (المركبة: Dubai A 12345)";
        // Page 1's value cell and the schedule's row each carry the Arabic line.
        assertThat(html.split(java.util.regex.Pattern.quote(ar), -1)).hasSize(3);
        assertThat(html).contains("موقف السيارات : " + ar);
    }

    /** Client, 11 Dec 2026 (#1): the words, then the short form in brackets, in English and Arabic. */
    @Test
    void theUnitTypeReadsInWordsWithTheShortFormInBrackets() {
        var T = com.datagami.rentaxis.domain.entity.enums.UnitType.class;
        assertThat(ContractGenerationService.unitTypeWords(Enum.valueOf(T, "BHK1"))).isEqualTo("1 Bedroom + Hall (1BHK)");
        assertThat(ContractGenerationService.unitTypeWords(Enum.valueOf(T, "BHK2"))).isEqualTo("2 Bedrooms + Hall (2BHK)");
        assertThat(ContractGenerationService.unitTypeWords(Enum.valueOf(T, "BHK3"))).isEqualTo("3 Bedrooms + Hall (3BHK)");
        assertThat(ContractGenerationService.unitTypeWords(Enum.valueOf(T, "STUDIO"))).isEqualTo("Studio");
        assertThat(ContractGenerationService.unitTypeWordsAr(Enum.valueOf(T, "BHK1"))).isEqualTo("غرفة نوم وصالة (1BHK)");
        assertThat(ContractGenerationService.unitTypeWordsAr(Enum.valueOf(T, "BHK2"))).isEqualTo("غرفتا نوم وصالة (2BHK)");
        assertThat(ContractGenerationService.unitTypeWordsAr(Enum.valueOf(T, "BHK3"))).isEqualTo("3 غرف نوم وصالة (3BHK)");
        // Every type has both, and the DLD box carries the two, English first.
        for (var type : com.datagami.rentaxis.domain.entity.enums.UnitType.values()) {
            assertThat(ContractGenerationService.unitTypeWords(type)).isNotBlank();
            assertThat(ContractGenerationService.unitTypeWordsAr(type)).isNotBlank();
        }
        assertThat(ContractGenerationService.unitTypeWordsBilingual(Enum.valueOf(T, "BHK2")))
                .isEqualTo("2 Bedrooms + Hall (2BHK)<div style=\"direction:rtl; text-align:left;\">غرفتا نوم وصالة (2BHK)</div>");
        assertThat(ContractGenerationService.unitTypeWordsBilingual(null)).isEqualTo("&#160;");
    }
}
