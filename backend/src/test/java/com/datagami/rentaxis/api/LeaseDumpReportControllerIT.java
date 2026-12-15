package com.datagami.rentaxis.api;

import com.datagami.rentaxis.api.dto.report.ReportGridDTO;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.User;
import com.datagami.rentaxis.domain.entity.UserPropertyAssignment;
import com.datagami.rentaxis.domain.entity.enums.UserRole;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import com.datagami.rentaxis.domain.repository.UserPropertyAssignmentRepository;
import com.datagami.rentaxis.domain.repository.UserRepository;
import com.datagami.rentaxis.testsupport.XlsxText;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.datagami.rentaxis.testsupport.CrossTenantHttp;
import com.datagami.rentaxis.testsupport.LeaseTestFixtures;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.ResponseEntity;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static com.datagami.rentaxis.domain.entity.enums.UserRole.ACCOUNTANT;
import static com.datagami.rentaxis.domain.entity.enums.UserRole.PROPERTY_MANAGER;
import static com.datagami.rentaxis.domain.entity.enums.UserRole.RENTER;
import static com.datagami.rentaxis.domain.entity.enums.UserRole.SECURITY_GUARD;
import static com.datagami.rentaxis.domain.entity.enums.UserRole.SUPER_ADMIN;
import static com.datagami.rentaxis.domain.entity.enums.UserRole.TENANT_ADMIN;
import static com.datagami.rentaxis.domain.entity.enums.UserRole.TENANT_USER;
import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.HttpMethod.GET;

/**
 * The Lease Dump over HTTP: who may call it (the lease readers; a property manager only for their own buildings),
 * the file headers, the workbook and CSV in English and Arabic, and another organisation's building as a 404.
 * Synthetic data only.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class LeaseDumpReportControllerIT extends AbstractPostgresIT {

    private static final String BASE = "/api/v1/finance/reports/lease-dump";
    private static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

    @LocalServerPort int port;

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
    @Autowired LeasePostingService leasePosting;
    @Autowired UserPropertyAssignmentRepository assignmentRepo;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

    private CrossTenantHttp http;
    private UUID tenant;
    private User accountant;
    private User manager;
    private Property marina;
    private Property palm;
    private UUID otherOrgProperty;
    private UUID marinaLease;
    private UUID palmLease;

    @BeforeEach
    void setUp() {
        LeaseTestFixtures fx = new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo, propertyService,
                accountService, propertyAccountService, chargeTypeService)
                .bootstrap()
                .withLeaseServices(leaseService, chequeGeneration, leasePosting);
        tenant = fx.tenantId();
        marina = fx.property();
        marinaLease = fx.postedLease(LocalDate.of(2026, 9, 16), LocalDate.of(2026, 10, 2), LocalDate.of(2027, 10, 1),
                List.of(line("RENT", "12000")), 4, null).lease().getId();
        palm = fx.createProperty("PALM");
        palmLease = fx.draftLease(fx.createUnit(palm, "901"), fx.createRenter("Palm Tenant"), LocalDate.of(2026, 9, 16),
                LocalDate.of(2026, 10, 2), LocalDate.of(2027, 10, 1), List.of(line("RENT", "7000")));

        http = new CrossTenantHttp(port, orgRepo, userRepo, accountService, propertyAccountService, propertyService);
        accountant = http.user(tenant, ACCOUNTANT);
        manager = http.user(tenant, PROPERTY_MANAGER);
        UserPropertyAssignment a = new UserPropertyAssignment();
        a.setUserId(manager.getId());
        a.setPropertyId(marina.getId());
        assignmentRepo.save(a);

        http.tenant("LD-Other-");
        otherOrgProperty = http.property("Other Tower").getId();
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    @Test
    void theLeaseReadersReachEveryHandlerAndNobodyElseDoes() {
        for (UserRole ok : List.of(SUPER_ADMIN, TENANT_ADMIN, ACCOUNTANT, PROPERTY_MANAGER)) {
            User caller = http.user(tenant, ok);
            for (String p : List.of("", ".xlsx", ".csv")) {
                assertThat(http.status(caller, GET, BASE + p)).as(ok + p).isEqualTo(200);
            }
        }
        for (UserRole no : List.of(TENANT_USER, RENTER, SECURITY_GUARD)) {
            User caller = http.user(tenant, no);
            for (String p : List.of("", ".xlsx", ".csv")) {
                assertThat(http.status(caller, GET, BASE + p)).as(no + p).isEqualTo(403);
            }
        }
        // A PDF is not offered.
        assertThat(http.status(accountant, GET, BASE + ".pdf")).isIn(404, 405);
    }

    @Test
    void financeRolesSeeEveryBuildingAndAManagerOnlyTheirOwn() {
        assertThat(tenants(json(accountant, ""))).containsExactlyInAnyOrder("Test Renter", "Palm Tenant");
        ReportGridDTO mine = json(manager, "");
        assertThat(mine.page().totalRows()).isEqualTo(1);
        assertThat(tenants(mine)).doesNotContain("Palm Tenant");
        assertThat(texts(mine)).noneMatch(s -> s.contains(palm.getNameEn()));
        // A manager's files are narrowed the same way.
        assertThat(new String(file(manager, ".csv").getBody(), StandardCharsets.UTF_8)).doesNotContain("Palm Tenant");
        assertThat(rowsOf(file(manager, ".xlsx"))).isEqualTo(1);
        assertThat(rowsOf(file(accountant, ".xlsx"))).isEqualTo(2);
        // Naming a building that is not theirs is a 404, not a quiet narrowing.
        assertThat(http.status(manager, GET, BASE + "?propertyId=" + palm.getId())).isEqualTo(404);
        assertThat(http.status(manager, GET, BASE + ".csv?propertyId=" + palm.getId())).isEqualTo(404);
        assertThat(http.status(manager, GET, BASE + "?propertyId=" + marina.getId())).isEqualTo(200);
    }

    /** A contract that follows one in a building the manager does not manage never prints that contract's number. */
    @Test
    void aManagerNeverSeesThePredecessorNumberOfAnotherBuilding() {
        jdbc.update("update leases set contract_number = 4242 where id = ?", palmLease);
        jdbc.update("update leases set transferred_from_lease_id = ? where id = ?", palmLease, marinaLease);
        ReportGridDTO viaAccountant = json(accountant, "");
        assertThat(previous(viaAccountant, "Test Renter")).endsWith("/4242");
        ReportGridDTO viaManager = json(manager, "");
        assertThat(previous(viaManager, "Test Renter")).isNull();
        assertThat(texts(viaManager)).noneMatch(s -> s.contains("/4242"));
    }

    @Test
    void aManagerAssignedToNothingGetsAnEmptyReport() {
        User idle = http.user(tenant, PROPERTY_MANAGER);
        assertThat(json(idle, "").page().totalRows()).isZero();
        assertThat(rowsOf(file(idle, ".xlsx"))).isZero();
    }

    @Test
    void anotherOrganisationsBuildingIsNotFoundAndItsNameNeverPrinted() {
        assertThat(http.status(accountant, GET, BASE + "?propertyId=" + otherOrgProperty)).isEqualTo(404);
        assertThat(http.status(accountant, GET, BASE + ".xlsx?propertyId=" + otherOrgProperty)).isEqualTo(404);
    }

    @Test
    void anUnknownStatusIsABadRequestAndAKnownOneNarrows() {
        assertThat(http.status(accountant, GET, BASE + "?status=NOPE")).isEqualTo(400);
        assertThat(json(accountant, "?status=ACTIVE").page().totalRows()).isEqualTo(1);
        assertThat(json(accountant, "?status=DRAFT&status=ACTIVE").page().totalRows()).isEqualTo(2);
        assertThat(json(accountant, "?status=TERMINATED").page().totalRows()).isZero();
    }

    /** The 14 Dec 2026 filters: the as-of day and where each contract stood on it; the defaults change nothing. */
    @Test
    void theAsOfDayAndTheStateNarrowAndAnUnknownStateIsABadRequest() {
        assertThat(http.status(accountant, GET, BASE + "?state=NOPE")).isEqualTo(400);
        assertThat(http.status(accountant, GET, BASE + "?asOf=not-a-day")).isEqualTo(400);
        assertThat(json(accountant, "").page().totalRows()).isEqualTo(2);
        assertThat(json(accountant, "?asOf=2026-09-01").page().totalRows()).isZero();
        assertThat(tenants(json(accountant, "?asOf=2026-12-01&state=ACTIVE"))).containsExactly("Test Renter");
        assertThat(tenants(json(accountant, "?asOf=2027-12-01&state=EXPIRED"))).containsExactly("Test Renter");
        assertThat(json(accountant, "?asOf=2027-12-01&state=RENEWED").page().totalRows()).isZero();
        ResponseEntity<byte[]> x = file(accountant, ".xlsx?asOf=2026-12-01&state=ACTIVE");
        assertThat(x.getStatusCode().value()).isEqualTo(200);
        assertThat(x.getHeaders().getFirst("Content-Disposition")).contains("lease-dump-2026-12-01.xlsx");
        assertThat(rowsOf(x)).isEqualTo(1);
        assertThat(XlsxText.of(x.getBody())).contains("Status on the day", "Active").doesNotContain("Palm Tenant");
    }

    @Test
    void filesCarryTheirTypeAndNameAndTheWorkbookIsInBothLanguages() {
        ResponseEntity<byte[]> x = file(accountant, ".xlsx");
        assertThat(x.getHeaders().getContentType().toString()).isEqualTo(XLSX);
        assertThat(x.getHeaders().getFirst("Content-Disposition")).startsWith("attachment")
                .contains("filename*=UTF-8''lease-dump-");
        ResponseEntity<byte[]> csv = file(accountant, ".csv");
        assertThat(csv.getHeaders().getContentType().toString()).startsWith("text/csv");
        assertThat(new String(csv.getBody(), StandardCharsets.UTF_8)).contains("Contract No.", "Palm Tenant");

        ResponseEntity<byte[]> ar = file(accountant, ".xlsx?lang=ar");
        assertThat(ar.getHeaders().getFirst("Content-Disposition")).contains("-ar.xlsx");
        XSSFSheet sheet = sheet(ar);
        assertThat(sheet.isRightToLeft()).isTrue();
        assertThat(new String(file(accountant, ".csv?lang=ar").getBody(), StandardCharsets.UTF_8))
                .contains("رقم العقد", "مسودة");
        // Hidden columns are left out of the file.
        assertThat(new String(file(accountant, ".csv?hide=ejari&hide=parking&hide=tenantPhone").getBody(),
                StandardCharsets.UTF_8)).doesNotContain("Parking bays", "Ejari / DLD ref.", "Tenant phone");
    }

    // ------------------------------------------------------------------

    private ReportGridDTO json(User caller, String query) {
        ResponseEntity<ReportGridDTO> r = http.request(caller, GET, BASE + query).retrieve()
                .toEntity(ReportGridDTO.class);
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        return r.getBody();
    }

    private ResponseEntity<byte[]> file(User caller, String suffix) {
        return http.request(caller, GET, BASE + suffix).retrieve().onStatus(s -> true, (req, res) -> { })
                .toEntity(byte[].class);
    }

    private static String previous(ReportGridDTO g, String tenant) {
        for (ReportGridDTO.Item i : g.items()) {
            if (i.type().equals("row") && tenant.equals(i.cells().get("tenant"))) return i.cells().get("renewalOf");
        }
        throw new AssertionError("no row for " + tenant);
    }

    private static List<String> tenants(ReportGridDTO g) {
        return g.items().stream().filter(i -> i.type().equals("row")).map(i -> i.cells().get("tenant")).toList();
    }

    private static List<String> texts(ReportGridDTO g) {
        List<String> out = new java.util.ArrayList<>();
        for (ReportGridDTO.Item i : g.items()) {
            if (i.label() != null) out.add(i.label());
            out.addAll(i.cells().values());
        }
        return out;
    }

    private static XSSFSheet sheet(ResponseEntity<byte[]> r) {
        try {
            return new XSSFWorkbook(new ByteArrayInputStream(r.getBody())).getSheetAt(0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The contract rows of a workbook: rows whose Status cell holds a contract status label. */
    private static int rowsOf(ResponseEntity<byte[]> r) {
        XSSFSheet s = sheet(r);
        int header = -1;
        for (int i = 0; i <= s.getLastRowNum() && header < 0; i++) {
            if (s.getRow(i) != null && s.getRow(i).getCell(0) != null
                    && "Contract No.".equals(s.getRow(i).getCell(0).getStringCellValue())) header = i;
        }
        int n = 0;
        for (int i = header + 1; i <= s.getLastRowNum(); i++) {
            var row = s.getRow(i);
            if (row != null && row.getCell(4) != null && List.of("Draft", "Active").contains(row.getCell(4).toString())) n++;
        }
        return n;
    }
}
