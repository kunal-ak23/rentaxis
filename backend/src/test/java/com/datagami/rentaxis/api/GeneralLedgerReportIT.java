package com.datagami.rentaxis.api;

import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.ledger.AccountResolver;
import com.datagami.rentaxis.core.service.ledger.PostingRequest;
import com.datagami.rentaxis.core.service.ledger.PostingRequest.Dimensions;
import com.datagami.rentaxis.core.service.ledger.PostingService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Renter;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.User;
import com.datagami.rentaxis.domain.entity.enums.AccountRole;
import com.datagami.rentaxis.domain.entity.enums.JournalDocType;
import com.datagami.rentaxis.domain.entity.enums.JournalSourceType;
import com.datagami.rentaxis.domain.entity.enums.UserRole;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import com.datagami.rentaxis.domain.repository.UserRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.datagami.rentaxis.testsupport.CrossTenantHttp;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.datagami.rentaxis.core.service.ledger.PostingRequest.cr;
import static com.datagami.rentaxis.core.service.ledger.PostingRequest.dr;
import static com.datagami.rentaxis.core.service.ledger.PostingRequest.pair;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The General Ledger's filters and file (client feedback of 27 Nov): several properties and accounts at once, a unit,
 * "hide reversed pairs", the xlsx export following the visible columns, and the organisation / role scoping.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GeneralLedgerReportIT extends AbstractPostgresIT {

    private static final String FROM = "2026-09-01";
    private static final String TO = "2026-09-30";

    @LocalServerPort int port;

    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired AccountService accountService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired PropertyService propertyService;
    @Autowired PostingService posting;
    @Autowired AccountResolver resolver;
    @Autowired UnitRepository unitRepo;
    @Autowired RenterRepository renterRepo;

    private CrossTenantHttp http;
    private User admin;
    private User accountant;
    private User manager;
    private User otherAdmin;
    private UUID p1;
    private UUID p2;
    private UUID p3;
    private UUID unit1;
    private UUID unit2;
    private UUID adv1;
    private UUID adv2;
    private UUID rr1;
    private UUID otherProperty;
    private String towerA;

    @BeforeEach
    void setUp() {
        http = new CrossTenantHttp(port, orgRepo, userRepo, accountService, propertyAccountService, propertyService);
        UUID tenantId = http.tenant("GL-");
        Property a = http.property("Sample Tower A");
        Property b = http.property("Sample Tower B");
        p1 = a.getId();
        towerA = a.getNameEn();
        p2 = b.getId();
        p3 = http.property("Sample Tower C").getId();
        unit1 = unit(a, "A-101");
        unit2 = unit(a, "A-102");
        UUID unit3 = unit(b, "B-201");
        Renter r = new Renter();
        r.setNameEn("Sample Tenant One");
        UUID renter = renterRepo.save(r).getId();
        adv1 = resolver.resolve(AccountRole.ADVANCE_RENT, p1).getId();
        adv2 = resolver.resolve(AccountRole.ADVANCE_RENT, p2).getId();
        rr1 = resolver.resolve(AccountRole.RENT_RECEIVABLE, p1).getId();

        // Contracts: the receivable faces advance rent (TCO); a cheque then credits the receivable (PDR).
        tco(new Dimensions(p1, unit1, null, renter, null), "1000");
        tco(new Dimensions(p1, unit2, null, renter, null), "500");
        tco(new Dimensions(p2, unit3, null, renter, null), "2000");
        posting.post(new PostingRequest(JournalDocType.PDR, LocalDate.of(2026, 9, 12), "PDC 1",
                new Dimensions(p1, unit1, null, renter, null), JournalSourceType.CHEQUE, UUID.randomUUID(), null, List.of(
                dr(AccountRole.PDC_RECEIVABLE, new BigDecimal("1000")), cr(AccountRole.RENT_RECEIVABLE, new BigDecimal("1000")))));
        // A charge raised in error and reversed in the same month: a pair that nets to zero.
        UUID wrong = tco(new Dimensions(p1, unit2, null, renter, null), "300");
        posting.reverse(wrong, LocalDate.of(2026, 9, 20), "Raised in error");

        admin = http.admin(tenantId);
        accountant = http.user(tenantId, UserRole.ACCOUNTANT);
        manager = http.user(tenantId, UserRole.PROPERTY_MANAGER);

        http.tenant("GL-other-");
        otherProperty = http.property("Other Tower").getId();
        otherAdmin = http.admin(TenantContextHolder.getTenantId());
        TenantContextHolder.clear();
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    private UUID unit(Property p, String number) {
        Unit u = new Unit();
        u.setProperty(p);
        u.setUnitNumber(number);
        return unitRepo.save(u).getId();
    }

    private UUID tco(Dimensions dims, String amount) {
        return posting.post(PostingRequest.ofPairs(JournalDocType.TCO, LocalDate.of(2026, 9, 11), "Contract", dims,
                JournalSourceType.LEASE, UUID.randomUUID(), null, List.of(
                        pair(dr(AccountRole.RENT_RECEIVABLE, new BigDecimal(amount)),
                                cr(AccountRole.ADVANCE_RENT, new BigDecimal(amount)))))).getId();
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> ledger(User caller, String query) {
        List<Map<String, Object>> body = http.request(caller, HttpMethod.GET, "/api/v1/finance/ledger?" + query)
                .retrieve().body(List.class);
        return body;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rows(Map<String, Object> ledger) {
        return (List<Map<String, Object>>) ledger.get("rows");
    }

    private static Map<String, Object> byAccount(List<Map<String, Object>> ledgers, UUID accountId) {
        return ledgers.stream().filter(l -> accountId.toString().equals(l.get("accountId"))).findFirst().orElseThrow();
    }

    private static BigDecimal num(Object o) {
        return new BigDecimal(o.toString());
    }

    // ------------------------------------------------------------------ filters

    @Test
    void severalPropertiesAndAccountsAtOnce() {
        String q = "from=" + FROM + "&to=" + TO + "&accountIds=" + adv1 + "," + adv2;
        List<Map<String, Object>> both = ledger(accountant, q + "&propertyIds=" + p1 + "," + p2);
        assertThat(both).hasSize(2);
        assertThat(rows(byAccount(both, adv1))).hasSize(4);           // 1000, 500, 300 and its reversal
        assertThat(num(byAccount(both, adv1).get("closingBalance"))).isEqualByComparingTo("-1500");
        assertThat(rows(byAccount(both, adv2))).hasSize(1);
        assertThat(num(byAccount(both, adv2).get("closingBalance"))).isEqualByComparingTo("-2000");

        // One property only: the other building's advance rent has nothing on it.
        List<Map<String, Object>> one = ledger(accountant, q + "&propertyIds=" + p1);
        assertThat(rows(byAccount(one, adv1))).hasSize(4);
        assertThat(rows(byAccount(one, adv2))).isEmpty();

        // The older one-property parameter still works, and merges with the list.
        List<Map<String, Object>> merged = ledger(accountant, q + "&propertyId=" + p2 + "&propertyIds=" + p3);
        assertThat(rows(byAccount(merged, adv1))).isEmpty();
        assertThat(rows(byAccount(merged, adv2))).hasSize(1);
    }

    @Test
    void unitFilterNarrowsTheRows() {
        List<Map<String, Object>> l = ledger(admin, "from=" + FROM + "&to=" + TO + "&accountIds=" + rr1 + "&unitId=" + unit1);
        List<Map<String, Object>> rs = rows(l.get(0));
        // The receivable on unit A-101: the contract (debit) and its cheque (credit) — both sides, netting to zero.
        assertThat(rs).hasSize(2);
        assertThat(num(rs.get(0).get("debit"))).isEqualByComparingTo("1000");
        assertThat(num(rs.get(1).get("credit"))).isEqualByComparingTo("1000");
        assertThat(num(l.get(0).get("closingBalance"))).isEqualByComparingTo("0");
        assertThat(rs).allMatch(r -> unit1.toString().equals(r.get("unitId")));
    }

    @Test
    void hideReversedLeavesOutBothLegsAndKeepsTheClosing() {
        String q = "from=" + FROM + "&to=" + TO + "&accountIds=" + adv1 + "&unitId=" + unit2;
        List<Map<String, Object>> shown = ledger(accountant, q);
        assertThat(rows(shown.get(0))).hasSize(3);
        List<Map<String, Object>> hidden = ledger(accountant, q + "&hideReversed=true");
        assertThat(rows(hidden.get(0))).hasSize(1);
        assertThat(num(hidden.get(0).get("closingBalance"))).isEqualByComparingTo(num(shown.get(0).get("closingBalance")));

        // A reversal after the period end leaves the original open on that day, so it stays.
        List<Map<String, Object>> before = ledger(accountant, "from=" + FROM + "&to=2026-09-15&accountIds=" + adv1
                + "&unitId=" + unit2 + "&hideReversed=true");
        assertThat(rows(before.get(0))).hasSize(2);
    }

    // ------------------------------------------------------------------ file

    @Test
    void xlsxFollowsTheFiltersAndLeavesOutHiddenColumns() throws Exception {
        byte[] file = http.request(accountant, HttpMethod.GET, "/api/v1/finance/ledger.xlsx?from=" + FROM + "&to=" + TO
                        + "&accountIds=" + adv1 + "," + adv2 + "&propertyIds=" + p1 + "," + p2 + "&hide=narration,tower,bogus")
                .retrieve().body(byte[].class);
        List<List<String>> sheet = read(file);
        List<String> header = sheet.stream().filter(r -> r.contains("Doc Date")).findFirst().orElseThrow();
        assertThat(header).contains("Doc No", "Particular", "Debit", "Credit", "Balance", "Unit", "Tenant");
        assertThat(header).doesNotContain("Narration", "Tower");
        String all = sheet.toString();
        assertThat(all).contains("A-101", "B-201", "Sample Tenant One", "REPORT TOTAL");
        // The Tower column is gone, not merely hidden: no cell holds a tower name on its own.
        assertThat(sheet).noneMatch(r -> r.contains(towerA));

        // Every column, and the unit filter: only unit A-102's rows.
        byte[] whole = http.request(accountant, HttpMethod.GET, "/api/v1/finance/ledger.xlsx?from=" + FROM + "&to=" + TO
                + "&accountIds=" + adv1 + "&unitId=" + unit2 + "&hideReversed=true").retrieve().body(byte[].class);
        List<List<String>> w = read(whole);
        List<String> h2 = w.stream().filter(r -> r.contains("Doc Date")).findFirst().orElseThrow();
        assertThat(h2).contains("Narration", "Tower");
        assertThat(w).anyMatch(r -> r.contains(towerA));
        String text = w.toString();
        assertThat(text).contains("A-102").doesNotContain("A-101");
        assertThat(text).contains("Reversed pairs hidden");
    }

    @Test
    void csvAndPdfExportToo() {
        String q = "?from=" + FROM + "&to=" + TO + "&accountIds=" + adv1 + "&hide=narration";
        ResponseEntity<byte[]> csv = http.request(admin, HttpMethod.GET, "/api/v1/finance/ledger.csv" + q).retrieve().toEntity(byte[].class);
        assertThat(csv.getStatusCode().value()).isEqualTo(200);
        String body = new String(csv.getBody(), java.nio.charset.StandardCharsets.UTF_8);
        assertThat(body).contains("Doc Date").doesNotContain("Narration");
        assertThat(http.status(admin, HttpMethod.GET, "/api/v1/finance/ledger.pdf" + q + "&lang=ar")).isEqualTo(200);
    }

    // ------------------------------------------------------------------ scoping

    @Test
    void anotherOrganisationCannotReadThisOne() {
        String q = "?from=" + FROM + "&to=" + TO + "&accountIds=" + adv1;
        assertThat(http.status(otherAdmin, HttpMethod.GET, "/api/v1/finance/ledger" + q)).isEqualTo(404);
        assertThat(http.status(otherAdmin, HttpMethod.GET, "/api/v1/finance/ledger.xlsx" + q)).isEqualTo(404);
        // This organisation naming the other one's property: a 404 on the file, nothing on screen.
        assertThat(http.status(admin, HttpMethod.GET, "/api/v1/finance/ledger.xlsx" + q + "&propertyIds=" + otherProperty))
                .isEqualTo(404);
        assertThat(rows(ledger(admin, q.substring(1) + "&propertyIds=" + otherProperty).get(0))).isEmpty();
        // With no account named, the other organisation sees none of these lines.
        assertThat(ledger(otherAdmin, "from=" + FROM + "&to=" + TO + "&propertyIds=" + p1)).isEmpty();
    }

    @Test
    void propertyManagersAreRefusedEvenForTheirOwnBuildings() {
        String q = "?from=" + FROM + "&to=" + TO + "&accountIds=" + adv1 + "&propertyIds=" + p1;
        assertThat(http.status(manager, HttpMethod.GET, "/api/v1/finance/ledger" + q)).isEqualTo(403);
        assertThat(http.status(manager, HttpMethod.GET, "/api/v1/finance/ledger.xlsx" + q)).isEqualTo(403);
        assertThat(http.status(manager, HttpMethod.GET, "/api/v1/finance/ledger.xlsx?from=" + FROM + "&to=" + TO
                + "&accountIds=" + adv2 + "&propertyIds=" + p2)).isEqualTo(403);
    }

    // ------------------------------------------------------------------

    private static List<List<String>> read(byte[] xlsx) throws Exception {
        List<List<String>> out = new ArrayList<>();
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(xlsx))) {
            Sheet s = wb.getSheetAt(0);
            for (Row row : s) {
                List<String> cells = new ArrayList<>();
                for (Cell c : row) {
                    cells.add(c.getCellType() == CellType.NUMERIC ? String.valueOf(c.getNumericCellValue()) : c.toString());
                }
                out.add(cells);
            }
        }
        return out;
    }
}
