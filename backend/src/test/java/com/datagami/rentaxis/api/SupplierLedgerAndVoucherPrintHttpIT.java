package com.datagami.rentaxis.api;

import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.VendorService;
import com.datagami.rentaxis.core.service.ledger.TenantFiscalSettingsService;
import com.datagami.rentaxis.core.service.voucher.VoucherAllocationService.AllocationInput;
import com.datagami.rentaxis.core.service.voucher.VoucherService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Account;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.User;
import com.datagami.rentaxis.domain.entity.Vendor;
import com.datagami.rentaxis.domain.entity.Voucher;
import com.datagami.rentaxis.domain.entity.enums.UserRole;
import com.datagami.rentaxis.domain.entity.enums.VoucherPaymentMethod;
import com.datagami.rentaxis.domain.entity.enums.VoucherType;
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
import org.springframework.http.ResponseEntity;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.HttpMethod.GET;

/**
 * The Supplier Ledger and the payment voucher print over HTTP: finance roles only, and a supplier or voucher of
 * another organisation is a 404 even when its id is known — never another organisation's figures.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SupplierLedgerAndVoucherPrintHttpIT extends AbstractPostgresIT {

    private static final String Q = "&from=2026-08-01&to=2026-08-31";

    @LocalServerPort int port;

    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired AccountService accounts;
    @Autowired PropertyAccountService propertyAccounts;
    @Autowired PropertyService properties;
    @Autowired VendorService vendorService;
    @Autowired VoucherService vouchers;
    @Autowired TenantFiscalSettingsService fiscal;

    private CrossTenantHttp http;
    private User accountant;
    private User manager;
    private User otherAccountant;
    private Vendor vendor;
    private Voucher invoice;
    private Voucher payment;

    @BeforeEach
    void setUp() {
        http = new CrossTenantHttp(port, orgRepo, userRepo, accounts, propertyAccounts, properties);
        UUID tenant = http.tenant("SL-A-");
        Property tower = http.property("Harbour Tower");
        Account repairs = accounts.createLeaf("Repairs", accounts.getAccountByCode("D-01"), tower.getId());
        Account bank = accounts.createLeaf("Bank - Current", accounts.getAccountByCode("A-02-02"), null);
        fiscal.setBooksStartDate(LocalDate.of(2026, 8, 1));
        Vendor v = new Vendor();
        v.setNameEn("Coastline Maintenance LLC");
        v.setPaymentTermsDays(30);
        vendor = vendorService.createVendor(v);
        invoice = vouchers.post(vouchers.createDraft(new VoucherService.VoucherInput(VoucherType.PISR,
                LocalDate.of(2026, 8, 5), vendor.getId(), "INV-1001", "Repairs", null, null, null, null, null,
                List.of(new VoucherService.VoucherLineInput(repairs.getId(), "Repairs", new BigDecimal("900.00"),
                        BigDecimal.ZERO, tower.getId(), null)))).getId());
        payment = vouchers.post(vouchers.createDraft(new VoucherService.VoucherInput(VoucherType.BPV,
                LocalDate.of(2026, 8, 20), vendor.getId(), null, "Payment", null, null, bank.getId(), null, null,
                List.of(new VoucherService.VoucherLineInput(vendor.getPayableAccount().getId(), "Settlement",
                        new BigDecimal("900.00"), BigDecimal.ZERO, null, null)),
                null, null, VoucherPaymentMethod.TRANSFER, "TRF-77")).getId(),
                List.of(new AllocationInput(invoice.getId(), null, new BigDecimal("900.00"))));
        accountant = http.user(tenant, UserRole.ACCOUNTANT);
        manager = http.user(tenant, UserRole.PROPERTY_MANAGER);
        otherAccountant = http.user(http.tenant("SL-B-"), UserRole.ACCOUNTANT);
        TenantContextHolder.clear();
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    @Test
    void theOwnOrganisationReadsTheSupplierLedgerAndItsFiles() {
        String path = "/api/v1/finance/reports/supplier-ledger?vendorId=" + vendor.getId() + Q;
        assertThat(http.status(accountant, GET, path)).isEqualTo(200);
        for (String f : List.of("xlsx", "pdf", "csv")) {
            assertThat(http.status(accountant, GET, "/api/v1/finance/reports/supplier-ledger." + f + "?vendorId="
                    + vendor.getId() + Q + "&lang=ar")).as(f).isEqualTo(200);
        }
        assertThat(http.status(manager, GET, path)).isEqualTo(403);
    }

    @Test
    void anotherOrganisationsSupplierIsNotFound() {
        assertThat(http.status(otherAccountant, GET,
                "/api/v1/finance/reports/supplier-ledger?vendorId=" + vendor.getId() + Q)).isEqualTo(404);
        assertThat(http.status(otherAccountant, GET,
                "/api/v1/finance/reports/supplier-ledger.pdf?vendorId=" + vendor.getId() + Q)).isEqualTo(404);
    }

    @Test
    void thePaymentVoucherPrintsForItsOwnOrganisationOnly() {
        ResponseEntity<byte[]> r = http.request(accountant, GET, "/api/v1/finance/vouchers/" + payment.getId() + "/pdf?lang=ar")
                .retrieve().onStatus(s -> true, (req, res) -> { }).toEntity(byte[].class);
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        assertThat(r.getHeaders().getContentType().toString()).isEqualTo("application/pdf");
        assertThat(r.getHeaders().getFirst("Content-Disposition")).contains("payment-voucher-").contains("-ar.pdf");
        assertThat(new String(r.getBody(), 0, 5)).isEqualTo("%PDF-");

        assertThat(http.status(otherAccountant, GET, "/api/v1/finance/vouchers/" + payment.getId() + "/pdf"))
                .isEqualTo(404);
        assertThat(http.status(manager, GET, "/api/v1/finance/vouchers/" + payment.getId() + "/pdf")).isEqualTo(403);
        // Payment vouchers only.
        assertThat(http.status(accountant, GET, "/api/v1/finance/vouchers/" + invoice.getId() + "/pdf")).isEqualTo(400);
    }
}
