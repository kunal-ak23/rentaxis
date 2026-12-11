package com.datagami.rentaxis.api;

import com.datagami.rentaxis.api.dto.report.ReportGridDTO;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.service.recognition.RecognitionService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.User;
import com.datagami.rentaxis.domain.entity.enums.UserRole;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import com.datagami.rentaxis.domain.repository.UserRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.datagami.rentaxis.testsupport.CrossTenantHttp;
import com.datagami.rentaxis.testsupport.LeaseTestFixtures;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.xssf.usermodel.XSSFRow;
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
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
import static org.springframework.http.HttpHeaders.CONTENT_DISPOSITION;
import static org.springframework.http.HttpMethod.GET;

/**
 * The Revenue recognition reconciliation over HTTP: the finance roles reach every handler and nobody else does
 * (a property manager is refused, as on the AR reports of #508), the tie-out answers in JSON, the workbook carries
 * the columns, the contract's figures and the tie-out lines, and another organisation's building is a 404.
 *
 * <p>One contract of 36,500 for 2026 (100 a day), recognised to 30 Apr. Synthetic data only.</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class RevenueRecognitionReportControllerIT extends AbstractPostgresIT {

    private static final String BASE = "/api/v1/finance/reports/revenue-recognition";
    private static final String Q = "?from=2026-04-01&to=2026-04-30";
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
    @Autowired RecognitionService recognition;

    private CrossTenantHttp http;
    private UUID tenant;
    private User accountant;
    private UUID leaseId;
    private UUID otherOrgProperty;

    @BeforeEach
    void setUp() {
        LeaseTestFixtures fixtures = new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo, propertyService,
                accountService, propertyAccountService, chargeTypeService)
                .bootstrap()
                .withLeaseServices(leaseService, chequeGeneration, leasePosting);
        tenant = fixtures.tenantId();
        leaseId = fixtures.postedLease(LocalDate.of(2025, 12, 20), LocalDate.of(2026, 1, 1), LocalDate.of(2026, 12, 31),
                List.of(line("RENT", "36500")), 4, null).lease().getId();
        recognition.runTo(LocalDate.of(2026, 4, 30), false);

        http = new CrossTenantHttp(port, orgRepo, userRepo, accountService, propertyAccountService, propertyService);
        accountant = http.user(tenant, ACCOUNTANT);
        http.tenant("RR-Other-");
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
    void financeRolesOnlyEveryHandler() {
        List<String> paths = List.of(Q, "/tie-out" + Q, ".xlsx" + Q, ".csv" + Q, ".pdf" + Q,
                Q + "&groupBy=building", ".xlsx" + Q + "&groupBy=building");
        for (UserRole ok : List.of(SUPER_ADMIN, TENANT_ADMIN, ACCOUNTANT)) {
            User caller = http.user(tenant, ok);
            for (String p : paths) {
                assertThat(http.status(caller, GET, BASE + p)).as(ok + p).isEqualTo(200);
            }
        }
        for (UserRole no : List.of(PROPERTY_MANAGER, TENANT_USER, RENTER, SECURITY_GUARD)) {
            User caller = http.user(tenant, no);
            for (String p : paths) {
                assertThat(http.status(caller, GET, BASE + p)).as(no + p).isEqualTo(403);
            }
        }
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void theTieOutAnswersInJson() {
        ResponseEntity<Map> r = http.call(accountant, GET, BASE + "/tie-out" + Q, null);
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        Map<String, Object> body = r.getBody();
        assertThat(body).containsEntry("incomeTies", true).containsEntry("deferredTies", true)
                .containsEntry("applicable", true).containsEntry("contracts", 1).containsEntry("flagged", 0)
                .containsEntry("expectedThrough", "2026-04-30");
        assertThat(((Number) body.get("recognisedInPeriod")).doubleValue()).isEqualTo(3000.0);
        assertThat(((Number) body.get("glIncomeInPeriod")).doubleValue()).isEqualTo(3000.0);
        assertThat(((Number) body.get("deferredAtEnd")).doubleValue()).isEqualTo(24500.0);
        assertThat(((Number) body.get("glDeferredAtEnd")).doubleValue()).isEqualTo(24500.0);
        assertThat(((Number) body.get("otherIncomeInPeriod")).doubleValue()).isEqualTo(0.0);
        assertThat(((Number) body.get("incomeInPeriod")).doubleValue()).isEqualTo(3000.0);
        List<Map> buildings = (List<Map>) body.get("buildings");
        assertThat(buildings).hasSize(1);
        assertThat(buildings.get(0)).containsEntry("incomeTies", true).containsEntry("deferredTies", true)
                .containsEntry("contracts", 1);
        assertThat(((Number) buildings.get(0).get("glDeferredAtEnd")).doubleValue()).isEqualTo(24500.0);
    }

    @Test
    void anUnknownGroupingIsRefused() {
        assertThat(http.status(accountant, GET, BASE + Q + "&groupBy=company")).isEqualTo(400);
    }

    @Test
    void theScreenPageCarriesTheContract() {
        ResponseEntity<ReportGridDTO> r = http.request(accountant, GET, BASE + Q).retrieve().toEntity(ReportGridDTO.class);
        ReportGridDTO g = r.getBody();
        assertThat(g.meta().reportKey()).isEqualTo("revenue-recognition");
        assertThat(g.meta().title()).isEqualTo("Revenue recognition reconciliation");
        ReportGridDTO.Item row = g.items().stream().filter(i -> i.type().equals("row")).findFirst().orElseThrow();
        assertThat(row.refs()).containsEntry("leaseId", leaseId.toString());
        assertThat(row.cells()).containsEntry("recognisedBefore", "9000.00").containsEntry("recognisedInPeriod", "3000.00")
                .containsEntry("deferred", "24500.00").containsEntry("expected", "12000.00").containsEntry("check", "OK")
                .containsEntry("termDays", "365").containsEntry("periodDays", "30").containsEntry("rraDays", "245");
    }

    @Test
    void theWorkbookCarriesTheFiguresAndTheTieOut() {
        ResponseEntity<byte[]> x = file(".xlsx" + Q);
        assertThat(x.getStatusCode().value()).isEqualTo(200);
        assertThat(x.getHeaders().getContentType().toString()).isEqualTo(XLSX);
        assertThat(x.getHeaders().getFirst(CONTENT_DISPOSITION))
                .contains("filename*=UTF-8''revenue-recognition-2026-04-01-2026-04-30.xlsx");
        XSSFSheet s = sheet(x.getBody());
        String title = s.getRow(0).getCell(0).getStringCellValue();
        assertThat(title).contains("Revenue recognition reconciliation", "Ties to GL: yes (GL 3,000.00)",
                "Ties to GL: yes (GL 24,500.00)");
        List<String> headers = texts(s.getRow(1));
        assertThat(headers).containsSubsequence("Contract", "Tenant", "Contract type", "Unit type", "Unit", "Building",
                "Term start", "Term end", "Contract rent", "Total days", "Recognised before period",
                "Revenue days (in period)", "Recognised in period", "Other income in period", "Recognised to period end",
                "RRA days (after period end)", "RRA (rent received in advance)", "Expected recognised to date",
                "Difference", "Recognition check", "Status");
        assertThat(headers).doesNotContain("Deferred at period end");
        XSSFRow data = s.getRow(2);
        assertThat(data.getCell(headers.indexOf("Recognised in period")).getNumericCellValue()).isEqualTo(3000.0);
        assertThat(data.getCell(headers.indexOf("RRA (rent received in advance)")).getNumericCellValue())
                .isEqualTo(24500.0);
        assertThat(data.getCell(headers.indexOf("Total days")).getNumericCellValue()).isEqualTo(365.0);
        assertThat(data.getCell(headers.indexOf("RRA days (after period end)")).getNumericCellValue()).isEqualTo(245.0);
        assertThat(data.getCell(headers.indexOf("Recognition check")).getStringCellValue()).isEqualTo("OK");

        XSSFSheet ar = sheet(file(".xlsx" + Q + "&lang=ar").getBody());
        assertThat(ar.isRightToLeft()).isTrue();
        assertThat(texts(ar.getRow(1))).contains("المُثبت في الفترة", "الإيجار المقبوض مقدمًا (RRA)");
    }

    @Test
    void anotherOrganisationsBuildingIsNotFound() {
        assertThat(http.status(accountant, GET, BASE + Q + "&propertyId=" + otherOrgProperty)).isEqualTo(404);
        assertThat(http.status(accountant, GET, BASE + "/tie-out" + Q + "&propertyId=" + otherOrgProperty)).isEqualTo(404);
        assertThat(http.status(accountant, GET, BASE + ".xlsx" + Q + "&propertyId=" + otherOrgProperty)).isEqualTo(404);
    }

    // ------------------------------------------------------------------

    private ResponseEntity<byte[]> file(String path) {
        return http.request(accountant, GET, BASE + path).retrieve().onStatus(s -> true, (req, res) -> { })
                .toEntity(byte[].class);
    }

    private static XSSFSheet sheet(byte[] bytes) {
        try {
            return new XSSFWorkbook(new ByteArrayInputStream(bytes)).getSheetAt(0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static List<String> texts(XSSFRow row) {
        List<String> out = new ArrayList<>();
        for (Cell c : row) {
            out.add(c.getStringCellValue());
        }
        return out;
    }
}
