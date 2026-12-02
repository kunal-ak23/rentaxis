package com.datagami.rentaxis.api;

import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.ContractAddendumService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.User;
import com.datagami.rentaxis.domain.entity.enums.UserRole;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.UserRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.datagami.rentaxis.testsupport.CrossTenantHttp;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Settings › Contract addendum over HTTP: an organisation edits and resets its own
 * addendum clauses and grace clause, never another organisation's; only a Company
 * Admin (or a system admin) reaches it; bad text is refused with a 400.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ContractAddendumSettingsIT extends AbstractPostgresIT {

    private static final String PATH = "/api/v1/settings/contract-addendum";

    @LocalServerPort int port;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired AccountService accountService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired PropertyService propertyService;

    private CrossTenantHttp http;
    private User adminA;
    private User adminB;
    private UUID tenantA;

    @BeforeEach
    void setUp() {
        http = new CrossTenantHttp(port, orgRepo, userRepo, accountService, propertyAccountService, propertyService);
        tenantA = http.tenant("Addendum-A-");
        adminA = http.admin(tenantA);
        UUID tenantB = http.tenant("Addendum-B-");
        adminB = http.admin(tenantB);
        TenantContextHolder.clear();
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    @Test
    @SuppressWarnings("unchecked")
    void anOrganisationThatNeverEditedSeesTheBuiltInText() {
        ResponseEntity<Map> res = http.call(adminA, HttpMethod.GET, PATH, null);
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        List<Map<String, String>> clauses = (List<Map<String, String>>) res.getBody().get("clauses");
        assertThat(clauses).hasSize(53);
        assertThat(clauses.get(0).get("en")).contains("VAT");
        assertThat(clauses.get(0).get("ar")).isNotBlank();
        assertThat(res.getBody().get("graceClauseEn")).isEqualTo(ContractAddendumService.DEFAULT_GRACE_CLAUSE_EN);
        assertThat(res.getBody().get("graceClauseAr")).isEqualTo(ContractAddendumService.DEFAULT_GRACE_CLAUSE_AR);
        assertThat(res.getBody().get("clausesCustomized")).isEqualTo(false);
        assertThat(res.getBody().get("graceClauseCustomized")).isEqualTo(false);
    }

    @Test
    @SuppressWarnings("unchecked")
    void editsStayInTheirOrganisationAndResetRestoresTheBuiltInText() {
        ResponseEntity<Map> saved = http.call(adminA, HttpMethod.PUT, PATH, body(
                List.of(Map.of("en", "  Only clause  ", "ar", "البند الوحيد")),
                "Grace {start} to {end}.", "سماح {start} إلى {end}."));
        assertThat(saved.getStatusCode().value()).isEqualTo(200);
        assertThat((List<Map<String, String>>) saved.getBody().get("clauses"))
                .containsExactly(Map.of("en", "Only clause", "ar", "البند الوحيد"));
        assertThat(saved.getBody().get("clausesCustomized")).isEqualTo(true);
        assertThat(saved.getBody().get("graceClauseCustomized")).isEqualTo(true);

        ResponseEntity<Map> a = http.call(adminA, HttpMethod.GET, PATH, null);
        assertThat((List<?>) a.getBody().get("clauses")).hasSize(1);
        assertThat(a.getBody().get("graceClauseEn")).isEqualTo("Grace {start} to {end}.");

        // The other organisation is untouched.
        ResponseEntity<Map> b = http.call(adminB, HttpMethod.GET, PATH, null);
        assertThat((List<?>) b.getBody().get("clauses")).hasSize(53);
        assertThat(b.getBody().get("clausesCustomized")).isEqualTo(false);

        // B's reset does not touch A's text.
        assertThat(http.call(adminB, HttpMethod.DELETE, PATH, null).getStatusCode().value()).isEqualTo(200);
        assertThat((List<?>) http.call(adminA, HttpMethod.GET, PATH, null).getBody().get("clauses")).hasSize(1);

        ResponseEntity<Map> reset = http.call(adminA, HttpMethod.DELETE, PATH, null);
        assertThat(reset.getStatusCode().value()).isEqualTo(200);
        assertThat((List<?>) reset.getBody().get("clauses")).hasSize(53);
        assertThat(reset.getBody().get("clausesCustomized")).isEqualTo(false);
        assertThat(reset.getBody().get("graceClauseEn")).isEqualTo(ContractAddendumService.DEFAULT_GRACE_CLAUSE_EN);
    }

    @Test
    void savingOnlyTheGraceClauseKeepsTheBuiltInClauses() {
        ResponseEntity<Map> saved = http.call(adminA, HttpMethod.PUT, PATH,
                body(null, "Free {start} - {end}.", null));
        assertThat(saved.getStatusCode().value()).isEqualTo(200);
        assertThat((List<?>) saved.getBody().get("clauses")).hasSize(53);
        assertThat(saved.getBody().get("clausesCustomized")).isEqualTo(false);
        assertThat(saved.getBody().get("graceClauseEn")).isEqualTo("Free {start} - {end}.");
        assertThat(saved.getBody().get("graceClauseAr")).isEqualTo(ContractAddendumService.DEFAULT_GRACE_CLAUSE_AR);
    }

    @Test
    void badTextIsRefused() {
        // A clause missing its Arabic.
        assertThat(http.call(adminA, HttpMethod.PUT, PATH,
                body(List.of(Map.of("en", "x", "ar", " ")), null, null)).getStatusCode().value()).isEqualTo(400);
        // Too long.
        assertThat(http.call(adminA, HttpMethod.PUT, PATH,
                body(List.of(Map.of("en", "x".repeat(ContractAddendumService.MAX_CLAUSE_LENGTH + 1), "ar", "y")),
                        null, null)).getStatusCode().value()).isEqualTo(400);
        // No clauses at all.
        assertThat(http.call(adminA, HttpMethod.PUT, PATH, body(List.of(), null, null))
                .getStatusCode().value()).isEqualTo(400);
        // A grace clause without its dates.
        assertThat(http.call(adminA, HttpMethod.PUT, PATH, body(null, "No dates here.", null))
                .getStatusCode().value()).isEqualTo(400);
        // Nothing was saved.
        assertThat(http.call(adminA, HttpMethod.GET, PATH, null).getBody().get("clausesCustomized")).isEqualTo(false);
    }

    @Test
    void onlyACompanyAdminReachesIt() {
        for (UserRole role : List.of(UserRole.PROPERTY_MANAGER, UserRole.ACCOUNTANT, UserRole.TENANT_USER,
                UserRole.RENTER)) {
            User u = http.user(tenantA, role);
            assertThat(http.status(u, HttpMethod.GET, PATH)).as(role + " GET").isEqualTo(403);
            assertThat(http.call(u, HttpMethod.PUT, PATH, body(null, "G {start} {end}", null))
                    .getStatusCode().value()).as(role + " PUT").isEqualTo(403);
            assertThat(http.status(u, HttpMethod.DELETE, PATH)).as(role + " DELETE").isEqualTo(403);
        }
        assertThat(http.call(adminA, HttpMethod.GET, PATH, null).getBody().get("clausesCustomized")).isEqualTo(false);
    }

    private static Map<String, Object> body(List<Map<String, String>> clauses, String graceEn, String graceAr) {
        Map<String, Object> b = new HashMap<>();
        b.put("clauses", clauses);
        b.put("graceClauseEn", graceEn);
        b.put("graceClauseAr", graceAr);
        return b;
    }
}
