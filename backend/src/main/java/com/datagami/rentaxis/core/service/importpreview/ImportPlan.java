package com.datagami.rentaxis.core.service.importpreview;

import com.datagami.rentaxis.api.dto.ImportErrorDTO;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * What approving an import will do, row by row (ruling 10 Dec 2026: a dry run for every
 * import). Built by the import's planner from the file and the database as they are, and
 * merged with the validator's errors and warnings: a row an error names becomes
 * {@link Action#ERROR}, and any error blocks Approve; a warning is shown and does not.
 *
 * <p>The plan writes nothing. Its {@link #fingerprint fingerprint} — the file's bytes and
 * every row's structure: action, target, state and differences, never the wording — is
 * what Approve compares against a fresh plan of the same bytes: a database that changed
 * in a way the import would notice changes the plan, and Approve refuses.</p>
 */
public final class ImportPlan {

    /** What the import does with one row's thing. */
    public enum Kind { PROPERTY, BUILDING, UNIT, RENTER, CONTRACT, CHEQUE, PARKING }

    public enum Action { CREATE, REUSE, SKIP, ERROR }

    // 15 Dec 2026: what a reused row says, as the v1 validator's warning and as the
    // preview row's reason, word for word (so the row shows it once). A client read
    // "'X' uses existing property 'X'" in red and took the building for a duplicate;
    // this says plainly that nothing is duplicated and nothing is changed.

    /** A property the organisation already has. */
    public static String reusedProperty(String heldName) {
        return "Property '" + heldName + "' already exists, so it is used, not created again."
                + " Its details are not changed; the sheet's units are added to it.";
    }

    /** A building the property already has. */
    public static String reusedBuilding(String heldName) {
        return "Building '" + heldName + "' already exists, so it is used, not created again.";
    }

    /** A unit the property already has. */
    public static String reusedUnit(String heldNumber) {
        return "Unit " + heldNumber + " already exists, so it is used, not created again."
                + " Its details (type, size, rent, DEWA number) are not changed.";
    }

    /** A tenant of the organisation with the row's email. */
    public static String reusedTenant(String heldName) {
        return "Tenant '" + heldName + "' already exists with this email, so they are used, not created again."
                + " Their details are not changed.";
    }

    /**
     * "sheet says X, unit has Y: not changed", or, with {@code changed}, a value the import
     * does write on an existing record ("phone filled in from the sheet", review of #528 M6).
     */
    public record Difference(String field, String sheetValue, String storedValue, boolean changed) {
        public Difference(String field, String sheetValue, String storedValue) {
            this(field, sheetValue, storedValue, false);
        }
    }

    /**
     * One row of the preview's table.
     *
     * @param target the existing row it uses (REUSE, SKIP), or null; part of the fingerprint,
     *               so a different unit answering to the same number refuses the Approve
     * @param state  what of the existing row the import depends on beyond its id (a bay's
     *               current unit, say), or null; fingerprinted, not shown
     */
    public record Row(String sheet, Integer row, Kind kind, String label, Action action, String reason,
                      List<Difference> differences, List<String> errors, List<String> warnings, String target,
                      String state) {}

    /** Per kind: how many rows of each action. */
    public record Counts(int create, int reuse, int skip, int error) {}

    /**
     * The preview as the screen and the fingerprint see it.
     *
     * @param partial    15 Dec 2026: Approve imports the rows that are not ERROR and leaves the
     *                   ERROR rows out (the portfolio workbook, {@code PartialImport}); false is
     *                   the all-or-nothing rule, where any error blocks Approve
     * @param canApprove all-or-nothing: no errors; partial: no whole-file problem and at least
     *                   one row is imported
     */
    public record Preview(Map<Kind, Counts> summary, int warningCount, int errorCount, List<Row> rows,
                          List<ImportErrorDTO> errors, List<ImportErrorDTO> warnings, boolean canApprove,
                          boolean partial) {
        public Preview(Map<Kind, Counts> summary, int warningCount, int errorCount, List<Row> rows,
                       List<ImportErrorDTO> errors, List<ImportErrorDTO> warnings, boolean canApprove) {
            this(summary, warningCount, errorCount, rows, errors, warnings, canApprove, false);
        }
    }

    private final List<Row> rows = new ArrayList<>();

    /** Add a row. {@code target} may be null. */
    public ImportPlan add(String sheet, Integer row, Kind kind, String label, Action action, String reason,
                          List<Difference> differences, Object target) {
        return add(sheet, row, kind, label, action, reason, differences, target, null);
    }

    /** Add a row with the existing row's {@code state} the import depends on (see {@link Row#state}). */
    public ImportPlan add(String sheet, Integer row, Kind kind, String label, Action action, String reason,
                          List<Difference> differences, Object target, String state) {
        rows.add(new Row(sheet, row, kind, label, action, reason,
                differences == null ? List.of() : List.copyOf(differences), List.of(), List.of(),
                target == null ? null : target.toString(), state));
        return this;
    }

    public ImportPlan add(String sheet, Integer row, Kind kind, String label, Action action, String reason) {
        return add(sheet, row, kind, label, action, reason, List.of(), null);
    }

    public List<Row> rows() {
        return List.copyOf(rows);
    }

    /**
     * 15 Dec 2026 (partial import): the plan of what Approve does when some rows are left
     * out. A row left out is as {@code whole} planned it (the validation's errors then make
     * it ERROR); every other row is as {@code kept} planned it, from the workbook without
     * the rows left out, so a building or a reused property planned on a row left out moves
     * to the first row that is imported. In {@code whole}'s order.
     */
    public static ImportPlan partial(ImportPlan whole, ImportPlan kept,
                                     java.util.function.BiPredicate<String, Integer> leftOut) {
        Map<String, List<Row>> keptRows = new LinkedHashMap<>();
        for (Row r : kept.rows) keptRows.computeIfAbsent(key(r.sheet(), r.row()), k -> new ArrayList<>()).add(r);
        ImportPlan out = new ImportPlan();
        java.util.Set<String> done = new java.util.HashSet<>();
        for (Row r : whole.rows) {
            String k = key(r.sheet(), r.row());
            if (leftOut.test(r.sheet(), r.row())) {
                out.rows.add(r);
            } else if (done.add(k)) {
                out.rows.addAll(keptRows.getOrDefault(k, List.of()));
            }
        }
        for (Map.Entry<String, List<Row>> e : keptRows.entrySet()) {
            if (done.add(e.getKey())) out.rows.addAll(e.getValue());
        }
        return out;
    }

    /** Rename a sheet on every row (the v1 workbook's "Renters" / "Leases" read back as the file names them). */
    public void relabel(String from, String to) {
        if (from == null || to == null || from.equals(to)) return;
        rows.replaceAll(r -> from.equals(r.sheet())
                ? new Row(to, r.row(), r.kind(), r.label(), r.action(), r.reason(), r.differences(), r.errors(),
                r.warnings(), r.target(), r.state())
                : r);
    }

    /**
     * The plan with the validation's verdict folded in.
     *
     * <p>An error naming a sheet and row lands on the plan's rows of that sheet and row
     * (all of them — a Units row can be its building and its unit), which become ERROR.
     * An error no row matches — a whole-file problem, a continuation line of a contract —
     * becomes a row of its own. Warnings land the same way and change no action.</p>
     */
    public Preview finish(List<ImportErrorDTO> errors, List<ImportErrorDTO> warnings) {
        return finish(errors, warnings, false, false);
    }

    /**
     * {@link #finish(List, List)} for a partial import (15 Dec 2026): the ERROR rows are
     * left out and the rest imported, so Approve is blocked only by a whole-file problem
     * or by there being nothing left to import.
     */
    public Preview finishPartial(List<ImportErrorDTO> errors, List<ImportErrorDTO> warnings, boolean wholeFile) {
        return finish(errors, warnings, true, wholeFile);
    }

    private Preview finish(List<ImportErrorDTO> errors, List<ImportErrorDTO> warnings, boolean partial,
                           boolean wholeFile) {
        ImportErrorDTO.markWarnings(warnings);
        List<Row> out = new ArrayList<>();
        Map<String, List<Integer>> bySheetRow = new LinkedHashMap<>();
        for (Row r : rows) {
            bySheetRow.computeIfAbsent(key(r.sheet(), r.row()), k -> new ArrayList<>()).add(out.size());
            out.add(r);
        }
        for (ImportErrorDTO e : errors == null ? List.<ImportErrorDTO>of() : errors) {
            List<Integer> hit = bySheetRow.get(key(e.getSheet(), e.getRow()));
            if (hit == null) {
                out.add(new Row(e.getSheet(), e.getRow(), kindOf(e.getSheet()), e.getField(), Action.ERROR, null,
                        List.of(), List.of(e.getMessage()), List.of(), null, null));
                continue;
            }
            for (int i : hit) {
                Row r = out.get(i);
                List<String> errs = new ArrayList<>(r.errors());
                errs.add(e.getMessage());
                out.set(i, new Row(r.sheet(), r.row(), r.kind(), r.label(), Action.ERROR, r.reason(), r.differences(),
                        List.copyOf(errs), r.warnings(), r.target(), r.state()));
            }
        }
        for (ImportErrorDTO w : warnings == null ? List.<ImportErrorDTO>of() : warnings) {
            List<Integer> hit = bySheetRow.get(key(w.getSheet(), w.getRow()));
            if (hit == null) continue;   // listed under the warnings; no row to hang it on
            for (int i : hit) {
                Row r = out.get(i);
                if (r.warnings().contains(w.getMessage()) || w.getMessage().equals(r.reason())) continue;
                List<String> ws = new ArrayList<>(r.warnings());
                ws.add(w.getMessage());
                out.set(i, new Row(r.sheet(), r.row(), r.kind(), r.label(), r.action(), r.reason(), r.differences(),
                        r.errors(), List.copyOf(ws), r.target(), r.state()));
            }
        }
        Map<Kind, int[]> tally = new EnumMap<>(Kind.class);
        for (Row r : out) {
            if (r.kind() == null) continue;
            int[] t = tally.computeIfAbsent(r.kind(), k -> new int[4]);
            t[r.action().ordinal()]++;
        }
        Map<Kind, Counts> summary = new EnumMap<>(Kind.class);
        for (Kind k : Kind.values()) {
            int[] t = tally.getOrDefault(k, new int[4]);
            summary.put(k, new Counts(t[0], t[1], t[2], t[3]));
        }
        List<ImportErrorDTO> errs = errors == null ? List.of() : List.copyOf(errors);
        List<ImportErrorDTO> warns = warnings == null ? List.of() : List.copyOf(warnings);
        boolean canApprove = partial
                ? !wholeFile && (out.stream().noneMatch(r -> r.action() == Action.ERROR) || writesSomething(out))
                : errs.isEmpty();
        return new Preview(summary, warns.size(), errs.size(), List.copyOf(out), errs, warns, canApprove, partial);
    }

    /**
     * #555 review, minor 2: when rows are left out, Approve is offered only when it
     * would write something — a row created, or an existing record a sheet value fills
     * in — on a sheet row that is not left out. A file whose good rows are all already
     * in the system has nothing to approve. (A file with no row left out stays
     * approvable, as before: approving it again is a harmless no-op.)
     */
    static boolean writesSomething(List<Row> rows) {
        java.util.Set<String> leftOut = new java.util.HashSet<>();
        for (Row r : rows) {
            if (r.action() == Action.ERROR) leftOut.add(key(r.sheet(), r.row()));
        }
        return rows.stream().anyMatch(r -> r.kind() != null && !leftOut.contains(key(r.sheet(), r.row()))
                && (r.action() == Action.CREATE || (r.action() == Action.REUSE && r.differences() != null
                        && r.differences().stream().anyMatch(Difference::changed))));
    }

    private static String key(String sheet, Integer row) {
        return (sheet == null ? "" : sheet) + "#" + (row == null ? "" : row);
    }

    /** The kind a sheet's rows are, for an error no plan row matched. */
    static Kind kindOf(String sheet) {
        if (sheet == null) return null;
        return switch (sheet) {
            case "Properties" -> Kind.PROPERTY;
            case "Units", "Units CSV" -> Kind.UNIT;
            case "Renters", "Tenants" -> Kind.RENTER;
            case "Contracts", "Leases", "Tenancy Contracts" -> Kind.CONTRACT;
            case "Cheques" -> Kind.CHEQUE;
            case "Parking" -> Kind.PARKING;
            default -> null;
        };
    }

    /**
     * SHA-256 of the file and the plan's structure: every row's sheet, row, kind, label,
     * action, target, state and differences, and where each error is (sheet, row, field).
     * Two previews of the same bytes against the same database agree; anything the import
     * would do differently does not.
     *
     * <p>Review of #528 (M3): no message text and no warnings. Their wording can depend on
     * the day (a contract "ended N days ago"), and a preview approved after midnight must
     * go stale only when the data moved, not the clock. What a warning reports that the
     * import acts on is already in an action, a target or a state.</p>
     */
    public static String fingerprint(byte[] file, Preview preview) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(file == null ? new byte[0] : file);
            StringBuilder sb = new StringBuilder();
            for (Row r : preview.rows()) {
                sb.append('\n').append(r.sheet()).append('|').append(r.row()).append('|').append(r.kind())
                        .append('|').append(r.label()).append('|').append(r.action()).append('|')
                        .append(r.target()).append('|').append(r.state());
                for (Difference d : r.differences()) {
                    sb.append("|d:").append(d.field()).append('=').append(d.sheetValue()).append('/')
                            .append(d.storedValue()).append(d.changed() ? "!" : "");
                }
                sb.append("|e:").append(r.errors().size());
            }
            for (ImportErrorDTO e : preview.errors()) sb.append("\nE:").append(where(e));
            if (preview.partial()) sb.append("\npartial");
            md.update(sb.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(md.digest());
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String where(ImportErrorDTO e) {
        return Objects.toString(e.getSheet()) + "|" + e.getRow() + "|" + e.getField();
    }
}
