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
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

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
    private UUID tenantId;
    private UUID renter;
    private Property towerAProperty;
    private UUID otherUnit;

    @BeforeEach
    void setUp() {
        http = new CrossTenantHttp(port, orgRepo, userRepo, accountService, propertyAccountService, propertyService);
        tenantId = http.tenant("GL-");
        Property a = http.property("Sample Tower A");
        Property b = http.property("Sample Tower B");
        p1 = a.getId();
        towerAProperty = a;
        towerA = a.getNameEn();
        p2 = b.getId();
        p3 = http.property("Sample Tower C").getId();
        unit1 = unit(a, "A-101");
        unit2 = unit(a, "A-102");
        UUID unit3 = unit(b, "B-201");
        Renter r = new Renter();
        r.setNameEn("Sample Tenant One");
        renter = renterRepo.save(r).getId();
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
        Property other = http.property("Other Tower");
        otherProperty = other.getId();
        otherUnit = unit(other, "O-1");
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

    // ------------------------------------------------------------------ reversed pairs at the period edges

    /** Posts the TCO on {@code date} for a fresh unit and reverses it on {@code reversedOn}; returns the unit. */
    private UUID reversedPair(String number, LocalDate date, LocalDate reversedOn) {
        TenantContextHolder.setTenantId(tenantId);
        try {
            UUID u = unit(towerAProperty, number);
            UUID tco = posting.post(PostingRequest.ofPairs(JournalDocType.TCO, date, "Contract",
                    new Dimensions(p1, u, null, renter, null), JournalSourceType.LEASE, UUID.randomUUID(), null, List.of(
                            pair(dr(AccountRole.RENT_RECEIVABLE, new BigDecimal("300")),
                                    cr(AccountRole.ADVANCE_RENT, new BigDecimal("300")))))).getId();
            posting.reverse(tco, reversedOn, "Raised in error");
            return u;
        } finally {
            TenantContextHolder.clear();
        }
    }

    /** The one ledger of advance rent on {@code unit}, with "hide reversed pairs" off and on. */
    private List<Map<String, Object>> offAndOn(UUID unit, String from, String to) {
        String q = "from=" + from + "&to=" + to + "&accountIds=" + adv1 + "&unitId=" + unit;
        return List.of(ledger(accountant, q).get(0), ledger(accountant, q + "&hideReversed=true").get(0));
    }

    private static void sameBalances(List<Map<String, Object>> offOn) {
        assertThat(num(offOn.get(1).get("openingBalance"))).isEqualByComparingTo(num(offOn.get(0).get("openingBalance")));
        assertThat(num(offOn.get(1).get("closingBalance"))).isEqualByComparingTo(num(offOn.get(0).get("closingBalance")));
    }

    @Test
    void hideReversedNeverMovesTheOpeningOrClosingWhenAPairStraddlesTheStart() {
        // Original 25 Aug, reversal 5 Sep, report September: August closes at -300, September must open there.
        UUID u = reversedPair("S-1", LocalDate.of(2026, 8, 25), LocalDate.of(2026, 9, 5));
        List<Map<String, Object>> sep = offAndOn(u, FROM, TO);
        assertThat(num(sep.get(0).get("openingBalance"))).isEqualByComparingTo("-300");
        sameBalances(sep);
        assertThat(rows(sep.get(1))).hasSize(1);                        // the reversal stays: its original is in the opening
        List<Map<String, Object>> aug = offAndOn(u, "2026-08-01", "2026-08-31");
        assertThat(num(aug.get(1).get("closingBalance"))).isEqualByComparingTo(num(sep.get(1).get("openingBalance")));
    }

    @Test
    void hideReversedNeverMovesTheOpeningOrClosingWhenAPairStraddlesTheEnd() {
        // Original 25 Sep, reversal 5 Oct: September keeps the original, October opens on it and keeps the reversal.
        UUID u = reversedPair("S-2", LocalDate.of(2026, 9, 25), LocalDate.of(2026, 10, 5));
        List<Map<String, Object>> sep = offAndOn(u, FROM, TO);
        sameBalances(sep);
        assertThat(rows(sep.get(1))).hasSize(1);
        assertThat(num(sep.get(1).get("closingBalance"))).isEqualByComparingTo("-300");
        List<Map<String, Object>> oct = offAndOn(u, "2026-10-01", "2026-10-31");
        sameBalances(oct);
        assertThat(num(oct.get(1).get("openingBalance"))).isEqualByComparingTo("-300");
        assertThat(rows(oct.get(1))).hasSize(1);
    }

    @Test
    void hideReversedDropsAPairWhollyBeforeTheStartOrWhollyInside() {
        UUID before = reversedPair("S-3", LocalDate.of(2026, 8, 1), LocalDate.of(2026, 8, 10));
        List<Map<String, Object>> b = offAndOn(before, FROM, TO);
        sameBalances(b);
        assertThat(num(b.get(1).get("openingBalance"))).isEqualByComparingTo("0");
        UUID inside = reversedPair("S-4", LocalDate.of(2026, 9, 2), LocalDate.of(2026, 9, 3));
        List<Map<String, Object>> i = offAndOn(inside, FROM, TO);
        sameBalances(i);
        assertThat(rows(i.get(0))).hasSize(2);
        assertThat(rows(i.get(1))).isEmpty();
    }

    // ------------------------------------------------------------------ limits and unit checks

    @Test
    void moreThanAHundredAccountsIsRefusedOnBothEndpoints() {
        String ids = String.join(",", java.util.stream.IntStream.range(0, 101).mapToObj(n -> UUID.randomUUID().toString()).toList());
        String q = "?from=" + FROM + "&to=" + TO + "&accountIds=" + ids;
        assertThat(http.status(accountant, HttpMethod.GET, "/api/v1/finance/ledger" + q)).isEqualTo(400);
        assertThat(http.status(accountant, HttpMethod.GET, "/api/v1/finance/ledger.xlsx" + q)).isEqualTo(400);
    }

    @Test
    void aHundredAccountsAndManyPropertiesFitInTheRequest() {
        TenantContextHolder.setTenantId(tenantId);
        try {
            while (jdbc.queryForObject("select count(*) from accounts where tenant_id = ? and not is_group", Long.class, tenantId) < 100) {
                http.property("Sample Extra");
            }
        } finally {
            TenantContextHolder.clear();
        }
        List<UUID> hundred = jdbc.queryForList("select id from accounts where tenant_id = ? and not is_group order by code limit 100",
                UUID.class, tenantId);
        String accounts = String.join(",", hundred.stream().map(UUID::toString).toList());
        // 150 property ids on top: about 9.5KB of query string, over Tomcat's 8KB default.
        String props = String.join(",", java.util.stream.IntStream.range(0, 150)
                .mapToObj(n -> n == 0 ? p1.toString() : UUID.randomUUID().toString()).toList());
        String q = "?from=" + FROM + "&to=" + TO + "&accountIds=" + accounts + "&propertyIds=" + props;
        assertThat(q.length()).isGreaterThan(8 * 1024);
        assertThat(http.status(accountant, HttpMethod.GET, "/api/v1/finance/ledger" + q)).isEqualTo(200);
        assertThat(http.status(accountant, HttpMethod.GET, "/api/v1/finance/ledger.xlsx?from=" + FROM + "&to=" + TO
                + "&accountIds=" + accounts + "&propertyIds=" + p1 + "," + p2)).isEqualTo(200);
    }

    @Test
    void aUnitOutsideTheChosenPropertiesIsRefused() {
        String q = "?from=" + FROM + "&to=" + TO + "&accountIds=" + adv1;
        // Unit A-101 is in tower A; asking for it under tower B alone would read as an empty ledger.
        assertThat(http.status(accountant, HttpMethod.GET, "/api/v1/finance/ledger" + q + "&propertyIds=" + p2 + "&unitId=" + unit1))
                .isEqualTo(400);
        assertThat(http.status(accountant, HttpMethod.GET, "/api/v1/finance/ledger.xlsx" + q + "&propertyIds=" + p2 + "&unitId=" + unit1))
                .isEqualTo(400);
        assertThat(http.status(accountant, HttpMethod.GET, "/api/v1/finance/ledger" + q + "&propertyIds=" + p1 + "," + p2 + "&unitId=" + unit1))
                .isEqualTo(200);
        // Another organisation's unit is not found.
        assertThat(http.status(accountant, HttpMethod.GET, "/api/v1/finance/ledger" + q + "&unitId=" + otherUnit)).isEqualTo(404);
        assertThat(http.status(accountant, HttpMethod.GET, "/api/v1/finance/ledger.xlsx" + q + "&unitId=" + otherUnit)).isEqualTo(404);
    }

    @Test
    void theArabicPdfPrintsArabicLabels() throws Exception {
        byte[] pdf = http.request(accountant, HttpMethod.GET, "/api/v1/finance/ledger.pdf?from=" + FROM + "&to=" + TO
                + "&accountIds=" + adv1 + "&lang=ar").retrieve().body(byte[].class);
        List<com.datagami.rentaxis.testsupport.PdfWords.Word> words = com.datagami.rentaxis.testsupport.PdfWords.on(pdf, 1);
        assertThat(words).filteredOn(com.datagami.rentaxis.testsupport.PdfWords.Word::arabic).hasSizeGreaterThan(5);
        // The English column headings and totals are not there.
        assertThat(words).extracting(com.datagami.rentaxis.testsupport.PdfWords.Word::text)
                .doesNotContain("Debit", "Credit", "Balance", "Narration", "TOTAL");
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
