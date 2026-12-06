package com.datagami.rentaxis.api;

import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.enums.UserRole;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.UserRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.datagami.rentaxis.testsupport.CrossTenantHttp;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpMethod;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code POST /api/v1/finance/credit-notes/lease/{id}} is the voucher roles' only
 * (SUPER_ADMIN, TENANT_ADMIN, ACCOUNTANT): every other role is refused at the door,
 * before the contract is even looked up.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class TenantCreditNoteHttpIT extends AbstractPostgresIT {

    @LocalServerPort int port;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired AccountService accountService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired PropertyService propertyService;

    private CrossTenantHttp http;
    private UUID tenantId;

    @BeforeEach
    void setUp() {
        http = new CrossTenantHttp(port, orgRepo, userRepo, accountService, propertyAccountService, propertyService);
        tenantId = http.tenant("SCN-");
        TenantContextHolder.clear();
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    private static Map<String, Object> body() {
        return Map.of("accountId", UUID.randomUUID().toString(), "amount", 100, "narration", "Probe");
    }

    @ParameterizedTest
    @EnumSource(value = UserRole.class, names = {"PROPERTY_MANAGER", "TENANT_USER", "RENTER"})
    void otherRolesAreRefused(UserRole role) {
        String path = "/api/v1/finance/credit-notes/lease/" + UUID.randomUUID();
        assertThat(http.call(http.user(tenantId, role), HttpMethod.POST, path, body()).getStatusCode().value())
                .isEqualTo(403);
    }

    @ParameterizedTest
    @EnumSource(value = UserRole.class, names = {"ACCOUNTANT", "TENANT_ADMIN"})
    void theVoucherRolesPassTheDoor(UserRole role) {
        // Past the role check: an unknown contract is a 404, not a 403.
        String path = "/api/v1/finance/credit-notes/lease/" + UUID.randomUUID();
        assertThat(http.call(http.user(tenantId, role), HttpMethod.POST, path, body()).getStatusCode().value())
                .isEqualTo(404);
    }
}
