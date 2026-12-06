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
import org.apache.poi.ss.usermodel.DataFormatter;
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
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static com.datagami.rentaxis.core.service.ledger.PostingRequest.cr;
import static com.datagami.rentaxis.core.service.ledger.PostingRequest.dr;
import static com.datagami.rentaxis.core.service.ledger.PostingRequest.pair;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * "Export all accounts" ({@code GET /finance/ledger/all.csv|xlsx}): every journal line in
 * the range, past the General Ledger file's caps (20,000 ledger rows, 50,000 file rows),
 * with the property filter, the organisation's own lines only, and finance roles only.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GeneralLedgerDumpIT extends AbstractPostgresIT {

    private static final String FROM = "2026-09-01";
    private static final String TO = "2026-09-30";
    /** Entries of two lines each: 50,002 lines, over both caps of the General Ledger file. */
    private static final int BULK_ENTRIES = 25_001;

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
    @Autowired JdbcTemplate jdbc;

    private CrossTenantHttp http;
    private UUID tenantId;
    private UUID p1;
    private UUID p2;
    private UUID otherProperty;
    private User accountant;
    private User manager;
    private User otherAdmin;
    private String receivableCode;

    @BeforeEach
    void setUp() {
        http = new CrossTenantHttp(port, orgRepo, userRepo, accountService, propertyAccountService, propertyService);
        tenantId = http.tenant("GLD-");
        Property a = http.property("Sample Tower A");
        Property b = http.property("Sample Tower B");
        p1 = a.getId();
        p2 = b.getId();
        UUID unitA = unit(a, "A-101");
        UUID unitB = unit(b, "B-201");
        Renter r = new Renter();
        r.setNameEn("Sample Tenant One");
        UUID renter = renterRepo.save(r).getId();
        // Before the range: the balance brought forward.
        tco(new Dimensions(p1, unitA, null, renter, null), LocalDate.of(2026, 8, 15), "400", "Contract August");
        tco(new Dimensions(p1, unitA, null, renter, null), LocalDate.of(2026, 9, 11), "1000", "Contract A");
        tco(new Dimensions(p2, unitB, null, renter, null), LocalDate.of(2026, 9, 12), "2000", "Contract B");
        // After the range: never in the file.
        tco(new Dimensions(p1, unitA, null, renter, null), LocalDate.of(2026, 10, 1), "999", "Contract October");
        accountant = http.user(tenantId, UserRole.ACCOUNTANT);
        manager = http.user(tenantId, UserRole.PROPERTY_MANAGER);

        UUID other = http.tenant("GLD-other-");
        Property o = http.property("Other Tower");
        otherProperty = o.getId();
        tco(new Dimensions(otherProperty, unit(o, "O-1"), null, null, null), LocalDate.of(2026, 9, 13), "777",
                "OTHER-ORGANISATION-LINE");
        otherAdmin = http.admin(other);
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

    private void tco(Dimensions dims, LocalDate date, String amount, String narration) {
        posting.post(PostingRequest.ofPairs(JournalDocType.TCO, date, narration, dims,
                JournalSourceType.LEASE, UUID.randomUUID(), null, List.of(
                        pair(dr(AccountRole.RENT_RECEIVABLE, new BigDecimal(amount)),
                                cr(AccountRole.ADVANCE_RENT, new BigDecimal(amount))))));
    }

    /**
     * {@link #BULK_ENTRIES} balanced two-line entries on tower A in September, written in two
     * set-based statements (PostingService would take minutes for 25,000 entries; the rows
     * are the same shape it writes).
     */
    private void bulk() {
        TenantContextHolder.setTenantId(tenantId);
        UUID receivable;
        UUID advance;
        try {
            receivable = resolver.resolve(AccountRole.RENT_RECEIVABLE, p1).getId();
            advance = resolver.resolve(AccountRole.ADVANCE_RENT, p1).getId();
        } finally {
            TenantContextHolder.clear();
        }
        receivableCode = jdbc.queryForObject("select code from accounts where id = ?", String.class, receivable);
        jdbc.update("""
                insert into journal_entries (id, tenant_id, entry_number, doc_type, entry_date, narration, property_id,
                                             source_type, status, posted_at, created_at)
                select gen_random_uuid(), ?, 'BULK-26/' || g, 'JV', date '2026-09-01' + (g % 30), 'Bulk ' || g, ?,
                       'MANUAL', 'POSTED', now(), now()
                from generate_series(1, ?) g
                """, tenantId, p1, BULK_ENTRIES);
        jdbc.update("""
                insert into journal_lines (id, tenant_id, journal_entry_id, line_no, account_id, debit, credit,
                                           contra_account_id, property_id, narration)
                select gen_random_uuid(), e.tenant_id, e.id, 1, ?, 10, 0, ?, e.property_id, e.narration
                from journal_entries e where e.tenant_id = ? and e.entry_number like 'BULK-%'
                union all
                select gen_random_uuid(), e.tenant_id, e.id, 2, ?, 0, 10, ?, e.property_id, e.narration
                from journal_entries e where e.tenant_id = ? and e.entry_number like 'BULK-%'
                """, receivable, advance, tenantId, advance, receivable, tenantId);
    }

    private ResponseEntity<byte[]> get(User caller, String path) {
        return http.request(caller, HttpMethod.GET, path).retrieve().onStatus(s -> true, (req, res) -> { })
                .toEntity(byte[].class);
    }

    private static List<String> lines(byte[] csv) {
        String body = new String(csv, StandardCharsets.UTF_8);
        if (body.startsWith("﻿")) body = body.substring(1);
        List<String> out = new ArrayList<>(List.of(body.split("\r\n")));
        out.removeIf(String::isEmpty);
        return out;
    }

    private long linesInJournal(String from, String to) {
        return jdbc.queryForObject("""
                select count(*) from journal_lines l join journal_entries e on e.id = l.journal_entry_id
                where l.tenant_id = ? and e.entry_date between ?::date and ?::date
                """, Long.class, tenantId, from, to);
    }

    @Test
    void everyLineOfARangeLargerThanTheOldCapsAndNothingElse() {
        bulk();
        long expected = linesInJournal(FROM, TO);
        assertThat(expected).isEqualTo(2L * BULK_ENTRIES + 4);   // + the two September TCOs

        // The General Ledger file of every account refuses this range: it is over its cap.
        assertThat(get(accountant, "/api/v1/finance/ledger.csv?from=" + FROM + "&to=" + TO).getStatusCode().value())
                .isIn(400, 422);

        ResponseEntity<byte[]> res = get(accountant, "/api/v1/finance/ledger/all.csv?from=" + FROM + "&to=" + TO);
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(res.getHeaders().getFirst("Content-Disposition")).contains("general-ledger-all-" + FROM + "-" + TO + ".csv");
        // The whole file was built before it was sent: its length is declared.
        assertThat(res.getHeaders().getContentLength()).isEqualTo(res.getBody().length);
        List<String> rows = lines(res.getBody());
        assertThat(rows.get(0)).startsWith("Account Code,Account Name,Doc Date,Doc No,Particular,Debit,Credit,Balance,Dr/Cr,Unit,Tower,Tenant,Narration");
        List<String> body = rows.subList(1, rows.size());
        List<String> brought = body.stream().filter(l -> l.contains("Balance brought forward")).toList();
        long accounts = jdbc.queryForObject("""
                select count(distinct l.account_id) from journal_lines l join journal_entries e on e.id = l.journal_entry_id
                where l.tenant_id = ? and e.entry_date between ?::date and ?::date
                """, Long.class, tenantId, FROM, TO);
        assertThat(brought).hasSize((int) accounts);             // one balance brought forward per account
        assertThat(body.size() - brought.size()).isEqualTo(expected);
        assertThat(body).noneMatch(l -> l.contains("OTHER-ORGANISATION-LINE") || l.contains("Other Tower"));
        assertThat(body).noneMatch(l -> l.contains("Contract October"));
        assertThat(body).anyMatch(l -> l.contains("Contract A") && l.contains("Sample Tower A") && l.contains("A-101")
                && l.contains("Sample Tenant One"));
        // The receivable runs from its balance brought forward to its balance at the end of the range.
        List<String> receivable = body.stream().filter(l -> l.startsWith(receivableCode + ",")).toList();
        BigDecimal closing = jdbc.queryForObject("""
                select sum(l.debit - l.credit) from journal_lines l join journal_entries e on e.id = l.journal_entry_id
                join accounts a on a.id = l.account_id
                where l.tenant_id = ? and a.code = ? and e.entry_date <= ?::date
                """, BigDecimal.class, tenantId, receivableCode, TO);
        assertThat(receivable.size()).isGreaterThan(BULK_ENTRIES);
        assertThat(receivable.get(0)).contains("Balance brought forward").contains("400.00");
        assertThat(receivable.get(receivable.size() - 1)).contains("," + closing.setScale(2).toPlainString() + ",Dr,");
    }

    @Test
    void thePropertyFilterAndTheXlsx() throws Exception {
        ResponseEntity<byte[]> res = get(accountant, "/api/v1/finance/ledger/all.xlsx?from=" + FROM + "&to=" + TO
                + "&propertyIds=" + p2);
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        List<List<String>> sheet = new ArrayList<>();
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(res.getBody()))) {
            Sheet s = wb.getSheetAt(0);
            DataFormatter f = new DataFormatter();
            for (Row row : s) {
                List<String> cells = new ArrayList<>();
                for (int i = 0; i < 13; i++) cells.add(row.getCell(i) == null ? "" : f.formatCellValue(row.getCell(i)));
                sheet.add(cells);
            }
        }
        assertThat(sheet.get(0)).containsExactly("Account Code", "Account Name", "Doc Date", "Doc No", "Particular",
                "Debit", "Credit", "Balance", "Dr/Cr", "Unit", "Tower", "Tenant", "Narration");
        // Tower B only: its contract on two accounts, each opened by its (zero) balance brought forward.
        List<List<String>> data = sheet.subList(1, sheet.size());
        assertThat(data).hasSize(4);
        assertThat(data.stream().filter(r -> r.get(3).startsWith("TCO"))).hasSize(2)
                .allSatisfy(r -> {
                    assertThat(r.get(10)).startsWith("Sample Tower B");
                    assertThat(r.get(9)).isEqualTo("B-201");
                    assertThat(r.get(2)).isEqualTo("12-09-2026");
                });
        assertThat(sheet.toString()).doesNotContain("Sample Tower A").doesNotContain("A-101");
    }

    /** The rows of an account whose name contains {@code name}, split on commas (no field here holds one). */
    private static List<String[]> rowsOf(List<String> body, String name) {
        return body.stream().map(l -> l.split(",", -1)).filter(c -> c[1].contains(name)).toList();
    }

    @Test
    void anAccountWithOnlyAnOpeningBalanceIsListedSoTheClosingsAddUp() {
        TenantContextHolder.setTenantId(tenantId);
        try {
            Property c = http.property("Sample Tower C");
            tco(new Dimensions(c.getId(), unit(c, "C-1"), null, null, null), LocalDate.of(2026, 8, 20), "250",
                    "Contract C August");
        } finally {
            TenantContextHolder.clear();
        }
        List<String> rows = lines(get(accountant, "/api/v1/finance/ledger/all.csv?from=" + FROM + "&to=" + TO).getBody());
        List<String> body = rows.subList(1, rows.size());
        // Tower C's receivable and advance rent moved only in August: one row each, the balance brought forward.
        List<String[]> c = rowsOf(body, "Sample Tower C");
        assertThat(c).hasSize(2).allSatisfy(r -> assertThat(r[4]).isEqualTo("Balance brought forward"));
        assertThat(c).anySatisfy(r -> {
            assertThat(r[1]).startsWith("Advance Rent");
            assertThat(r[7]).isEqualTo("-250.00");
            assertThat(r[8]).isEqualTo("Cr");
        });
        assertThat(c).anySatisfy(r -> {
            assertThat(r[1]).startsWith("Rent Receivable");
            assertThat(r[7]).isEqualTo("250.00");
            assertThat(r[8]).isEqualTo("Dr");
        });
        // Every account's closing balance (its last row) adds up to zero, as a trial balance does.
        java.util.Map<String, BigDecimal> closing = new java.util.LinkedHashMap<>();
        for (String l : body) {
            String[] r = l.split(",", -1);
            closing.put(r[0] + "|" + r[1], new BigDecimal(r[7]));
        }
        assertThat(closing.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo("0");
    }

    @Test
    void thePropertyFilterReadsTheAccountsPropertyWhenTheLineHasNone() {
        UUID advanceA;
        UUID receivable;
        TenantContextHolder.setTenantId(tenantId);
        try {
            advanceA = resolver.resolve(AccountRole.ADVANCE_RENT, p1).getId();
            receivable = resolver.resolve(AccountRole.RENT_RECEIVABLE, p1).getId();
        } finally {
            TenantContextHolder.clear();
        }
        // A September line with no property on tower A's own advance-rent account (as an import can leave one).
        UUID entry = UUID.randomUUID();
        jdbc.update("""
                insert into journal_entries (id, tenant_id, entry_number, doc_type, entry_date, narration,
                                             source_type, status, posted_at, created_at)
                values (?, ?, 'NOPROP-1', 'JV', date '2026-09-15', 'NO-PROPERTY-LINE', 'MANUAL', 'POSTED', now(), now())
                """, entry, tenantId);
        jdbc.update("""
                insert into journal_lines (id, tenant_id, journal_entry_id, line_no, account_id, debit, credit, narration)
                values (gen_random_uuid(), ?, ?, 1, ?, 70, 0, 'NO-PROPERTY-LINE'),
                       (gen_random_uuid(), ?, ?, 2, ?, 0, 70, 'NO-PROPERTY-LINE')
                """, tenantId, entry, advanceA, tenantId, entry, receivable);
        List<String> towerA = lines(get(accountant, "/api/v1/finance/ledger/all.csv?from=" + FROM + "&to=" + TO
                + "&propertyIds=" + p1).getBody());
        assertThat(rowsOf(towerA, "Sample Tower A")).anyMatch(r -> String.join(",", r).contains("NO-PROPERTY-LINE"));
        List<String> towerB = lines(get(accountant, "/api/v1/finance/ledger/all.csv?from=" + FROM + "&to=" + TO
                + "&propertyIds=" + p2).getBody());
        assertThat(towerB).noneMatch(l -> l.contains("NO-PROPERTY-LINE"));
    }

    @Test
    void scopedToTheOrganisationAndFinanceRoles() {
        String q = "?from=" + FROM + "&to=" + TO;
        // Another organisation sees none of these lines, only its own.
        List<String> theirs = lines(get(otherAdmin, "/api/v1/finance/ledger/all.csv" + q).getBody());
        assertThat(theirs).anyMatch(l -> l.contains("OTHER-ORGANISATION-LINE"));
        assertThat(theirs).noneMatch(l -> l.contains("Contract A") || l.contains("Sample Tower"));
        // Naming another organisation's property is a 404, not an empty file.
        assertThat(get(accountant, "/api/v1/finance/ledger/all.csv" + q + "&propertyIds=" + otherProperty)
                .getStatusCode().value()).isEqualTo(404);
        assertThat(get(manager, "/api/v1/finance/ledger/all.csv" + q + "&propertyIds=" + p1).getStatusCode().value())
                .isEqualTo(403);
        // The range is required and ordered.
        assertThat(get(accountant, "/api/v1/finance/ledger/all.csv?from=" + TO + "&to=" + FROM).getStatusCode().value())
                .isEqualTo(400);
        assertThat(get(accountant, "/api/v1/finance/ledger/all.csv?from=" + FROM).getStatusCode().value()).isEqualTo(400);
    }
}
