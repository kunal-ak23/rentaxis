package com.datagami.rentaxis.core.service.report.receivables;

import com.datagami.rentaxis.api.dto.lease.RenewLeaseRequest;
import com.datagami.rentaxis.api.dto.lease.TerminateLeaseRequest;
import com.datagami.rentaxis.api.dto.report.ReportGridDTO;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.service.lease.LeaseRenewalService;
import com.datagami.rentaxis.core.service.lease.LeaseTerminationService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.service.report.grid.ExportFormat;
import com.datagami.rentaxis.core.service.report.grid.ReportLabels;
import com.datagami.rentaxis.core.service.report.receivables.LeaseDumpReportService.Filter;
import com.datagami.rentaxis.core.service.report.receivables.LeaseDumpReportService.State;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Renter;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import com.datagami.rentaxis.domain.repository.UserRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.datagami.rentaxis.testsupport.LaterBusinessDayConfig;
import com.datagami.rentaxis.testsupport.LeaseTestFixtures;
import com.datagami.rentaxis.testsupport.XlsxText;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.vatLine;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The Lease Dump on synthetic data: one organisation with contracts in several statuses (an active one, its renewal
 * draft, a terminated one, a plain draft with VAT and a parking bay on its unit) and a second organisation whose
 * contract must never show.
 */
@Import(LaterBusinessDayConfig.class)
@SpringBootTest
class LeaseDumpReportIT extends AbstractPostgresIT {

    static final LocalDate CONTRACT = LocalDate.parse("2026-09-16");
    static final LocalDate START = LocalDate.parse("2026-10-02");
    static final LocalDate END = LocalDate.parse("2027-10-01");

    @Autowired LeaseDumpReportService service;
    @Autowired ReportLabels labels;
    @Autowired LeaseService leaseService;
    @Autowired ChequeGenerationService grid;
    @Autowired LeasePostingService leasePosting;
    @Autowired LeaseRenewalService renewal;
    @Autowired LeaseTerminationService termination;
    @Autowired AccountService accountService;
    @Autowired PropertyService propertyService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired ChargeTypeService chargeTypeService;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired RenterRepository renterRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired JdbcTemplate jdbc;

    LeaseTestFixtures fx;
    Property towers;
    UUID active;
    UUID renewalDraft;
    UUID terminated;
    UUID draftVat;
    UUID towersDraft;

    @BeforeEach
    void setUp() {
        fx = fixtures().bootstrap().withLeaseServices(leaseService, grid, leasePosting);
        Renter alpha = fx.createRenter("Tenant A");
        Unit u101 = fx.unit();
        // Rent 12,000 less a 600 discount, parking fee 1,200, deposit 1,000.
        active = fx.postedLease(u101, alpha, CONTRACT, START, END,
                List.of(line("RENT", "12000", "600"), line("PARKING_FEE", "1200"), line("SECURITY_DEPOSIT", "1000")),
                4, null).lease().getId();
        jdbc.update("update leases set ejari_number = 'EJ-0001' where id = ?", active);
        jdbc.update("insert into parking_spots (id, tenant_id, property_id, spot_number, attached_unit_id)"
                + " values (?, ?, ?, 'P-12', ?)", UUID.randomUUID(), fx.tenantId(), fx.property().getId(), u101.getId());
        jdbc.update("insert into parking_spots (id, tenant_id, property_id, spot_number, attached_unit_id)"
                + " values (?, ?, ?, 'P-07', ?)", UUID.randomUUID(), fx.tenantId(), fx.property().getId(), u101.getId());

        renewalDraft = renewal.renew(active, new RenewLeaseRequest(LocalDate.parse("2027-09-01"),
                LocalDate.parse("2027-10-02"), LocalDate.parse("2028-10-01"), null, false, null, "EJ-0002", null,
                null)).getId();

        Unit u102 = fx.createUnit(fx.property(), "102");
        terminated = fx.postedLease(u102, fx.createRenter("Tenant B"), CONTRACT, START, END,
                List.of(line("RENT", "6000")), 2, null).lease().getId();
        termination.terminate(terminated, new TerminateLeaseRequest(LocalDate.parse("2027-02-15"), null, null,
                "Tenant relocating"), null);

        Unit u103 = fx.createUnit(fx.property(), "103");
        draftVat = fx.draftLease(u103, fx.createRenter("Tenant C"), CONTRACT, START, END,
                List.of(vatLine("RENT", "10000"), line("SECURITY_DEPOSIT", "500")));

        towers = fx.createProperty("TWR");
        towersDraft = fx.draftLease(fx.createUnit(towers, "201"), fx.createRenter("Tenant D"), CONTRACT, START, END,
                List.of(line("RENT", "8000")));
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    @Test
    void oneRowPerContractInEveryStatusWithTheRenewalLinkedToItsPredecessor() {
        ReportGridDTO g = json(service.leaseDump(new Filter(null, null, "en"), "it"));
        List<Map<String, String>> rows = rows(g);
        assertThat(rows).hasSize(5);
        assertThat(rows).extracting(r -> r.get("tenant")).containsExactlyInAnyOrder("Tenant A", "Tenant A", "Tenant B",
                "Tenant C", "Tenant D");
        assertThat(rows).extracting(r -> r.get("status")).containsExactlyInAnyOrder("Active", "Draft", "Terminated",
                "Draft", "Draft");

        Map<String, String> orig = row(rows, active, g);
        Map<String, String> renewed = row(rows, renewalDraft, g);
        assertThat(orig.get("kind")).isEqualTo("New");
        assertThat(orig.get("renewalOf")).isNull();
        assertThat(renewed.get("kind")).isEqualTo("Renewal");
        assertThat(renewed.get("renewalOf")).isEqualTo(orig.get("contractNo")).isNotBlank();
        assertThat(renewed.get("ejari")).isEqualTo("EJ-0002");
        assertThat(renewed.get("startDate")).isEqualTo("2027-10-02");
        assertThat(renewed.get("endDate")).isEqualTo("2028-10-01");
    }

    @Test
    void theContractRowCarriesItsMoneyDatesParkingAndPostingFacts() {
        ReportGridDTO g = json(service.leaseDump(new Filter(null, null, "en"), "it"));
        Map<String, String> a = row(rows(g), active, g);
        assertThat(a).containsEntry("rent", "12000.00").containsEntry("discounts", "600.00")
                .containsEntry("otherCharges", "1200.00").containsEntry("contractAmount", "12600.00")
                .containsEntry("vat", "0.00").containsEntry("totalValue", "12600.00")
                .containsEntry("deposit", "1000.00").containsEntry("building", fx.propertyName())
                .containsEntry("unit", "101").containsEntry("status", "Active")
                .containsEntry("startDate", "2026-10-02").containsEntry("endDate", "2027-10-01")
                .containsEntry("contractDate", "2026-09-16").containsEntry("termDays", "365")
                .containsEntry("ejari", "EJ-0001").containsEntry("parking", "P-07, P-12")
                .containsEntry("paymentMethod", "Cheque");
        assertThat(a.get("contractNo")).matches("[A-Z]+_[0-9a-f]{4}/\\d+");
        assertThat(row(rows(g), draftVat, g).get("contractNo")).isEqualTo("No number yet");
        assertThat(a.get("postedAt")).isNotBlank();
        assertThat(a.get("createdAt")).isNotBlank();
        assertThat(a.get("noticeDate")).isNull();
        assertThat(a.get("terminatedOn")).isNull();
        // The rent, the fee and the deposit are three rows of the grid, plus one rent instalment each: 4 + fee + deposit.
        assertThat(Integer.parseInt(a.get("instalments"))).isGreaterThanOrEqualTo(4);

        Map<String, String> t = row(rows(g), terminated, g);
        assertThat(t).containsEntry("status", "Terminated").containsEntry("terminatedOn", "2027-02-15");
        assertThat(t.get("parking")).isNull();

        Map<String, String> v = row(rows(g), draftVat, g);
        assertThat(v).containsEntry("rent", "10000.00").containsEntry("vat", "500.00")
                .containsEntry("contractAmount", "10000.00").containsEntry("totalValue", "10500.00")
                .containsEntry("deposit", "500.00").containsEntry("instalments", "0");
    }

    @Test
    void theReportTotalSumsEveryMoneyColumnOverTheRows() {
        ReportGridDTO g = json(service.leaseDump(new Filter(null, null, "en"), "it"));
        Map<String, String> total = total(g);
        // Every summed column of the REPORT TOTAL is the sum of the rows above it, to the fils.
        for (String col : List.of("rent", "discounts", "otherCharges", "contractAmount", "vat", "totalValue", "deposit")) {
            java.math.BigDecimal sum = rows(g).stream().map(r -> new java.math.BigDecimal(r.get(col)))
                    .reduce(java.math.BigDecimal.ZERO, java.math.BigDecimal::add);
            assertThat(new java.math.BigDecimal(total.get(col))).as(col).isEqualByComparingTo(sum);
        }
        // The renewal carries the active contract's rent after its discount (11,400) and its parking fee:
        // rent 12,000 + 11,400 + 6,000 + 10,000 + 8,000, fees 1,200 twice, one 600 discount.
        assertThat(total).containsEntry("rent", "47400.00").containsEntry("otherCharges", "2400.00")
                .containsEntry("vat", "500.00").containsEntry("discounts", "600.00");
    }

    @Test
    void theBuildingAndStatusFiltersNarrowTheRows() {
        ReportGridDTO towersOnly = json(service.leaseDump(new Filter(towers.getId(), null, "en"), "it"));
        assertThat(rows(towersOnly)).extracting(r -> r.get("tenant")).containsExactly("Tenant D");
        assertThat(towersOnly.meta().lines()).anyMatch(s -> s.contains(towers.getNameEn()));

        ReportGridDTO drafts = json(service.leaseDump(new Filter(null, Set.of(LeaseStatus.DRAFT), "en"), "it"));
        assertThat(rows(drafts)).hasSize(3).allMatch(r -> "Draft".equals(r.get("status")));

        ReportGridDTO two = json(service.leaseDump(
                new Filter(null, Set.of(LeaseStatus.TERMINATED, LeaseStatus.ACTIVE), "en"), "it"));
        assertThat(rows(two)).extracting(r -> r.get("status")).containsExactlyInAnyOrder("Active", "Terminated");
    }

    /** A status filter that leaves the predecessor out still names it, from one batched read. */
    @Test
    void aFilterThatLeavesThePredecessorOutStillNamesIt() {
        ReportGridDTO all = json(service.leaseDump(new Filter(null, null, "en"), "it"));
        String origNo = row(rows(all), active, all).get("contractNo");
        ReportGridDTO drafts = json(service.leaseDump(new Filter(null, Set.of(LeaseStatus.DRAFT), "en"), "it"));
        assertThat(row(rows(drafts), renewalDraft, drafts).get("renewalOf")).isEqualTo(origNo);
    }

    /** A transfer fills the same column; its label is "Previous contract", the one name for both kinds. */
    @Test
    void thePredecessorColumnIsLabelledPreviousContract() {
        ReportGridDTO g = json(service.leaseDump(new Filter(null, null, "en"), "it"));
        assertThat(g.columns()).anyMatch(c -> "Previous contract".equals(c.label()));
        ReportGridDTO ar = json(service.leaseDump(new Filter(null, null, "ar"), "it"));
        assertThat(ar.columns()).anyMatch(c -> "العقد السابق".equals(c.label()));
    }

    /** Created by and posted by name a super admin too: that user row has no organisation. */
    @Test
    void aSuperAdminCreatorIsNamed() {
        UUID admin = jdbc.queryForObject("select id from users where tenant_id = ? limit 1", UUID.class, fx.tenantId());
        String expected = jdbc.queryForObject("select coalesce(nullif(name, ''), email) from users where id = ?",
                String.class, admin);
        jdbc.update("update users set tenant_id = null where id = ?", admin);
        jdbc.update("update lease_events set created_by = ? where lease_id = ?", admin, active);
        jdbc.update("update leases set posted_by = ? where id = ?", admin, active);
        ReportGridDTO g = json(service.leaseDump(new Filter(null, null, "en"), "it"));
        Map<String, String> a = row(rows(g), active, g);
        assertThat(a.get("createdBy")).isEqualTo(expected).isNotBlank();
        assertThat(a.get("postedBy")).isEqualTo(expected);
    }

    /** An imported contract has no creation event: the import batch and its job say who made it and when. */
    @Test
    void anImportedContractIsCreditedToItsImportBatch() {
        UUID importer = jdbc.queryForObject("select id from users where tenant_id = ? limit 1", UUID.class, fx.tenantId());
        String expected = jdbc.queryForObject("select coalesce(nullif(name, ''), email) from users where id = ?",
                String.class, importer);
        UUID job = UUID.randomUUID();
        UUID batch = UUID.randomUUID();
        jdbc.update("insert into import_jobs (id, tenant_id, created_by, created_at) values (?, ?, ?, '2026-05-03 09:00:00+04')",
                job, fx.tenantId(), importer);
        jdbc.update("insert into import_batches (id, tenant_id, status, import_job_id, created_at)"
                + " values (?, ?, 'POSTED', ?, '2026-05-03 09:30:00+04')", batch, fx.tenantId(), job);
        jdbc.update("insert into import_batch_leases (batch_id, lease_id) values (?, ?)", batch, terminated);
        jdbc.update("delete from lease_events where lease_id = ?", terminated);
        ReportGridDTO g = json(service.leaseDump(new Filter(null, null, "en"), "it"));
        Map<String, String> t = row(rows(g), terminated, g);
        assertThat(t.get("createdBy")).isEqualTo(expected);
        assertThat(t.get("createdAt")).isEqualTo("2026-05-03");
        // A contract with a creation event keeps it.
        assertThat(row(rows(g), active, g).get("createdAt")).isNotEqualTo("2026-05-03");
    }

    /** A cheque saved before row kinds existed: the deposit one (narration and amount) is not an instalment. */
    @Test
    void aDepositChequeWithoutARowKindIsNotCountedAsAnInstalment() {
        ReportGridDTO before = json(service.leaseDump(new Filter(null, null, "en"), "it"));
        int n = Integer.parseInt(row(rows(before), active, before).get("instalments"));
        UUID depositCheque = jdbc.queryForObject("select id from cheques where lease_id = ? and row_kind = 'DEPOSIT'"
                + " limit 1", UUID.class, active);
        jdbc.update("update cheques set row_kind = null, narration = 'Security Deposit' where id = ?", depositCheque);
        ReportGridDTO after = json(service.leaseDump(new Filter(null, null, "en"), "it"));
        assertThat(Integer.parseInt(row(rows(after), active, after).get("instalments"))).isEqualTo(n);
    }

    /** Another organisation's contracts, tenants and buildings never show, and its building id is a 404. */
    @Test
    void anotherOrganisationsContractsNeverAppear() {
        UUID ours = fx.tenantId();
        LeaseTestFixtures other = fixtures().bootstrap().withLeaseServices(leaseService, grid, leasePosting);
        UUID foreign = other.draftLease(other.unit(), other.createRenter("Other Org Tenant"), CONTRACT, START, END,
                List.of(line("RENT", "9000")));
        UUID foreignProperty = other.property().getId();

        TenantContextHolder.setTenantId(ours);
        ReportGridDTO g = json(service.leaseDump(new Filter(null, null, "en"), "it"));
        assertThat(rows(g)).hasSize(5);
        assertThat(texts(g)).noneMatch(s -> s.contains("Other Org") || s.contains(other.propertyName()));
        assertThat(g.items().stream().map(ReportGridDTO.Item::refs).map(m -> m.get("leaseId")))
                .doesNotContain(foreign.toString());
        assertThatThrownBy(() -> service.leaseDump(new Filter(foreignProperty, null, "en"), "it"))
                .isInstanceOf(NotFoundException.class);

        TenantContextHolder.setTenantId(other.tenantId());
        ReportGridDTO theirs = json(service.leaseDump(new Filter(null, null, "en"), "it"));
        assertThat(rows(theirs)).extracting(r -> r.get("tenant")).containsExactly("Other Org Tenant");
        TenantContextHolder.setTenantId(ours);
    }

    /**
     * The 14 Dec 2026 filters: {@code asOf} keeps the contracts made on or before the day (contract date, else
     * agreement, else start), and the state is where each stood on it, from its dates (the stored status is today's).
     * Drafts have no state.
     */
    @Test
    void asOfKeepsTheContractsMadeByThenAndTheStateIsWhereEachStoodThatDay() {
        // Till 31 Aug 2027: the renewal draft (contract date 1 Sep) is not made yet; before 16 Sep 2026 nothing is.
        assertThat(leases(new Filter(null, null, LocalDate.parse("2027-08-31"), null, "en")))
                .containsExactlyInAnyOrder(active, terminated, draftVat, towersDraft);
        assertThat(leases(new Filter(null, null, LocalDate.parse("2026-09-15"), null, "en"))).isEmpty();

        // Both posted contracts run on 1 Feb and on the termination day itself; on 1 Mar one is terminated.
        assertThat(leases(on("2027-02-01", State.ACTIVE))).containsExactlyInAnyOrder(active, terminated);
        assertThat(leases(on("2027-02-15", State.ACTIVE))).containsExactlyInAnyOrder(active, terminated);
        assertThat(leases(on("2027-03-01", State.ACTIVE))).containsExactly(active);
        assertThat(leases(on("2027-03-01", State.TERMINATED))).containsExactly(terminated);
        assertThat(leases(on("2027-03-01", State.EXPIRED))).isEmpty();
        assertThat(leases(on("2026-10-01", State.ACTIVE))).as("not started yet").isEmpty();

        // Past its end with its renewal still a draft: expired, not renewed.
        assertThat(leases(on("2027-11-01", State.EXPIRED))).containsExactly(active);
        assertThat(leases(on("2027-11-01", State.RENEWED))).isEmpty();

        // Once the renewal is on the books: renewed (expired and replaced), and the renewal is the active one.
        fx.generateGrid(renewalDraft, 4, LocalDate.parse("2027-10-02"));
        leasePosting.post(renewalDraft);
        assertThat(leases(on("2027-11-01", State.RENEWED))).containsExactly(active);
        assertThat(leases(on("2027-11-01", State.EXPIRED))).isEmpty();
        assertThat(leases(on("2027-11-01", State.ACTIVE))).containsExactly(renewalDraft);
        // On its last day it is still active, whatever its stored status says today.
        assertThat(leases(on("2027-10-01", State.ACTIVE))).containsExactly(active);
        // The state and the stored status filter together.
        assertThat(leases(new Filter(null, Set.of(LeaseStatus.TERMINATED), LocalDate.parse("2027-03-01"),
                State.ACTIVE, "en"))).isEmpty();

        ReportSheet s = service.leaseDump(on("2027-11-01", State.RENEWED), "it");
        assertThat(XlsxText.of(s.file(ExportFormat.XLSX, labels, 50_000, List.of())))
                .contains("Status on the day", "Renewed");
        assertThat(s.filename(ExportFormat.XLSX)).isEqualTo("lease-dump-2027-11-01.xlsx");
        String ar = XlsxText.of(service.leaseDump(new Filter(null, null, LocalDate.parse("2027-11-01"), State.RENEWED,
                "ar"), "it").file(ExportFormat.XLSX, labels, 50_000, List.of()));
        assertThat(ar).contains("وضع العقد في التاريخ", "منتهي ومجدد");
    }

    /** No day and no state: every contract, as before the filters existed. */
    @Test
    void withoutTheNewFiltersEveryContractStillShows() {
        assertThat(leases(new Filter(null, null, null, null, "en")))
                .containsExactlyInAnyOrder(active, renewalDraft, terminated, draftVat, towersDraft);
    }

    @Test
    void xlsxAndCsvCarryTheSameRowsInEnglishAndArabic() throws IOException {
        for (String lang : List.of("en", "ar")) {
            ReportSheet s = service.leaseDump(new Filter(null, null, lang), "it");
            byte[] xlsx = s.file(ExportFormat.XLSX, labels, 50_000, List.of());
            XSSFSheet sheet = new XSSFWorkbook(new ByteArrayInputStream(xlsx)).getSheetAt(0);
            assertThat(sheet.isRightToLeft()).isEqualTo("ar".equals(lang));
            int headerRow = headerRow(sheet);
            List<String> headers = cells(sheet, headerRow);
            assertThat(headers.get(0)).isEqualTo("ar".equals(lang) ? "رقم العقد" : "Contract No.");
            assertThat(headers).hasSize(LeaseDumpReportService.COLUMNS.size());
            // 5 contracts, then the REPORT TOTAL row.
            int tenantCol = headers.indexOf("ar".equals(lang) ? "المستأجر" : "Tenant");
            int data = 0;
            for (int r = headerRow + 1; r <= sheet.getLastRowNum(); r++) {
                Cell c = sheet.getRow(r) == null ? null : sheet.getRow(r).getCell(tenantCol);
                if (c != null && c.getCellType() == CellType.STRING && c.getStringCellValue().startsWith("Tenant ")) {
                    data++;
                }
            }
            assertThat(data).as("contract rows in the %s workbook", lang).isEqualTo(5);

            String csv = new String(s.file(ExportFormat.CSV, labels, 50_000, List.of()), StandardCharsets.UTF_8);
            assertThat(csv).contains("Tenant A", "Tenant D", "EJ-0002");
            assertThat(csv).startsWith("\uFEFF" + ("ar".equals(lang) ? "رقم العقد" : "Contract No."));
            // A hidden column is left out of the file.
            String lean = new String(s.file(ExportFormat.CSV, labels, 50_000, List.of("ejari", "parking")),
                    StandardCharsets.UTF_8);
            assertThat(lean).doesNotContain("EJ-0002").doesNotContain("P-07");
        }
        assertThat(service.leaseDump(new Filter(null, null, "en"), "it").filename(ExportFormat.XLSX))
                .startsWith("lease-dump-").endsWith(".xlsx");
    }

    // ------------------------------------------------------------------

    private static int headerRow(XSSFSheet sheet) {
        for (int r = 0; r <= sheet.getLastRowNum(); r++) {
            if (sheet.getRow(r) != null && sheet.getRow(r).getCell(0) != null
                    && sheet.getRow(r).getCell(0).getCellType() == CellType.STRING
                    && List.of("Contract No.", "رقم العقد").contains(sheet.getRow(r).getCell(0).getStringCellValue())) {
                return r;
            }
        }
        throw new AssertionError("no header row");
    }

    private static List<String> cells(XSSFSheet sheet, int row) {
        return java.util.stream.IntStream.range(0, sheet.getRow(row).getLastCellNum())
                .mapToObj(i -> sheet.getRow(row).getCell(i).getStringCellValue()).toList();
    }

    /**
     * The state follows {@code LeaseRepository.coveringOn}: a contract terminated after its end date runs to its
     * termination day, a contract on hold keeps running past its end, and a terminated contract with no termination
     * date has no state.
     */
    @Test
    void theStateFollowsTheOccupancyRuleForLateTerminationsHoldoversAndUndatedTerminations() {
        // Terminated on 20 Oct 2027, after its 1 Oct end: active until then, terminated after.
        jdbc.update("update leases set status = 'TERMINATED', terminated_on = '2027-10-20' where id = ?", active);
        assertThat(leases(on("2027-10-10", State.ACTIVE))).containsExactly(active);
        assertThat(leases(on("2027-10-10", State.EXPIRED))).isEmpty();
        assertThat(leases(on("2027-10-20", State.ACTIVE))).containsExactly(active);
        assertThat(leases(on("2027-10-21", State.TERMINATED))).containsExactlyInAnyOrder(active, terminated);
        assertThat(leases(on("2027-10-21", State.ACTIVE))).isEmpty();

        // On hold: still running a month after its end, never expired.
        jdbc.update("update leases set status = 'ON_HOLD', terminated_on = null where id = ?", active);
        assertThat(leases(on("2027-11-01", State.ACTIVE))).containsExactly(active);
        assertThat(leases(on("2027-11-01", State.EXPIRED))).isEmpty();
        assertThat(leases(on("2027-11-01", State.RENEWED))).isEmpty();

        // Terminated with no date: no state on any day, still listed without the filter.
        jdbc.update("update leases set status = 'TERMINATED', terminated_on = null where id = ?", terminated);
        assertThat(leases(on("2027-02-01", State.ACTIVE))).containsExactly(active);
        for (State st : State.values()) {
            assertThat(leases(on("2027-11-01", st))).as("%s", st).doesNotContain(terminated);
        }
        assertThat(leases(new Filter(null, null, "en"))).contains(terminated);
    }

    private static Filter on(String day, State state) {
        return new Filter(null, null, LocalDate.parse(day), state, "en");
    }

    /** The contracts a filter lists, by their drill-down ids. */
    private List<UUID> leases(Filter f) {
        return json(service.leaseDump(f, "it")).items().stream().filter(i -> i.type().equals("row"))
                .map(i -> UUID.fromString(i.refs().get("leaseId"))).toList();
    }

    private LeaseTestFixtures fixtures() {
        return new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo,
                propertyService, accountService, propertyAccountService, chargeTypeService);
    }

    private ReportGridDTO json(ReportSheet s) {
        return s.json(labels, 0, 10_000);
    }

    /** The row of one lease, found by its drill-down id. */
    private static Map<String, String> row(List<Map<String, String>> rows, UUID lease, ReportGridDTO g) {
        List<ReportGridDTO.Item> items = g.items().stream().filter(i -> i.type().equals("row")).toList();
        for (int i = 0; i < items.size(); i++) {
            if (lease.toString().equals(items.get(i).refs().get("leaseId"))) {
                return rows.get(i);
            }
        }
        throw new AssertionError("no row for lease " + lease);
    }

    static List<Map<String, String>> rows(ReportGridDTO g) {
        return g.items().stream().filter(i -> i.type().equals("row")).map(ReportGridDTO.Item::cells).toList();
    }

    static Map<String, String> total(ReportGridDTO g) {
        ReportGridDTO.Item last = g.items().get(g.items().size() - 1);
        assertThat(last.type()).isEqualTo("total");
        return last.cells();
    }

    static List<String> texts(ReportGridDTO g) {
        List<String> out = new java.util.ArrayList<>();
        for (ReportGridDTO.Item i : g.items()) {
            if (i.label() != null) out.add(i.label());
            out.addAll(i.cells().values());
        }
        return out;
    }
}
