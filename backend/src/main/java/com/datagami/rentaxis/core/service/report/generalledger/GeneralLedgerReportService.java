package com.datagami.rentaxis.core.service.report.generalledger;

import com.datagami.rentaxis.api.dto.ledger.AccountLedgerDTO;
import com.datagami.rentaxis.api.dto.ledger.LedgerRowDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.service.ledger.LedgerQueryService;
import com.datagami.rentaxis.core.service.ledger.LedgerQueryService.LedgerFilter;
import com.datagami.rentaxis.core.service.report.grid.ExportFormat;
import com.datagami.rentaxis.core.service.report.grid.ReportCaps;
import com.datagami.rentaxis.core.service.report.grid.ReportFilter;
import com.datagami.rentaxis.core.service.report.grid.ReportLabels;
import com.datagami.rentaxis.core.service.report.grid.ReportMeta;
import com.datagami.rentaxis.core.service.report.tenantledger.TenantLedgerQueries;
import com.datagami.rentaxis.core.service.report.tenantledger.TenantLedgerQueries.NamedRef;
import com.datagami.rentaxis.core.util.Search;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The General Ledger as a file (client feedback of 27 Nov: "export to Excel"): the same ledgers the screen shows
 * ({@link LedgerQueryService#generalLedger}, same accounts, period, properties, unit, contract and "hide reversed
 * pairs"), with each row's unit, tower and tenant named, ready for {@link GeneralLedgerGrid}.
 *
 * <p>Finance roles only (the controller's {@code @PreAuthorize}); every read is bound to the caller's tenant, and a
 * property, unit, contract, tenant or account id from another organisation is a 404, never an empty report.</p>
 */
@Service
@Transactional(readOnly = true, timeout = 60, isolation = Isolation.REPEATABLE_READ)
public class GeneralLedgerReportService {

    private static final ZoneId DUBAI = ZoneId.of("Asia/Dubai");

    /** The report: its title band, the ledgers by account code, and the row names. */
    public record Result(ReportMeta meta, List<AccountLedgerDTO> ledgers, Map<UUID, String> units,
                         Map<UUID, String> properties, Map<UUID, String> renters) {
        public long totalRows() {
            return ledgers.stream().mapToLong(l -> l.rows().size()).sum();
        }
    }

    private final LedgerQueryService ledger;
    private final TenantLedgerQueries names;
    private final NamedParameterJdbcTemplate jdbc;
    private final ReportLabels labels;
    private final ReportCaps caps;
    private final Clock clock;

    public GeneralLedgerReportService(LedgerQueryService ledger, TenantLedgerQueries names,
                                      NamedParameterJdbcTemplate jdbc, ReportLabels labels, ReportCaps caps, Clock clock) {
        this.ledger = ledger;
        this.names = names;
        this.jdbc = jdbc;
        this.labels = labels;
        this.caps = caps;
        this.clock = clock;
    }

    /**
     * The whole report for a file. Over the format's row cap it is a 422; an account cut short by the ledger's own
     * row ceiling is refused too, since a file must never be silently short.
     */
    public Result export(List<UUID> accountIds, LedgerFilter filter, ExportFormat format, String lang, String generatedBy) {
        Objects.requireNonNull(filter, "filter");
        Objects.requireNonNull(format, "format");
        UUID t = Search.requireTenant();
        boolean ar = "ar".equals(ReportLabels.lang(lang));
        ReportLabels.Bound l = labels.bind(lang);
        List<UUID> accounts = accountIds == null ? List.of()
                : accountIds.stream().filter(Objects::nonNull).distinct().toList();
        if (accounts.size() > LedgerQueryService.MAX_ACCOUNTS) {
            throw new BusinessRuleViolationException("Pick up to " + LedgerQueryService.MAX_ACCOUNTS + " accounts at a time",
                    "ledger.tooManyAccounts", Map.of("max", LedgerQueryService.MAX_ACCOUNTS));
        }

        List<ReportFilter> filters = new ArrayList<>();
        if (!filter.properties().isEmpty()) {
            List<String> props = new ArrayList<>();
            for (UUID id : filter.properties()) {
                props.add(name(ar, names.property(t, id).orElseThrow(() -> new NotFoundException("Property not found"))));
            }
            filters.add(new ReportFilter("filter.property", String.join(", ", props)));
        }
        if (filter.unitId() != null) {
            String unit = unitNumbers(t, List.of(filter.unitId())).get(filter.unitId());
            if (unit == null) {
                throw new NotFoundException("Unit not found");
            }
            filters.add(new ReportFilter("filter.unit", unit));
        }
        if (!accounts.isEmpty()) {
            Map<UUID, NamedRef> found = names.accounts(t, accounts);
            if (!found.keySet().containsAll(accounts)) {
                throw new NotFoundException("Account not found");
            }
            filters.add(new ReportFilter("filter.accounts",
                    found.values().stream().map(a -> name(ar, a)).collect(Collectors.joining(", "))));
        }
        if (filter.renterId() != null) {
            filters.add(new ReportFilter("filter.tenant",
                    name(ar, names.renter(t, filter.renterId()).orElseThrow(() -> new NotFoundException("Tenant not found")))));
        }
        if (filter.leaseId() != null) {
            filters.add(new ReportFilter("filter.contract",
                    name(ar, names.lease(t, filter.leaseId()).orElseThrow(() -> new NotFoundException("Contract not found")))));
        }
        if (filter.hideReversed()) {
            filters.add(new ReportFilter("filter.hideReversed", l.get("report.yes")));
        }

        List<AccountLedgerDTO> ledgers = ledger.generalLedger(accounts, filter).stream()
                .sorted(Comparator.comparing(AccountLedgerDTO::accountCode, GeneralLedgerReportService::byCode))
                .toList();
        if (ledgers.stream().anyMatch(AccountLedgerDTO::truncated)) {
            throw new BusinessRuleViolationException(
                    "The ledger has more rows than one file can hold - narrow the period or pick fewer accounts");
        }
        long rows = ledgers.stream().mapToLong(x -> x.rows().size()).sum();
        caps.requireWithin(format, rows);

        // The period the ledgers actually cover (an omitted range is the month to date, as on screen).
        ReportMeta meta = new ReportMeta(GeneralLedgerGrid.KEY, "generalLedger.title", names.orgName(t).orElse(null),
                filters, filter.from() != null ? filter.from() : java.time.LocalDate.now(clock).withDayOfMonth(1),
                filter.to() != null ? filter.to() : java.time.LocalDate.now(clock), null,
                ZonedDateTime.now(clock).withZoneSameInstant(DUBAI), generatedBy, lang);

        List<LedgerRowDTO> all = ledgers.stream().flatMap(x -> x.rows().stream()).toList();
        return new Result(meta, ledgers,
                unitNumbers(t, all.stream().map(LedgerRowDTO::unitId).filter(Objects::nonNull).distinct().toList()),
                namesOf(t, "properties", all.stream().map(LedgerRowDTO::propertyId).filter(Objects::nonNull).distinct().toList(), ar),
                namesOf(t, "renters", all.stream().map(LedgerRowDTO::renterId).filter(Objects::nonNull).distinct().toList(), ar));
    }

    // ------------------------------------------------------------------

    /** Account codes compare numerically where they are numbers ("2-10" after "2-9"), as the screen sorts them. */
    static int byCode(String a, String b) {
        String[] x = a.split("(?<=\\D)(?=\\d)|(?<=\\d)(?=\\D)");
        String[] y = b.split("(?<=\\D)(?=\\d)|(?<=\\d)(?=\\D)");
        for (int i = 0; i < Math.min(x.length, y.length); i++) {
            int c;
            if (x[i].chars().allMatch(Character::isDigit) && y[i].chars().allMatch(Character::isDigit)
                    && !x[i].isEmpty() && !y[i].isEmpty()) {
                c = new java.math.BigInteger(x[i]).compareTo(new java.math.BigInteger(y[i]));
            } else {
                c = x[i].compareTo(y[i]);
            }
            if (c != 0) {
                return c;
            }
        }
        return Integer.compare(x.length, y.length);
    }

    private Map<UUID, String> unitNumbers(UUID t, Collection<UUID> ids) {
        Map<UUID, String> out = new HashMap<>();
        if (ids.isEmpty()) {
            return out;
        }
        jdbc.query("select id, unit_number from units where tenant_id = :t and id in (:ids)",
                new MapSqlParameterSource("t", t).addValue("ids", ids),
                rs -> { out.put(rs.getObject("id", UUID.class), rs.getString("unit_number")); });
        return out;
    }

    /** {@code table} is one of two constants (properties, renters), never caller input. */
    private Map<UUID, String> namesOf(UUID t, String table, Collection<UUID> ids, boolean ar) {
        Map<UUID, String> out = new HashMap<>();
        if (ids.isEmpty()) {
            return out;
        }
        if (!"properties".equals(table) && !"renters".equals(table)) {
            throw new IllegalArgumentException(table);
        }
        jdbc.query("select id, name_en, name_ar from " + table + " where tenant_id = :t and id in (:ids)",
                new MapSqlParameterSource("t", t).addValue("ids", ids),
                rs -> {
                    String en = rs.getString("name_en");
                    String arName = rs.getString("name_ar");
                    out.put(rs.getObject("id", UUID.class), ar && arName != null && !arName.isBlank() ? arName : en);
                });
        return out;
    }

    private static String name(boolean ar, NamedRef ref) {
        return ar && ref.nameAr() != null && !ref.nameAr().isBlank() ? ref.nameAr() : Objects.toString(ref.name(), "");
    }
}
