package com.datagami.rentaxis.core.service.aiformat;

import com.datagami.rentaxis.core.service.aiformat.FormattedOutput.Note;
import com.datagami.rentaxis.core.service.aiformat.FormattedOutput.NoteType;
import com.datagami.rentaxis.core.service.aiformat.FormattedOutput.Row;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Turns the facts the model mapped out of a building-handover file
 * ({@link AcquisitionSchema}: units, one row per let unit, the handed-over cheques with
 * their role) into the cut-over workbook the Finance → Import Batches upload posts as an
 * acquisition. Every accounting rule lives here, deterministically, never in the model:
 *
 * <ul>
 *   <li>one contract per let unit (a vacant row gets a unit and nothing else; two rows for
 *       one unit keep the one ending last); line 1 RENT, gross = the annual rent with the
 *       discount, if any, on DiscountAmount; line 2 SECURITY_DEPOSIT = the deposit;</li>
 *   <li>the effective cheques, per unit and per source sheet: the replacements alone when
 *       they add up to the originals, otherwise row by row the replacement where the row
 *       has one, else the original — never both;</li>
 *   <li>TT/transfer → TRANSFER, cash → CASH, anything else → PDC, all REGISTERED;</li>
 *   <li>one balancing row per contract for what the instruments do not cover: TRANSFER,
 *       CLEARED the day before the acquisition date, "Collected by the previous owner
 *       before the acquisition" — so the instruments equal the contract value, as the
 *       contract post requires, and the acquisition post settles that money against the
 *       vendor account.</li>
 * </ul>
 *
 * <p>Nothing is invented silently: a placeholder email or phone, a property name the AI
 * read from a title, a cheque without a number or date, blank routing/account numbers —
 * each is a yellow cell with its reason, and the rules applied are notes.</p>
 */
public final class CutoverAssembler {

    static final String PLACEHOLDER_PHONE = "+971500000000";
    static final String PLACEHOLDER_EMAIL_DOMAIN = "@placeholder.invalid";
    public static final String COLLECTED = "Collected by the previous owner before the acquisition";
    static final String MICR_MISSING = "Routing/account number not in the file: fill it in from the cheque before"
            + " it is deposited";
    private static final Pattern VACANT = Pattern.compile(
            "(?i)\\s*(vacant|empty|available|n/?a|nil|none|-+|—)\\s*");
    private static final Pattern EMIRATES_ID = Pattern.compile("784\\d{12}");

    private CutoverAssembler() {
    }

    /** A cell value and why it is highlighted (null = clean). */
    private record Cell(String value, String flag) {
        static final Cell EMPTY = new Cell("", null);

        boolean blank() {
            return value == null || value.isBlank();
        }
    }

    /** One intermediate row, read by column name. */
    private record In(Row row, TemplateSchema.SheetSpec spec) {
        Cell get(String column) {
            return spec.column(column).map(c -> {
                String v = row.values().length > c.index() ? row.values()[c.index()] : "";
                String f = row.flags().length > c.index() ? row.flags()[c.index()] : null;
                return new Cell(v == null ? "" : v.trim(), f);
            }).orElse(Cell.EMPTY);
        }

        String v(String column) {
            return get(column).value();
        }
    }

    /** One output row being built against a cut-over template sheet. */
    private static final class Out {
        final TemplateSchema.SheetSpec spec;
        final String[] values;
        final String[] flags;
        final String sourceSheet;
        final int sourceRow;

        Out(TemplateSchema.SheetSpec spec, String sourceSheet, int sourceRow) {
            this.spec = spec;
            int width = spec.columns().stream().mapToInt(TemplateSchema.ColumnSpec::index).max().orElse(-1) + 1;
            this.values = new String[width];
            this.flags = new String[width];
            Arrays.fill(values, "");
            this.sourceSheet = sourceSheet;
            this.sourceRow = sourceRow;
        }

        Out set(String column, String value) {
            return set(column, value, null);
        }

        Out set(String column, Cell cell) {
            return set(column, cell.value(), cell.flag());
        }

        Out set(String column, String value, String flag) {
            spec.column(column).ifPresent(c -> {
                values[c.index()] = value == null ? "" : value;
                if (flag != null) flags[c.index()] = flag;
            });
            return this;
        }

        Row row() {
            return new Row(values, flags, sourceSheet, sourceRow);
        }
    }

    private record Lease(In in, String propertyKey, String buildingKey, String unitKey, LocalDate start,
                         LocalDate end, BigDecimal gross, BigDecimal discount, BigDecimal deposit, String rentNote) {
        /** property|building|unit: two towers of one property may both have a flat 101. */
        String key() {
            return propertyKey + "|" + buildingKey + "|" + unitKey;
        }

        String propertyUnit() {
            return propertyKey + "|" + unitKey;
        }
    }

    private record Instrument(In in, String role, BigDecimal amount, LocalDate date) {
    }

    /**
     * @param mapped      the applier's rows on {@link AcquisitionSchema}'s sheets, and its notes
     * @param cutover     the cut-over template's schema
     * @param acquisition the acquisition (cut-off) date
     * @param dateSource  where the acquisition date came from, for the notes
     */
    public static FormattedOutput assemble(FormattedOutput mapped, TemplateSchema cutover, LocalDate acquisition,
                                           String dateSource) {
        TemplateSchema acq = AcquisitionSchema.schema();
        List<Note> notes = new ArrayList<>();
        for (Note n : mapped.notes()) {
            // Cell notes point at the intermediate sheets; the output's own cell notes follow below.
            if (n.type() != NoteType.CHECK_CELL) notes.add(n);
        }
        notes.add(new Note(NoteType.ASSUMPTION, null, null, null,
                "Acquisition (cut-off) date " + acquisition + ", " + dateSource
                        + ". Upload this workbook under Finance > Import Batches > Upload cut-over workbook and post"
                        + " it as an acquisition on that date."));

        Map<String, List<Row>> out = new LinkedHashMap<>();
        for (TemplateSchema.SheetSpec s : cutover.sheets()) out.put(s.name(), new ArrayList<>());

        // ---------------------------------------------------------------- properties
        TemplateSchema.SheetSpec propSpec = sheet(cutover, "Properties");
        Map<String, Out> properties = new LinkedHashMap<>();
        for (In p : rows(mapped, acq, AcquisitionSchema.PROPERTIES)) {
            Cell name = p.get("PropertyName");
            if (name.blank() || properties.containsKey(key(name.value()))) continue;
            Out o = new Out(propSpec, p.row().sourceSheet(), p.row().sourceRow());
            for (String c : List.of("PropertyName", "PropertyNameAr", "Emirate", "Address", "Type")) o.set(c, p.get(c));
            if (p.get("Type").blank()) o.set("Type", "RESIDENTIAL", "Not in the file: assumed residential; check it");
            if (p.get("Emirate").blank()) o.set("Emirate", "", PlanApplier.REQUIRED_BLANK);
            properties.put(key(name.value()), o);
        }

        // ---------------------------------------------------------------- units
        TemplateSchema.SheetSpec unitSpec = sheet(cutover, "Units");
        Map<String, Out> units = new LinkedHashMap<>();
        for (In u : rows(mapped, acq, AcquisitionSchema.UNITS)) {
            Cell prop = u.get("PropertyName");
            Cell unit = u.get("UnitNumber");
            if (unit.blank()) continue;
            String k = key(prop.value()) + "|" + unitKey(u.v("BuildingName")) + "|" + unitKey(unit.value());
            if (units.containsKey(k)) {
                notes.add(new Note(NoteType.MERGED_ROWS, "Units", null, "UnitNumber", "Unit " + unit.value()
                        + " of " + prop.value() + " is listed twice ('" + u.row().sourceSheet() + "' row "
                        + u.row().sourceRow() + "); kept the first"));
                continue;
            }
            Out o = new Out(unitSpec, u.row().sourceSheet(), u.row().sourceRow());
            for (String c : List.of("PropertyName", "BuildingName", "UnitNumber", "UnitType", "Size", "AreaUnit",
                    "ExpectedRent", "DewaPremiseNo")) {
                o.set(c, u.get(c));
            }
            units.put(k, o);
            ensureProperty(properties, propSpec, prop, u);
        }

        // ---------------------------------------------------------------- leases
        Map<String, Lease> leases = new LinkedHashMap<>(); // property|unit -> the lease kept
        int vacant = 0;
        for (In l : rows(mapped, acq, AcquisitionSchema.LEASES)) {
            String unit = l.v("UnitNumber");
            String tenant = l.v("TenantName");
            if (unit.isBlank()) continue;
            if (tenant.isBlank() || VACANT.matcher(tenant).matches()) {
                vacant++;
                continue;
            }
            String where = "'" + l.row().sourceSheet() + "' row " + l.row().sourceRow() + " (unit " + unit + ")";
            LocalDate start = date(l.v("StartDate"));
            LocalDate end = date(l.v("EndDate"));
            if (start == null || end == null || end.isBefore(start)) {
                notes.add(new Note(NoteType.UNPLACED_ROW, l.row().sourceSheet(), l.row().sourceRow(), null,
                        "No contract made for " + where + ": its start and end dates could not be read"));
                continue;
            }
            if (end.isBefore(acquisition)) {
                // The acquisition post refuses a tenancy that ended before it: not a running
                // tenancy of the building, whatever the previous owner still has to collect.
                notes.add(new Note(NoteType.UNPLACED_ROW, l.row().sourceSheet(), l.row().sourceRow(), null,
                        "No contract made for " + where + ": it ended on " + end + ", before the acquisition on "
                                + acquisition + ", so it is not a running tenancy. Settle anything still owed on it"
                                + " with the previous owner; renew it in the app if the tenant stays"));
                continue;
            }
            BigDecimal annual = money(l.v("AnnualRent"));
            BigDecimal discount = money(l.v("Discount"));
            BigDecimal net = money(l.v("NetAnnualRent"));
            BigDecimal gross = annual;
            String rentNote = null;
            if (discount != null && discount.signum() < 0) discount = discount.negate();
            if (gross == null && net != null) {
                gross = net;
                discount = null;
            } else if (gross != null && net != null) {
                BigDecimal expected = gross.subtract(discount == null ? BigDecimal.ZERO : discount);
                if (expected.subtract(net).abs().compareTo(new BigDecimal("0.01")) > 0) {
                    long term = ChronoUnit.DAYS.between(start, end) + 1;
                    gross = net.multiply(BigDecimal.valueOf(term))
                            .divide(BigDecimal.valueOf(365), 2, RoundingMode.HALF_UP);
                    discount = null;
                    rentNote = "Rent " + plain(annual) + " less discount " + plain(l.v("Discount"))
                            + " is not the net rent " + plain(net) + "; contract value = net rent x " + term
                            + " days / 365 = " + plain(gross);
                }
            }
            if (gross == null || gross.signum() <= 0) {
                notes.add(new Note(NoteType.UNPLACED_ROW, l.row().sourceSheet(), l.row().sourceRow(), null,
                        "No contract made for " + where + ": its rent could not be read"));
                continue;
            }
            BigDecimal deposit = money(l.v("Deposit"));
            Lease lease = new Lease(l, key(l.v("PropertyName")), unitKey(l.v("BuildingName")), unitKey(unit), start,
                    end, gross, discount == null ? BigDecimal.ZERO : discount,
                    deposit == null ? BigDecimal.ZERO : deposit, rentNote);
            String k = lease.key();
            Lease before = leases.get(k);
            if (before != null) {
                Lease keep = lease.end().isAfter(before.end()) ? lease : before;
                Lease drop = keep == lease ? before : lease;
                notes.add(new Note(NoteType.MERGED_ROWS, drop.in().row().sourceSheet(), drop.in().row().sourceRow(),
                        null, "Unit " + unit + " has two contract rows; the import takes one contract per unit, so"
                        + " the one ending " + keep.end() + " ('" + keep.in().row().sourceSheet() + "' row "
                        + keep.in().row().sourceRow() + ") was kept and this one (ending " + drop.end()
                        + ") was not imported"));
                leases.put(k, keep);
            } else {
                leases.put(k, lease);
            }
            ensureProperty(properties, propSpec, l.get("PropertyName"), l);
        }
        // A let unit the unit list does not have (it was on another sheet, or the AI skipped it)
        // still needs its Units row, or the contract has nothing to point at.
        Set<String> unitsByPropertyAndNumber = new HashSet<>();
        for (String k : units.keySet()) {
            String[] parts = k.split("\\|", -1);
            unitsByPropertyAndNumber.add(parts[0] + "|" + parts[2]);
        }
        for (Lease lease : leases.values()) {
            // A lease naming its building needs that building's unit; one naming none, any unit of that number.
            boolean missing = lease.buildingKey().isEmpty()
                    ? !unitsByPropertyAndNumber.contains(lease.propertyUnit())
                    : !units.containsKey(lease.key());
            if (missing) {
                unitsByPropertyAndNumber.add(lease.propertyUnit());
                In l = lease.in();
                Out o = new Out(unitSpec, l.row().sourceSheet(), l.row().sourceRow())
                        .set("PropertyName", l.get("PropertyName")).set("BuildingName", l.get("BuildingName"))
                        .set("UnitNumber", l.get("UnitNumber"))
                        .set("ExpectedRent", plain(lease.gross()));
                units.put(lease.key(), o);
            }
        }
        if (vacant > 0) {
            notes.add(new Note(NoteType.INFO, null, null, null, vacant + " vacant unit row"
                    + (vacant == 1 ? "" : "s") + " became units without a contract"));
        }

        // ---------------------------------------------------------------- instruments
        Map<String, List<Instrument>> bySheetUnit = new LinkedHashMap<>();
        for (In i : rows(mapped, acq, AcquisitionSchema.INSTRUMENTS)) {
            String unit = i.v("UnitNumber");
            BigDecimal amount = money(i.v("Amount"));
            if (unit.isBlank() || amount == null || amount.signum() <= 0) continue;
            String role = i.v("Role").toUpperCase(Locale.ROOT).contains("REPL")
                    ? AcquisitionSchema.ROLE_REPLACEMENT : AcquisitionSchema.ROLE_ORIGINAL;
            String k = i.row().sourceSheet() + "|" + key(i.v("PropertyName")) + "|" + unitKey(i.v("BuildingName"))
                    + "|" + unitKey(unit);
            bySheetUnit.computeIfAbsent(k, x -> new ArrayList<>())
                    .add(new Instrument(i, role, amount, date(i.v("ChequeDate"))));
        }
        Map<String, List<Instrument>> effective = new LinkedHashMap<>(); // property|building|unit -> instruments
        int superseded = 0, replacementOnly = 0, rowAligned = 0;
        for (Map.Entry<String, List<Instrument>> e : bySheetUnit.entrySet()) {
            List<Instrument> all = e.getValue();
            List<Instrument> originals = all.stream().filter(x -> x.role().equals(AcquisitionSchema.ROLE_ORIGINAL)).toList();
            List<Instrument> replacements = all.stream().filter(x -> !x.role().equals(AcquisitionSchema.ROLE_ORIGINAL)).toList();
            List<Instrument> keep;
            if (replacements.isEmpty()) {
                keep = originals;
            } else if (sum(replacements).subtract(sum(originals)).abs().compareTo(new BigDecimal("0.005")) < 0) {
                keep = replacements;
                superseded += originals.size();
                replacementOnly++;
            } else {
                Set<Integer> rowsWithReplacement = new HashSet<>();
                for (Instrument r : replacements) rowsWithReplacement.add(r.in().row().sourceRow());
                keep = new ArrayList<>(replacements);
                for (Instrument o : originals) {
                    if (rowsWithReplacement.contains(o.in().row().sourceRow())) superseded++;
                    else keep.add(o);
                }
                rowAligned++;
            }
            String[] parts = e.getKey().split("\\|", -1);
            effective.computeIfAbsent(parts[1] + "|" + parts[2] + "|" + parts[3], x -> new ArrayList<>()).addAll(keep);
        }
        if (superseded > 0) {
            notes.add(new Note(NoteType.ASSUMPTION, null, null, null, "Replaced cheques: per unit and PDC sheet,"
                    + " the replacement cheques alone when they add up to the originals (" + replacementOnly
                    + " unit" + (replacementOnly == 1 ? "" : "s") + "), otherwise row by row the replacement"
                    + " instead of the original on its row (" + rowAligned + " unit" + (rowAligned == 1 ? "" : "s")
                    + "). " + superseded + " original cheque" + (superseded == 1 ? " was" : "s were")
                    + " superseded and not imported, so nothing is counted twice."));
        }

        // ---------------------------------------------------------------- renters, contracts, cheques
        TemplateSchema.SheetSpec renterSpec = sheet(cutover, "Renters");
        TemplateSchema.SheetSpec contractSpec = sheet(cutover, "Contracts");
        TemplateSchema.SheetSpec chequeSpec = sheet(cutover, "Cheques");
        Map<String, String> prefixes = prefixes(leases.values());
        Map<String, Out> renters = new LinkedHashMap<>();
        Set<String> contractNumbers = new HashSet<>();
        int balancing = 0;
        BigDecimal balancingTotal = BigDecimal.ZERO;
        int micrBlank = 0;
        List<Row> contracts = out.get(contractSpec.name());
        List<Row> cheques = out.get(chequeSpec.name());
        LocalDate dayBefore = acquisition.minusDays(1);
        // Flat numbers that repeat across buildings of one property: their contracts say
        // which building, and a cheque row that does not say is not guessed at.
        Map<String, Integer> leasesPerPropertyUnit = new HashMap<>();
        for (Lease lease : leases.values()) leasesPerPropertyUnit.merge(lease.propertyUnit(), 1, Integer::sum);
        Set<String> sharedFlatNumbers = new HashSet<>();
        for (Map.Entry<String, Integer> e : leasesPerPropertyUnit.entrySet()) {
            if (e.getValue() > 1) sharedFlatNumbers.add(e.getKey());
        }
        Set<String> commercialProperties = new java.util.TreeSet<>();
        for (Lease lease : leases.values()) {
            In l = lease.in();
            String unit = l.v("UnitNumber");
            String cn = l.v("ContractNumber");
            if (cn.isBlank() || contractNumbers.contains(cn.toUpperCase(Locale.ROOT))) {
                String building = sharedFlatNumbers.contains(lease.propertyUnit())
                        ? l.v("BuildingName").replaceAll("[^A-Za-z0-9]", "").toUpperCase(Locale.ROOT) : "";
                cn = prefixes.get(lease.propertyKey()) + (building.isEmpty() ? "" : "-" + building) + "-"
                        + unit.replaceAll("[^A-Za-z0-9-]", "").toUpperCase(Locale.ROOT);
                String base = cn;
                for (int n = 2; contractNumbers.contains(cn.toUpperCase(Locale.ROOT)); n++) cn = base + "-" + n;
            }
            contractNumbers.add(cn.toUpperCase(Locale.ROOT));
            String sheetName = l.row().sourceSheet();
            int srcRow = l.row().sourceRow();

            // Renter.
            Cell email = email(l.get("Email"));
            if (email.blank()) {
                email = new Cell(cn.toLowerCase(Locale.ROOT) + PLACEHOLDER_EMAIL_DOMAIN,
                        "No email in the file: a placeholder; replace it with the renter's email");
            }
            Out renter = renters.get(email.value().toLowerCase(Locale.ROOT));
            if (renter == null) {
                Cell phone = phone(l.get("Phone"));
                if (phone.blank()) phone = new Cell(PLACEHOLDER_PHONE, "No phone in the file: a placeholder; replace it");
                renter = new Out(renterSpec, sheetName, srcRow)
                        .set("Name", l.get("TenantName")).set("NameAr", l.get("TenantNameAr"))
                        .set("Email", email).set("Phone", phone);
                renters.put(email.value().toLowerCase(Locale.ROOT), renter);
            } else {
                String had = renter.values[renterSpec.column("Name").orElseThrow().index()];
                if (!had.equalsIgnoreCase(l.v("TenantName"))) {
                    notes.add(new Note(NoteType.MERGED_ROWS, "Renters", null, "Email", "Units with different"
                            + " tenant names share the email " + email.value() + "; they are one renter in the import"
                            + " (" + had + ")"));
                }
            }
            String eid = l.v("EmiratesId").replaceAll("[\\s-]", "");
            if (!eid.isBlank()) {
                notes.add(new Note(NoteType.INFO, sheetName, srcRow, "EmiratesId", "Emirates ID of "
                        + l.v("TenantName") + " (contract " + cn + "): " + l.v("EmiratesId")
                        + (EMIRATES_ID.matcher(eid).matches() ? "" : " (does not look like an Emirates ID)")
                        + ". The cut-over workbook has no column for it; add it to the renter's record after import."));
            }

            // Contract lines. VAT: the file never says, so false; on a commercial or mixed
            // property, or a shop or office, that is flagged for the user to decide.
            String start = lease.start().toString();
            String vatFlag = null;
            String propertyType = value(properties.get(lease.propertyKey()), "Type");
            String unitType = value(units.get(lease.key()), "UnitType");
            if (propertyType.equals("COMMERCIAL") || propertyType.equals("MIXED")
                    || unitType.equals("RETAIL") || unitType.equals("OFFICE")) {
                vatFlag = "The file does not say whether VAT applies; a " + (unitType.equals("RETAIL")
                        || unitType.equals("OFFICE") ? unitType.toLowerCase(Locale.ROOT) + " unit" : propertyType
                        .toLowerCase(Locale.ROOT) + " property") + "'s rent usually carries 5% VAT: set true if it does";
                commercialProperties.add(l.v("PropertyName"));
            }
            Out rent = new Out(contractSpec, sheetName, srcRow)
                    .set("ContractNumber", cn).set("EjariNumber", l.get("EjariNumber"))
                    .set("PropertyName", l.get("PropertyName")).set("BuildingName", l.get("BuildingName"))
                    .set("UnitNumber", l.get("UnitNumber")).set("RenterEmail", email)
                    .set("ContractDate", start).set("StartDate", start, l.get("StartDate").flag())
                    .set("EndDate", lease.end().toString(), l.get("EndDate").flag())
                    .set("LineNo", "1").set("ChargeTypeCode", "RENT")
                    .set("GrossAmount", plain(lease.gross()), lease.rentNote() != null ? lease.rentNote()
                            : l.get("AnnualRent").flag())
                    .set("DiscountAmount", plain(lease.discount())).set("VatApplicable", "false", vatFlag)
                    .set("Narration", "Annual rent");
            contracts.add(rent.row());
            if (lease.deposit().signum() > 0) {
                contracts.add(new Out(contractSpec, sheetName, srcRow)
                        .set("ContractNumber", cn).set("LineNo", "2").set("ChargeTypeCode", "SECURITY_DEPOSIT")
                        .set("GrossAmount", plain(lease.deposit()), l.get("Deposit").flag())
                        .set("DiscountAmount", "0").set("VatApplicable", "false")
                        .set("Narration", "Security deposit").row());
            }

            // Cheques.
            List<Instrument> mine = new ArrayList<>();
            List<Instrument> own = effective.remove(lease.key());
            if (own != null) mine.addAll(own);
            if (!lease.buildingKey().isEmpty() && !sharedFlatNumbers.contains(lease.propertyUnit())) {
                // Cheque rows that name no building belong to the only contract of that flat number.
                List<Instrument> unnamed = effective.remove(lease.propertyKey() + "||" + lease.unitKey());
                if (unnamed != null) mine.addAll(unnamed);
            }
            if (lease.buildingKey().isEmpty() && !sharedFlatNumbers.contains(lease.propertyUnit())) {
                // The other way round: the cheque rows name a building, the contract row does
                // not. The only contract of that flat number in the property is theirs.
                List<String> named = effective.keySet().stream().filter(k -> {
                    String[] parts = k.split("\\|", -1);
                    return parts[0].equals(lease.propertyKey()) && !parts[1].isEmpty()
                            && parts[2].equals(lease.unitKey());
                }).toList();
                for (String k : named) mine.addAll(effective.remove(k));
            }
            mine.sort(Comparator.comparing((Instrument x) -> x.date() == null ? LocalDate.MAX : x.date()));
            BigDecimal total = lease.gross().subtract(lease.discount()).add(lease.deposit());
            BigDecimal covered = BigDecimal.ZERO;
            Set<String> numbers = new HashSet<>();
            int seq = 0;
            for (Instrument x : mine) {
                seq++;
                In i = x.in();
                String mode = mode(i.v("Mode"), i.v("ChequeNumber"), i.v("Bank"));
                Out c = new Out(chequeSpec, i.row().sourceSheet(), i.row().sourceRow())
                        .set("ContractNumber", cn).set("SeqNo", String.valueOf(seq)).set("PostingDate", start)
                        .set("Amount", plain(x.amount()), i.get("Amount").flag())
                        .set("Mode", mode).set("Status", "REGISTERED");
                if (x.date() != null) {
                    c.set("ChequeDate", x.date().toString(), i.get("ChequeDate").flag());
                } else {
                    c.set("ChequeDate", acquisition.toString(), "No date in the file for this cheque: dated the"
                            + " acquisition day; correct it");
                }
                String no = i.v("ChequeNumber");
                if ("PDC".equals(mode)) {
                    if (no.isBlank()) {
                        c.set("ChequeNumber", "UNKNOWN-" + seq, "No cheque number in the file: fill it in");
                    } else if (!numbers.add(no.toUpperCase(Locale.ROOT))) {
                        c.set("ChequeNumber", no + "-" + seq, "Cheque number " + no + " appears twice for this"
                                + " contract; renamed so the import accepts it; check the cheque");
                    } else {
                        c.set("ChequeNumber", i.get("ChequeNumber"));
                    }
                    c.set("PayeeBank", i.get("Bank"));
                    c.set("Narration", "Instalment " + seq);
                    c.set("RoutingNo", "", MICR_MISSING).set("AccountNo", "", MICR_MISSING);
                    micrBlank++;
                } else {
                    c.set("Narration", "Instalment " + seq + " (" + mode.toLowerCase(Locale.ROOT)
                            + (no.isBlank() ? "" : " " + no) + ")");
                }
                cheques.add(c.row());
                covered = covered.add(x.amount());
            }
            BigDecimal rest = total.subtract(covered);
            if (rest.compareTo(new BigDecimal("0.005")) > 0) {
                seq++;
                String balancingFlag;
                if (!lease.start().isBefore(acquisition)) {
                    balancingFlag = TemplateWorkbookWriter.CHECK_FIRST + "the contract starts on " + lease.start()
                            + ", on or after the acquisition, yet " + plain(rest) + " of its rent + deposit is taken"
                            + " as collected by the previous owner. Confirm they collected it, or enter the cheques";
                } else if (covered.signum() == 0) {
                    balancingFlag = TemplateWorkbookWriter.CHECK_FIRST + "no handed-over cheque covers any of this"
                            + " contract: the whole rent + deposit (" + plain(rest) + ") is taken as collected by the"
                            + " previous owner. Confirm it against their statement";
                } else {
                    balancingFlag = "Rent + deposit (" + plain(total) + ") less the handed-over cheques ("
                            + plain(covered) + "), taken as collected by the previous owner before the acquisition."
                            + " Confirm it against their statement";
                }
                cheques.add(new Out(chequeSpec, sheetName, srcRow)
                        .set("ContractNumber", cn).set("SeqNo", String.valueOf(seq)).set("PostingDate", start)
                        .set("ChequeDate", dayBefore.toString()).set("Amount", plain(rest), balancingFlag)
                        .set("Narration", COLLECTED).set("Mode", "TRANSFER").set("Status", "CLEARED")
                        .set("ClearedDate", dayBefore.toString()).row());
                balancing++;
                balancingTotal = balancingTotal.add(rest);
            } else if (rest.compareTo(new BigDecimal("-0.005")) < 0) {
                notes.add(new Note(NoteType.CHECK_CELL, sheetName, srcRow, null, "Contract " + cn + ": the cheques ("
                        + plain(covered) + ") are more than rent + deposit (" + plain(total) + ") by "
                        + plain(rest.negate()) + "; the import will refuse it until the cheques or the contract are"
                        + " corrected"));
            }
        }
        for (Map.Entry<String, List<Instrument>> e : effective.entrySet()) {
            List<Instrument> left = e.getValue();
            if (left.isEmpty()) continue;
            In first = left.get(0).in();
            String[] parts = e.getKey().split("\\|", -1);
            String why = parts[1].isEmpty() && sharedFlatNumbers.contains(parts[0] + "|" + parts[2])
                    ? "unit " + first.v("UnitNumber") + " is in more than one building of " + first.v("PropertyName")
                    + " and these cheque rows do not say which; add them to the right contract by hand"
                    : "the unit has no running contract in the file";
            notes.add(new Note(NoteType.UNPLACED_ROW, first.row().sourceSheet(), first.row().sourceRow(), null,
                    left.size() + " cheque" + (left.size() == 1 ? "" : "s") + " (" + plain(sum(left)) + ") for unit "
                            + first.v("UnitNumber") + " were not imported: " + why));
        }
        notes.add(new Note(NoteType.ASSUMPTION, null, null, null, "Contracts: one per let unit; line 1 RENT is the"
                + " annual rent (any discount on DiscountAmount), line 2 SECURITY_DEPOSIT the deposit. Cheques are"
                + " REGISTERED; TT/transfer became TRANSFER, cash CASH, the rest PDC."));
        if (balancing > 0) {
            notes.add(new Note(NoteType.ASSUMPTION, null, null, null, balancing + " contract"
                    + (balancing == 1 ? "" : "s") + " got one TRANSFER row, CLEARED on " + dayBefore + ", for the part"
                    + " of rent + deposit no handed-over cheque covers (" + plain(balancingTotal) + " in all): \""
                    + COLLECTED + "\". The acquisition post settles it against the previous owner's account."));
        }
        if (!commercialProperties.isEmpty()) {
            notes.add(new Note(NoteType.ASSUMPTION, null, null, null, "VAT: the file does not say whether the rent of "
                    + String.join(", ", commercialProperties) + " carries VAT, so VatApplicable was set false and"
                    + " flagged on every commercial contract. Check VAT on each before importing: a contract posted"
                    + " without it has to be corrected by hand."));
        }
        if (micrBlank > 0) {
            notes.add(new Note(NoteType.ASSUMPTION, null, null, null, micrBlank + " cheque"
                    + (micrBlank == 1 ? " has" : "s have") + " no routing/account number in the file: imported"
                    + " without them and marked; fill them in before depositing."));
        }

        out.get(propSpec.name()).addAll(properties.values().stream().map(Out::row).toList());
        out.get(unitSpec.name()).addAll(units.values().stream().map(Out::row).toList());
        out.get(renterSpec.name()).addAll(renters.values().stream().map(Out::row).toList());

        List<Note> cellNotes = new ArrayList<>();
        for (TemplateSchema.SheetSpec s : cutover.sheets()) {
            List<Row> rows = out.get(s.name());
            for (int r = 0; r < rows.size(); r++) {
                Row row = rows.get(r);
                for (TemplateSchema.ColumnSpec c : s.columns()) {
                    String flag = c.index() < row.flags().length ? row.flags()[c.index()] : null;
                    if (flag != null) {
                        cellNotes.add(new Note(NoteType.CHECK_CELL, s.name(), r + 2, c.name(),
                                flag + " (from '" + row.sourceSheet() + "' row " + row.sourceRow() + ")"));
                    }
                }
            }
        }
        return new FormattedOutput(out, capped(notes, cellNotes));
    }

    // ------------------------------------------------------------------ helpers

    /** An output row's value in a column, upper-cased; "" when there is no row or no such column. */
    private static String value(Out o, String column) {
        if (o == null) return "";
        return o.spec.column(column).map(c -> o.values[c.index()]).orElse("").trim().toUpperCase(Locale.ROOT);
    }

    /** The notes to {@link PlanApplier#MAX_NOTES}, the highlighted cells' to {@link PlanApplier#MAX_CELL_NOTES}. */
    private static List<Note> capped(List<Note> notes, List<Note> cellNotes) {
        int n = Math.min(notes.size(), PlanApplier.MAX_NOTES);
        int c = Math.min(cellNotes.size(), PlanApplier.MAX_CELL_NOTES);
        return PlanApplier.Notes.finish(notes.subList(0, n), notes.size() - n, cellNotes.subList(0, c),
                cellNotes.size() - c);
    }

    private static void ensureProperty(Map<String, Out> properties, TemplateSchema.SheetSpec spec, Cell name, In from) {
        if (name.blank() || properties.containsKey(key(name.value()))) return;
        properties.put(key(name.value()), new Out(spec, from.row().sourceSheet(), from.row().sourceRow())
                .set("PropertyName", name)
                .set("Emirate", "", PlanApplier.REQUIRED_BLANK)
                .set("Type", "RESIDENTIAL", "Not in the file: assumed residential; check it"));
    }

    private static TemplateSchema.SheetSpec sheet(TemplateSchema schema, String name) {
        return schema.sheet(name).orElseThrow(() -> new IllegalStateException("The cut-over template has no " + name
                + " sheet"));
    }

    private static List<In> rows(FormattedOutput mapped, TemplateSchema acq, String sheet) {
        TemplateSchema.SheetSpec spec = acq.sheet(sheet).orElseThrow();
        return mapped.rowsBySheet().getOrDefault(sheet, List.of()).stream().map(r -> new In(r, spec)).toList();
    }

    static String key(String s) {
        return s == null ? "" : s.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    /** "101", "101.0" and " 101 " are one flat. */
    static String unitKey(String s) {
        String k = s == null ? "" : s.trim().toUpperCase(Locale.ROOT);
        return k.matches("\\d+\\.0+") ? k.substring(0, k.indexOf('.')) : k;
    }

    static LocalDate date(String v) {
        if (v == null || v.isBlank()) return null;
        // The applier writes DD/MM/YYYY (15 Dec 2026): read it day-first, as the importer will.
        LocalDate read = com.datagami.rentaxis.core.service.SheetCells.parseDateOrNull(v);
        if (read != null) return read;
        try {
            return LocalDate.parse(v.trim());
        } catch (DateTimeParseException e) {
            ValueTransforms.Result r = ValueTransforms.date(v, MappingPlan.DateOrder.AUTO);
            if (r.problem() != null) return null;
            try {
                return LocalDate.parse(r.value());
            } catch (DateTimeParseException e2) {
                return null;
            }
        }
    }

    static BigDecimal money(String v) {
        if (v == null || v.isBlank()) return null;
        ValueTransforms.Result r = ValueTransforms.amount(v);
        if (r.problem() != null || r.value().isBlank()) return null;
        try {
            return new BigDecimal(r.value()).setScale(2, RoundingMode.HALF_UP);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String plain(BigDecimal v) {
        return v == null ? "" : v.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    private static String plain(String v) {
        BigDecimal m = money(v);
        return m == null ? "0" : plain(m);
    }

    private static BigDecimal sum(List<Instrument> xs) {
        BigDecimal s = BigDecimal.ZERO;
        for (Instrument x : xs) s = s.add(x.amount());
        return s;
    }

    /** The first token that is an email ("a@x.com / b@y.com" → a@x.com). */
    static Cell email(Cell in) {
        if (in.blank()) return Cell.EMPTY;
        for (String t : in.value().split("[\\s/;,]+")) {
            if (t.contains("@")) {
                ValueTransforms.Result r = ValueTransforms.email(t);
                return r.problem() == null ? new Cell(r.value(), in.flag())
                        : new Cell(t, r.problem());
            }
        }
        return new Cell(in.value(), "\"" + in.value() + "\" is not an email address");
    }

    /** UAE numbers as +971…; the first of several. */
    static Cell phone(Cell in) {
        if (in.blank() || in.value().equals("0")) return Cell.EMPTY;
        String first = in.value().split("[/\\n,;]")[0];
        String d = first.replaceAll("\\D", "");
        if (d.isEmpty()) return Cell.EMPTY;
        if (d.startsWith("00971")) d = d.substring(2);
        String out;
        if (d.startsWith("971")) out = "+" + d;
        else if (d.startsWith("0")) out = "+971" + d.substring(1);
        else if (d.length() == 9 && d.charAt(0) == '5') out = "+971" + d;
        else out = "+" + d;
        return new Cell(out, in.flag());
    }

    /** PDC, TRANSFER or CASH, from what the file says about how it was paid. */
    static String mode(String mode, String number, String bank) {
        String s = (mode + " " + number + " " + bank).trim().toUpperCase(Locale.ROOT);
        if (s.contains("CASH")) return "CASH";
        // "DUE": not yet paid, by transfer (the previous owner's sheets write it in the cheque column).
        if (s.startsWith("TT") || s.contains(" TT") || s.contains("TRANSFER") || s.matches("(.*\\W)?DUE(\\W.*)?")) {
            return "TRANSFER";
        }
        return "PDC";
    }

    /**
     * A short, distinct contract-number prefix per property: the initial of each word, a word
     * with digits whole ("Palm Crest 6" → PC6). Two properties with the same initials get -2, -3.
     */
    static Map<String, String> prefixes(java.util.Collection<Lease> leases) {
        Map<String, String> out = new LinkedHashMap<>();
        Map<String, Integer> used = new HashMap<>();
        for (Lease l : leases) {
            if (out.containsKey(l.propertyKey())) continue;
            StringBuilder sb = new StringBuilder();
            for (String w : l.propertyKey().split("[^\\p{Alnum}]+")) {
                if (w.isEmpty()) continue;
                if (w.chars().anyMatch(Character::isDigit)) sb.append(w.replaceAll("[^A-Za-z0-9]", ""));
                else if (Character.isLetter(w.charAt(0)) && w.charAt(0) < 128) sb.append(w.charAt(0));
            }
            String p = sb.isEmpty() ? "C" : sb.toString().toUpperCase(Locale.ROOT);
            if (p.length() > 12) p = p.substring(0, 12);
            int n = used.merge(p, 1, Integer::sum);
            out.put(l.propertyKey(), n == 1 ? p : p + "-" + n);
        }
        return out;
    }
}
