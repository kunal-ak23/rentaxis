package com.datagami.rentaxis.api;

import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.VendorService;
import com.datagami.rentaxis.core.service.ledger.TenantFiscalSettingsService;
import com.datagami.rentaxis.core.service.voucher.VoucherService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.*;
import com.datagami.rentaxis.domain.entity.enums.*;
import com.datagami.rentaxis.domain.repository.*;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.net.URI;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Batch purchase invoice booking (16 Dec 2026 meeting) and the vendor default
 * expense account (changeset 229), over HTTP as the web screen calls them.
 *
 * <p>The clock is pinned on 2026-09-30 (TimelineClockConfig); the books start on
 * 2026-08-01.</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@org.springframework.context.annotation.Import(com.datagami.rentaxis.testsupport.TimelineClockConfig.class)
class PurchaseInvoiceBatchIT extends AbstractPostgresIT {

    static final String BATCH = "/api/v1/finance/vouchers/purchase-invoice-batch";

    @LocalServerPort int port;

    @Autowired ObjectMapper json;
    @Autowired AccountService accounts;
    @Autowired AccountRepository accountRepo;
    @Autowired VendorService vendorService;
    @Autowired VoucherService vouchers;
    @Autowired TenantFiscalSettingsService fiscal;
    @Autowired TenantDefaultAccountMappingRepository defaults;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired PropertyRepository propertyRepo;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;

    UUID tenantId;
    Property towerA, towerB;
    Account cleaningA, cleaningB, amc, bank;
    Vendor cleaner, lifts, noTrn;
    User accountant;

    // the other organisation
    UUID otherTenant;
    Vendor otherVendor;
    Account otherExpense;
    Property otherProperty;

    @BeforeEach
    void setUp() {
        otherTenant = newTenant("PIB-other-");
        otherProperty = property("Tower Z");
        otherExpense = accounts.createLeaf("Cleaning - Tower Z", accounts.getAccountByCode("D-01"), otherProperty.getId());
        otherVendor = vendor("Test Vendor Other", "100000000000503");

        tenantId = newTenant("PIB-");
        towerA = property("Tower A");
        towerB = property("Tower B");
        Account d01 = accounts.getAccountByCode("D-01");
        cleaningA = leaf("Cleaning - Tower A", d01, towerA, "EXP_CLEANING");
        cleaningB = leaf("Cleaning - Tower B", d01, towerB, "EXP_CLEANING");
        leaf("Security - Tower B", d01, towerB, "EXP_SECURITY");
        amc = accounts.createLeaf("Annual Maintenance Contracts", d01, null);
        Account inputVat = accounts.createLeaf("VAT Receivable", accounts.getAccountByCode("A-02-04"), null);
        TenantDefaultAccountMapping m = new TenantDefaultAccountMapping();
        m.setRole(AccountRole.INPUT_VAT);
        m.setAccount(inputVat);
        defaults.save(m);
        bank = accounts.createLeaf("Operating Bank", accounts.getAccountByCode("A-02-02"), null);
        cleaner = vendor("Test Vendor Cleaning", "100000000000003");
        lifts = vendor("Test Vendor Lifts", "100000000000103");
        noTrn = vendor("Test Vendor No TRN", null);
        fiscal.setBooksStartDate(LocalDate.of(2026, 8, 1));
        accountant = user(UserRole.ACCOUNTANT);
    }

    @AfterEach void clear() { TenantContextHolder.clear(); }

    // ------------------------------------------------------------------ fixtures

    private UUID newTenant(String prefix) {
        LandlordOrg org = new LandlordOrg();
        org.setName(prefix + UUID.randomUUID());
        UUID id = orgRepo.save(org).getId();
        TenantContextHolder.setTenantId(id);
        accounts.seedDefaultAccounts();
        return id;
    }

    private Property property(String name) {
        Property p = new Property();
        p.setNameEn(name);
        p.setEmirate(Emirate.DUBAI);
        return propertyRepo.save(p);
    }

    private Account leaf(String name, Account parent, Property p, String reportLine) {
        Account a = accounts.createLeaf(name, parent, p.getId());
        a.setReportLine(reportLine);
        return accountRepo.save(a);
    }

    private Vendor vendor(String name, String trn) {
        Vendor v = new Vendor();
        v.setNameEn(name);
        v.setTrn(trn);
        v.setPaymentTermsDays(30);
        return vendorService.createVendor(v);
    }

    private User user(UserRole role) {
        User u = new User();
        u.setEmail(role.name().toLowerCase() + "-" + UUID.randomUUID() + "@example.com");
        u.setName(role.name());
        u.setRole(role);
        u.setStatus(UserStatus.ACTIVE);
        u.setPasswordHash("x");
        u.setTenantId(tenantId);
        return userRepo.save(u);
    }

    private ResponseEntity<String> call(HttpMethod method, String path, Object body) {
        RestClient.RequestBodySpec spec = RestClient.builder().build().method(method)
                .uri(URI.create("http://localhost:" + port + path))
                .header("X-User-Id", accountant.getId().toString())
                .header("X-User-Role", accountant.getRole().name())
                .header("X-Tenant-Id", tenantId.toString())
                .header("X-User-Tenant-Id", tenantId.toString());
        if (body != null) {
            try {
                spec = spec.contentType(MediaType.APPLICATION_JSON).body(json.writeValueAsString(body));
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }
        return spec.retrieve().onStatus(s -> true, (req, res) -> { }).toEntity(String.class);
    }

    private JsonNode json(ResponseEntity<String> res) {
        try {
            return json.readTree(res.getBody());
        } catch (Exception e) {
            throw new AssertionError("Response was not JSON: " + res.getBody(), e);
        }
    }

    /** A row on one property, invoice and GL dated the same day. */
    private static Map<String, Object> row(Vendor v, String invoiceNo, String date, Property p, Account a,
                                           String net, String vatRate) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("vendorId", v.getId().toString());
        r.put("invoiceNumber", invoiceNo);
        r.put("invoiceDate", date);
        r.put("propertyId", p == null ? null : p.getId().toString());
        r.put("accountId", a == null ? null : a.getId().toString());
        r.put("net", new BigDecimal(net));
        r.put("vatRate", new BigDecimal(vatRate));
        r.put("description", "Test invoice " + invoiceNo);
        return r;
    }

    private static Map<String, Object> with(Map<String, Object> row, String key, Object value) {
        Map<String, Object> r = new HashMap<>(row);
        r.put(key, value);
        return r;
    }

    private static Map<String, Object> batch(Map<?, ?>... rows) {
        return Map.of("rows", List.of(rows));
    }

    private long postedPisrs() {
        return jdbc.queryForObject("select count(*) from vouchers where tenant_id = ? and doc_type = 'PISR'"
                + " and status = 'POSTED'", Long.class, tenantId);
    }

    private long vouchersOfTenant() {
        return jdbc.queryForObject("select count(*) from vouchers where tenant_id = ?", Long.class, tenantId);
    }

    private long journalsOfTenant() {
        return jdbc.queryForObject("select count(*) from journal_entries where tenant_id = ?", Long.class, tenantId);
    }

    private void assertTrialBalanceBalances() {
        Map<String, Object> tb = jdbc.queryForMap("select coalesce(sum(debit), 0) dr, coalesce(sum(credit), 0) cr"
                + " from journal_lines where tenant_id = ?", tenantId);
        assertThat((BigDecimal) tb.get("dr")).isEqualByComparingTo((BigDecimal) tb.get("cr"));
    }

    /** The errors' (row, code) pairs. */
    private static List<String> errors(JsonNode body) {
        List<String> out = new ArrayList<>();
        body.get("errors").forEach(e -> out.add(e.get("row").asInt() + ":" + e.get("code").asText()));
        return out;
    }

    // ------------------------------------------------------------------ posting

    @Test
    void threeRowsOfTwoVendorsPostAsThreeInvoicesWithBalancedJournals() {
        Map<String, Object> commonRow = row(lifts, "LFT-9", "2026-09-12", null, amc, "300.00", "5");
        commonRow.put("commonPropertyIds", List.of(towerA.getId().toString(), towerB.getId().toString()));
        commonRow.remove("propertyId");
        ResponseEntity<String> res = call(HttpMethod.POST, BATCH, batch(
                with(row(cleaner, "CLN-101", "2026-09-01", towerA, cleaningA, "1000.00", "5"), "glDate", "2026-09-05"),
                row(lifts, "LFT-7", "2026-09-10", towerB, amc, "450.50", "0"),
                commonRow));
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.CREATED);
        JsonNode body = json(res);
        assertThat(body.get("valid").asBoolean()).isTrue();
        assertThat(body.get("posted")).hasSize(3);
        assertThat(postedPisrs()).isEqualTo(3);

        List<BigDecimal> gross = new ArrayList<>();
        for (JsonNode p : body.get("posted")) {
            gross.add(p.get("gross").decimalValue());
            TenantContextHolder.setTenantId(tenantId);
            Voucher v = vouchers.get(UUID.fromString(p.get("voucherId").asText()));
            assertThat(v.getDocType()).isEqualTo(VoucherType.PISR);
            assertThat(v.getStatus()).isEqualTo(VoucherStatus.POSTED);
            assertThat(v.getJournalId()).isNotNull();
            Map<String, Object> j = jdbc.queryForMap("select sum(debit) dr, sum(credit) cr from journal_lines"
                    + " where journal_entry_id = ?", v.getJournalId());
            assertThat((BigDecimal) j.get("dr")).isEqualByComparingTo((BigDecimal) j.get("cr"));
        }
        assertThat(gross).usingElementComparator(BigDecimal::compareTo)
                .containsExactly(new BigDecimal("1050.00"), new BigDecimal("450.50"), new BigDecimal("315.00"));

        TenantContextHolder.setTenantId(tenantId);
        Voucher first = vouchers.get(UUID.fromString(body.get("posted").get(0).get("voucherId").asText()));
        assertThat(first.getVendor().getId()).isEqualTo(cleaner.getId());
        assertThat(first.getDocDate()).isEqualTo(LocalDate.of(2026, 9, 5));                 // GL date
        assertThat(first.getSupplierInvoiceDate()).isEqualTo(LocalDate.of(2026, 9, 1));     // invoice date
        assertThat(first.getInvoiceNumber()).isEqualTo("CLN-101");
        Voucher second = vouchers.get(UUID.fromString(body.get("posted").get(1).get("voucherId").asText()));
        assertThat(second.getVendor().getId()).isEqualTo(lifts.getId());
        assertThat(second.getDocDate()).isEqualTo(LocalDate.of(2026, 9, 10));               // GL defaults to invoice date
        Voucher third = vouchers.get(UUID.fromString(body.get("posted").get(2).get("voucherId").asText()));
        assertThat(third.getLines().get(0).getSplits()).hasSize(2);                         // Common, equal shares
        assertTrialBalanceBalances();
    }

    @Test
    void validateReportsEveryRowsProblemsAtOnceAndWritesNothing() {
        ResponseEntity<String> res = call(HttpMethod.POST, BATCH + "/validate", batch(
                row(cleaner, "CLN-1", "2026-09-01", towerA, cleaningA, "100.00", "5"),
                row(cleaner, "", "2026-10-15", towerA, null, "0", "7"),
                with(row(lifts, "LFT-1", "2026-09-01", null, amc, "100.00", "5"), "vatAmount", new BigDecimal("4.00")),
                row(noTrn, "NT-1", "2026-09-01", towerA, cleaningA, "100.00", "5"),
                with(row(lifts, "LFT-2", "2026-09-20", towerA, cleaningA, "100.00", "0"), "glDate", "2026-09-10")));
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode body = json(res);
        assertThat(body.get("valid").asBoolean()).isFalse();
        assertThat(errors(body)).containsExactlyInAnyOrder(
                "1:purchaseBatch.invoiceNumberRequired",
                "1:purchaseBatch.invoiceDateFuture",
                "1:purchaseBatch.glDateFuture",
                "1:purchaseBatch.accountRequired",
                "1:purchaseBatch.netRequired",
                "1:purchaseBatch.vatRate",
                "2:purchaseBatch.vatMismatch",
                "2:purchaseBatch.propertyRequired",
                "3:null",                                       // the single form's TRN rule
                "4:purchaseBatch.invoiceAfterGl");
        assertThat(body.get("errors").findValues("message").stream().map(JsonNode::asText).toList())
                .anyMatch(m -> m.contains("TRN"));
        assertThat(vouchersOfTenant()).isZero();
        assertThat(journalsOfTenant()).isZero();
    }

    @Test
    void aNumberAlreadyPostedForTheVendorStopsTheWholeBatchAndNamesTheRow() {
        assertThat(call(HttpMethod.POST, BATCH, batch(row(cleaner, "CLN-500", "2026-09-01", towerA, cleaningA,
                "200.00", "0"))).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        long journals = journalsOfTenant();

        ResponseEntity<String> res = call(HttpMethod.POST, BATCH, batch(
                row(cleaner, "CLN-501", "2026-09-02", towerA, cleaningA, "100.00", "0"),
                row(cleaner, "cln 500", "2026-09-03", towerA, cleaningA, "100.00", "0"),   // same, normalised
                row(lifts, "CLN-500", "2026-09-03", towerA, cleaningA, "100.00", "0"))); // another vendor: fine
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(422);
        JsonNode body = json(res);
        assertThat(errors(body)).containsExactly("1:voucher.duplicateInvoice");
        assertThat(body.get("errors").get(0).get("args").get("invoice").asText()).isEqualTo("cln 500");
        assertThat(body.get("posted")).isEmpty();
        assertThat(postedPisrs()).isEqualTo(1);
        assertThat(journalsOfTenant()).isEqualTo(journals);

        // Named alongside the row's other problems, not only once the row is otherwise clean.
        JsonNode both = json(call(HttpMethod.POST, BATCH + "/validate", batch(
                with(row(cleaner, "CLN-500", "2026-09-03", towerA, cleaningA, "100.00", "5"), "vatAmount",
                        new BigDecimal("6.00")))));
        assertThat(errors(both)).containsExactlyInAnyOrder("0:purchaseBatch.vatMismatch", "0:voucher.duplicateInvoice");
    }

    @Test
    void aNumberRepeatedForTheSameVendorInsideTheBatchStopsTheBatch() {
        ResponseEntity<String> res = call(HttpMethod.POST, BATCH, batch(
                row(cleaner, "CLN-700", "2026-09-02", towerA, cleaningA, "100.00", "0"),
                row(lifts, "CLN-700", "2026-09-02", towerA, cleaningA, "100.00", "0"),
                row(cleaner, "CLN 700", "2026-09-03", towerB, cleaningB, "100.00", "0")));
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(422);
        JsonNode body = json(res);
        assertThat(errors(body)).containsExactly("2:purchaseBatch.duplicateInBatch");
        assertThat(body.get("errors").get(0).get("args").get("row").asInt()).isEqualTo(1);
        assertThat(vouchersOfTenant()).isZero();
        assertThat(journalsOfTenant()).isZero();
    }

    @Test
    void aRowInTheLockedPeriodStopsTheBatch() {
        tx.executeWithoutResult(st -> fiscal.lockThrough(LocalDate.of(2026, 8, 31)));
        ResponseEntity<String> res = call(HttpMethod.POST, BATCH, batch(
                row(cleaner, "CLN-801", "2026-09-02", towerA, cleaningA, "100.00", "0"),
                row(cleaner, "CLN-802", "2026-08-20", towerA, cleaningA, "100.00", "0"),
                with(row(lifts, "LFT-803", "2026-08-20", towerA, cleaningA, "100.00", "0"), "glDate", "2026-09-01")));
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(422);
        assertThat(errors(json(res))).containsExactly("1:purchaseBatch.periodLocked");
        assertThat(vouchersOfTenant()).isZero();
        assertThat(journalsOfTenant()).isZero();
    }

    @Test
    void anotherOrganisationsVendorAccountOrPropertyIsRefused() {
        ResponseEntity<String> res = call(HttpMethod.POST, BATCH, batch(
                row(otherVendor, "X-1", "2026-09-02", towerA, cleaningA, "100.00", "0"),
                row(cleaner, "X-2", "2026-09-02", towerA, otherExpense, "100.00", "0"),
                row(cleaner, "X-3", "2026-09-02", otherProperty, amc, "100.00", "0"),
                with(with(row(cleaner, "X-4", "2026-09-02", null, amc, "100.00", "0"), "commonPropertyIds",
                        List.of(towerA.getId().toString(), otherProperty.getId().toString())), "propertyId", null)));
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(422);
        assertThat(errors(json(res))).containsExactly(
                "0:purchaseBatch.vendorNotFound",
                "1:purchaseBatch.accountNotFound",
                "2:purchaseBatch.propertyNotFound",
                "3:purchaseBatch.propertyNotFound");
        assertThat(vouchersOfTenant()).isZero();
        TenantContextHolder.setTenantId(otherTenant);
        assertThat(jdbc.queryForObject("select count(*) from vouchers where tenant_id = ?", Long.class, otherTenant))
                .isZero();
    }

    @Test
    void theBatchIsCapped() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < 201; i++) rows.add(row(cleaner, "C-" + i, "2026-09-02", towerA, cleaningA, "1.00", "0"));
        ResponseEntity<String> res = call(HttpMethod.POST, BATCH, Map.of("rows", rows));
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(res).get("code").asText()).isEqualTo("purchaseBatch.tooMany");
        assertThat(vouchersOfTenant()).isZero();
    }

    // ------------------------------------------------------------------ vendor default expense account

    private ResponseEntity<String> setDefault(Vendor v, Account a) {
        TenantContextHolder.setTenantId(tenantId);
        Vendor current = vendorService.getVendorById(v.getId());
        Map<String, Object> body = new HashMap<>();
        body.put("nameEn", current.getNameEn());
        body.put("trn", current.getTrn());
        body.put("paymentTermsDays", current.getPaymentTermsDays());
        body.put("active", true);
        body.put("defaultExpenseAccountId", a == null ? null : a.getId().toString());
        return call(HttpMethod.PUT, "/api/v1/vendors/" + v.getId(), body);
    }

    private JsonNode prefill(Vendor v, String query) {
        ResponseEntity<String> res = call(HttpMethod.GET, "/api/v1/vendors/" + v.getId() + "/default-expense-account"
                + query, null);
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.OK);
        return json(res);
    }

    @Test
    void theVendorsDefaultExpenseAccountPrefillsPerPropertyAndCanBeOverridden() {
        assertThat(prefill(cleaner, "").get("accountId").isNull()).isTrue();

        ResponseEntity<String> saved = setDefault(cleaner, cleaningA);
        assertThat(saved.getStatusCode()).as(saved.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(json(saved).get("defaultExpenseAccountId").asText()).isEqualTo(cleaningA.getId().toString());

        // Tower A's leaf on Tower A; Tower B's sibling (same category) on Tower B.
        assertThat(prefill(cleaner, "?propertyId=" + towerA.getId()).get("accountId").asText())
                .isEqualTo(cleaningA.getId().toString());
        assertThat(prefill(cleaner, "?propertyId=" + towerB.getId()).get("accountId").asText())
                .isEqualTo(cleaningB.getId().toString());
        // No property yet, or Common: a one-property leaf gives nothing (PR #560 review).
        assertThat(prefill(cleaner, "").get("accountId").isNull()).isTrue();
        assertThat(prefill(cleaner, "?common=true").get("accountId").isNull()).isTrue();

        // A tenant-wide default applies everywhere, Common included.
        assertThat(setDefault(lifts, amc).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(prefill(lifts, "?propertyId=" + towerB.getId()).get("accountId").asText())
                .isEqualTo(amc.getId().toString());
        assertThat(prefill(lifts, "?common=true").get("accountId").asText()).isEqualTo(amc.getId().toString());

        // Overridden: the row posts to the account it names, not the default.
        ResponseEntity<String> res = call(HttpMethod.POST, BATCH, batch(
                row(cleaner, "CLN-900", "2026-09-02", towerA, amc, "100.00", "0")));
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.CREATED);
        TenantContextHolder.setTenantId(tenantId);
        Voucher v = vouchers.get(UUID.fromString(json(res).get("posted").get(0).get("voucherId").asText()));
        assertThat(v.getLines().get(0).getAccount().getId()).isEqualTo(amc.getId());

        // Cleared.
        assertThat(setDefault(cleaner, null).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(prefill(cleaner, "?propertyId=" + towerA.getId()).get("accountId").isNull()).isTrue();
    }

    @Test
    void aRowWithNoPropertyIsNotPrefilledWithABuildingsDefaultAndCannotLandOnThatBuilding() {
        assertThat(setDefault(cleaner, cleaningB).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(prefill(cleaner, "").get("accountId").isNull()).isTrue();

        // The grid sends what the prefill gave it: no account, so the row is refused and
        // nothing is booked on Tower B.
        ResponseEntity<String> res = call(HttpMethod.POST, BATCH, batch(
                row(cleaner, "CLN-950", "2026-09-02", null, null, "100.00", "5")));
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(422);
        assertThat(errors(json(res))).contains("0:purchaseBatch.accountRequired")
                .contains("0:purchaseBatch.propertyRequired");
        assertThat(vouchersOfTenant()).isZero();
        assertThat(journalsOfTenant()).isZero();

        // A tenant-wide default still fills a row with no property.
        assertThat(setDefault(lifts, amc).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(prefill(lifts, "").get("accountId").asText()).isEqualTo(amc.getId().toString());
    }

    @Test
    void aVendorWhoseDefaultLaterWentInactiveCanStillBeEdited() {
        assertThat(setDefault(cleaner, cleaningA).getStatusCode()).isEqualTo(HttpStatus.OK);
        jdbc.update("update accounts set is_active = false where id = ?", cleaningA.getId());

        // An unrelated edit that sends the same default back is saved.
        TenantContextHolder.setTenantId(tenantId);
        Map<String, Object> body = new HashMap<>();
        body.put("nameEn", "Test Vendor Cleaning Renamed");
        body.put("trn", cleaner.getTrn());
        body.put("paymentTermsDays", 45);
        body.put("active", true);
        body.put("defaultExpenseAccountId", cleaningA.getId().toString());
        ResponseEntity<String> res = call(HttpMethod.PUT, "/api/v1/vendors/" + cleaner.getId(), body);
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(json(res).get("nameEn").asText()).isEqualTo("Test Vendor Cleaning Renamed");
        assertThat(json(res).get("defaultExpenseAccountId").asText()).isEqualTo(cleaningA.getId().toString());
        // The prefill skips the inactive account.
        assertThat(prefill(cleaner, "?propertyId=" + towerA.getId()).get("accountId").isNull()).isTrue();

        // Choosing an inactive account anew is still refused.
        jdbc.update("update accounts set is_active = false where id = ?", cleaningB.getId());
        ResponseEntity<String> changed = setDefault(cleaner, cleaningB);
        assertThat(changed.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(changed).get("code").asText()).isEqualTo("vendor.defaultExpenseAccount");
    }

    @Test
    void validateNamesTheRowWhoseInputVatHasNoAccount() {
        jdbc.update("delete from tenant_default_account_mappings where tenant_id = ? and role = 'INPUT_VAT'",
                tenantId);
        Map<String, Object> commonRow = row(lifts, "LFT-70", "2026-09-02", null, amc, "100.00", "5");
        commonRow.put("commonPropertyIds", List.of(towerA.getId().toString(), towerB.getId().toString()));
        commonRow.remove("propertyId");
        JsonNode body = json(call(HttpMethod.POST, BATCH + "/validate", batch(
                row(cleaner, "CLN-70", "2026-09-02", towerA, cleaningA, "100.00", "0"),   // no VAT: fine
                row(cleaner, "CLN-71", "2026-09-02", towerA, cleaningA, "100.00", "5"),
                commonRow)));
        assertThat(body.get("valid").asBoolean()).isFalse();
        assertThat(errors(body)).containsExactlyInAnyOrder(
                "1:purchaseBatch.inputVatUnmapped", "2:purchaseBatch.inputVatUnmapped");
        assertThat(body.get("errors").get(0).get("message").asText()).contains("input VAT");

        ResponseEntity<String> res = call(HttpMethod.POST, BATCH, batch(
                row(cleaner, "CLN-71", "2026-09-02", towerA, cleaningA, "100.00", "5")));
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(422);
        assertThat(vouchersOfTenant()).isZero();
    }

    @Test
    void theDefaultMustBeAnExpenseLeafOfThisOrganisation() {
        assertThat(setDefault(cleaner, otherExpense).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        ResponseEntity<String> bankRes = setDefault(cleaner, bank);
        assertThat(bankRes.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(bankRes).get("code").asText()).isEqualTo("vendor.defaultExpenseAccount");
        TenantContextHolder.setTenantId(tenantId);
        assertThat(vendorService.getVendorById(cleaner.getId()).getDefaultExpenseAccountId()).isNull();
        // And the database refuses another tenant's account even past the service.
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> jdbc.update(
                "update vendors set default_expense_account_id = ? where id = ?", otherExpense.getId(), cleaner.getId()))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    }

    @Test
    void anotherOrganisationsVendorHasNoDefaultToRead() {
        ResponseEntity<String> res = call(HttpMethod.GET, "/api/v1/vendors/" + otherVendor.getId()
                + "/default-expense-account", null);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }
}
