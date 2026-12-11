package com.datagami.rentaxis.api;

import com.datagami.rentaxis.api.dto.cheque.ChequeActionRequest;
import com.datagami.rentaxis.api.dto.cheque.ChequeDTO;
import com.datagami.rentaxis.api.dto.report.ReportGridDTO;
import com.datagami.rentaxis.core.service.cheque.ChequeService;
import com.datagami.rentaxis.domain.entity.enums.ChequeFailureReason;
import com.datagami.rentaxis.testsupport.LaterBusinessDayConfig;
import org.springframework.context.annotation.Import;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.ResponseEntity;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;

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
 * The AR Ageing's basis / buckets / rows options and the Tenant Outstanding's debit and credit over HTTP: finance
 * roles only (as #508), the client's year-end ageing by default, #508's report on request, a bad option a 400.
 * Synthetic data only.
 */
@Import(LaterBusinessDayConfig.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ReceivablesAgeingControllerIT extends AbstractPostgresIT {

    private static final String BASE = "/api/v1/finance/reports";
    private static final String AS_OF = "asOf=2027-01-15";
    private static final String DUE = "basis=DUE&buckets=STANDARD&view=CONTRACT";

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
    @Autowired ChequeService cheques;

    private CrossTenantHttp http;
    private java.util.UUID tenant;
    private User accountant;

    @BeforeEach
    void setUp() {
        LeaseTestFixtures fx = new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo, propertyService,
                accountService, propertyAccountService, chargeTypeService)
                .bootstrap()
                .withLeaseServices(leaseService, chequeGeneration, leasePosting);
        tenant = fx.tenantId();
        // A contract of 9,000 in one cheque, returned on its date (2 Oct 2026) and never replaced.
        ChequeDTO c = fx.postedLease(LocalDate.of(2026, 9, 16), LocalDate.of(2026, 10, 2), LocalDate.of(2027, 10, 1),
                List.of(line("RENT", "9000")), 1, null).cheques().get(0);
        cheques.deposit(c.id(), ChequeActionRequest.on(c.chequeDate()));
        cheques.bounce(c.id(), new ChequeActionRequest(c.chequeDate(), null, ChequeFailureReason.BOUNCE, null));
        http = new CrossTenantHttp(port, orgRepo, userRepo, accountService, propertyAccountService, propertyService);
        accountant = http.user(tenant, ACCOUNTANT);
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    @Test
    void financeRolesOnlyEveryOptionAndFile() {
        List<String> paths = List.of("/ar-ageing?" + AS_OF, "/ar-ageing?" + AS_OF + "&" + DUE,
                "/ar-ageing.xlsx?" + AS_OF, "/ar-ageing.pdf?" + AS_OF + "&basis=INVOICE&buckets=MONTHLY&view=CONTRACT",
                "/ar-ageing.csv?" + AS_OF + "&" + DUE, "/tenant-outstanding?" + AS_OF, "/tenant-outstanding.csv?" + AS_OF);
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
    void theDefaultIsTheClientsYearEndAgeingAndDueDateIsOnRequest() {
        ReportGridDTO byDefault = json("/ar-ageing?" + AS_OF);
        assertThat(byDefault.columns()).extracting(ReportGridDTO.Column::key).startsWith("tenant", "m0to30", "m31to60")
                .contains("m360plus").doesNotContain("contract", "current");
        assertThat(byDefault.items()).noneMatch(i -> "band".equals(i.type()));
        assertThat(String.join("\n", byDefault.meta().lines()))
                .contains("Invoice date", "30-day buckets to 1 year", "By tenant");
        // The returned cheque raised the debt again on 2 Oct 2026: 105 days on 15 Jan 2027.
        assertThat(last(byDefault)).containsEntry("m91to120", "9000.00").containsEntry("total", "9000.00");

        ReportGridDTO byDue = json("/ar-ageing?" + AS_OF + "&" + DUE);
        assertThat(byDue.columns()).extracting(ReportGridDTO.Column::key).startsWith("contract", "unit", "current");
        assertThat(byDue.items()).anyMatch(i -> "band".equals(i.type()));
        assertThat(last(byDue)).containsEntry("d90plus", "9000.00").containsEntry("total", "9000.00");

        ReportGridDTO outstanding = json("/tenant-outstanding?" + AS_OF);
        assertThat(last(outstanding)).containsEntry("totalDebit", "9000.00").containsEntry("totalCredit", "0.00")
                .containsEntry("ledgerBalance", "9000.00");

        String csv = new String(file("/ar-ageing.csv?" + AS_OF + "&lang=ar").getBody(), StandardCharsets.UTF_8);
        assertThat(csv).contains("0-30 يومًا", "أكثر من 360 يومًا");
    }

    @Test
    void anUnknownOptionIsABadRequest() {
        assertThat(http.status(accountant, GET, BASE + "/ar-ageing?" + AS_OF + "&basis=WEEKLY")).isEqualTo(400);
        assertThat(http.status(accountant, GET, BASE + "/ar-ageing.xlsx?" + AS_OF + "&buckets=DAILY")).isEqualTo(400);
        assertThat(http.status(accountant, GET, BASE + "/ar-ageing?" + AS_OF + "&view=UNIT")).isEqualTo(400);
    }

    // ------------------------------------------------------------------

    private static java.util.Map<String, String> last(ReportGridDTO g) {
        ReportGridDTO.Item t = g.items().get(g.items().size() - 1);
        assertThat(t.type()).isEqualTo("total");
        return t.cells();
    }

    private ReportGridDTO json(String path) {
        ResponseEntity<ReportGridDTO> r = http.request(accountant, GET, BASE + path).retrieve()
                .toEntity(ReportGridDTO.class);
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        return r.getBody();
    }

    private ResponseEntity<byte[]> file(String path) {
        ResponseEntity<byte[]> r = http.request(accountant, GET, BASE + path).retrieve()
                .onStatus(s -> true, (req, res) -> { }).toEntity(byte[].class);
        assertThat(r.getStatusCode().value()).as(path).isEqualTo(200);
        return r;
    }
}
