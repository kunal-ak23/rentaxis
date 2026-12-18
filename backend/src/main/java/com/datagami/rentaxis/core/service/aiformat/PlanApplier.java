package com.datagami.rentaxis.core.service.aiformat;

import com.datagami.rentaxis.core.service.aiformat.FormattedOutput.Note;
import com.datagami.rentaxis.core.service.aiformat.FormattedOutput.NoteType;
import com.datagami.rentaxis.core.service.aiformat.FormattedOutput.Row;
import com.datagami.rentaxis.core.service.aiformat.MappingPlan.ColumnMapping;
import com.datagami.rentaxis.core.service.aiformat.MappingPlan.Confidence;
import com.datagami.rentaxis.core.service.aiformat.MappingPlan.DateOrder;
import com.datagami.rentaxis.core.service.aiformat.MappingPlan.EnumPair;
import com.datagami.rentaxis.core.service.aiformat.MappingPlan.GroupSpec;
import com.datagami.rentaxis.core.service.aiformat.MappingPlan.SourceSpec;
import com.datagami.rentaxis.core.service.aiformat.MappingPlan.TargetSpec;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Applies a checked {@link MappingPlan} to <b>every</b> row of the source — the model saw
 * a sample; this sees all of it — and decides, row by row, what goes in the template.
 * No model call happens here: the same plan and the same file always give the same rows.
 *
 * <p>Nothing is dropped silently. A source row the plan skipped (outside the data range,
 * a sub-total) or that produced no template row at all is listed in the notes, and so
 * is every source column no mapping read. A cell that is a guess, failed to convert,
 * is not an allowed value, or is required but blank is highlighted and listed.</p>
 */
public final class PlanApplier {

    public static final int MAX_NOTES = 5000;
    /**
     * The highlighted cells listed, counted apart from {@link #MAX_NOTES}: since 18 Dec 2026
     * the Notes sheet is the only place a highlighted cell says why (the workbook carries no
     * cell comments), so every one is listed up to this, which keeps the Notes sheet under
     * {@code WorkbookGuard.MAX_ROWS_PER_SHEET} so the workbook still uploads.
     */
    public static final int MAX_CELL_NOTES = 40_000;

    static final String REQUIRED_BLANK = "Required: fill this in";
    static final String CONSTANT_FILLED = "Filled in by the AI, not read from your file";

    /**
     * The notes, stopping at {@link #MAX_NOTES}: past it a note is only counted, so a
     * pathological file costs a counter rather than a list as long as its cells.
     */
    static final class Notes {
        private final List<Note> list = new ArrayList<>();
        private final List<Note> cells = new ArrayList<>();
        private int dropped;
        private int droppedCells;

        void add(Note n) {
            if (list.size() < MAX_NOTES) list.add(n);
            else dropped++;
        }

        /** A highlighted cell's note: capped at {@link #MAX_CELL_NOTES}, apart from the others. */
        void addCell(Note n) {
            if (cells.size() < MAX_CELL_NOTES) cells.add(n);
            else droppedCells++;
        }

        List<Note> finish() {
            return finish(list, dropped, cells, droppedCells);
        }

        /** The notes, then the cell notes, then a line for each that was not listed in full. */
        static List<Note> finish(List<Note> notes, int dropped, List<Note> cells, int droppedCells) {
            List<Note> out = new ArrayList<>(notes.size() + cells.size() + 2);
            out.addAll(notes);
            out.addAll(cells);
            if (dropped > 0) out.add(new Note(NoteType.INFO, null, null, null, dropped + " more notes were not listed"));
            if (droppedCells > 0) {
                out.add(new Note(NoteType.INFO, null, null, null, droppedCells
                        + " more highlighted cells were not listed; their highlight is still on the cell"));
            }
            return out;
        }
    }

    private PlanApplier() {
    }

    public static FormattedOutput apply(MappingPlan plan, List<String> repairs, TemplateSchema schema,
                                        List<SourceTable> tables) {
        Notes notes = new Notes();
        for (String a : plan.assumptions()) notes.add(new Note(NoteType.ASSUMPTION, null, null, null, a));
        for (String r : repairs) notes.add(new Note(NoteType.PLAN_REPAIR, null, null, null, r));

        Map<String, SourceTable> tableByName = new LinkedHashMap<>();
        for (SourceTable t : tables) tableByName.put(t.name(), t);
        Map<String, SourceSpec> specByName = new LinkedHashMap<>();
        for (SourceSpec s : plan.sources()) specByName.put(s.sheet(), s);

        Map<String, List<Row>> rowsBySheet = new LinkedHashMap<>();
        for (TemplateSchema.SheetSpec s : schema.sheets()) rowsBySheet.put(s.name(), new ArrayList<>());

        // Which source rows each table offers, and which of them some target used.
        Map<String, List<Integer>> dataRows = new LinkedHashMap<>();
        Map<String, Set<Integer>> placed = new LinkedHashMap<>();
        Map<String, Set<Integer>> readColumns = new LinkedHashMap<>();
        for (TargetSpec target : plan.targets()) {
            String name = target.sourceSheet();
            if (dataRows.containsKey(name)) continue;
            dataRows.put(name, dataRows(tableByName.get(name), specByName.get(name), notes));
            placed.put(name, new HashSet<>());
            readColumns.put(name, new HashSet<>());
        }

        for (TargetSpec target : plan.targets()) {
            TemplateSchema.SheetSpec sheet = schema.sheet(target.sheet()).orElseThrow();
            SourceTable table = tableByName.get(target.sourceSheet());
            for (ColumnMapping m : target.columns()) markRead(m, table, readColumns);
            for (GroupSpec g : target.groups()) for (ColumnMapping m : g.columns()) markRead(m, table, readColumns);

            // Only a target that reads the row's cells "places" it: a constant-only one
            // (the single property of the file) would otherwise vouch for every row.
            boolean readsSource = target.columns().stream().anyMatch(m -> m.from() == MappingPlan.From.SOURCE)
                    || target.groups().stream().flatMap(g -> g.columns().stream())
                    .anyMatch(m -> m.from() == MappingPlan.From.SOURCE);
            List<Row> produced = new ArrayList<>();
            for (int r : dataRows.get(table.name())) {
                List<Row> fromRow = rowsFor(target, sheet, table, r);
                if (!fromRow.isEmpty() && readsSource) placed.get(table.name()).add(r);
                produced.addAll(fromRow);
            }
            rowsBySheet.get(sheet.name()).addAll(dedupe(produced, sheet, target.dedupeBy(), !target.groups().isEmpty(),
                    notes));
        }

        // Required columns, highlighted wherever the result left them blank.
        for (TemplateSchema.SheetSpec sheet : schema.sheets()) {
            for (Row row : rowsBySheet.get(sheet.name())) {
                for (TemplateSchema.ColumnSpec c : sheet.columns()) {
                    if (c.required() && row.values()[c.index()].isBlank() && row.flags()[c.index()] == null) {
                        row.flags()[c.index()] = REQUIRED_BLANK;
                    }
                }
            }
        }

        // A sheet no target reads (a summary, a copy, vendor payments) is named, once,
        // rather than left to look like an oversight.
        for (SourceTable t : tables) {
            if (!dataRows.containsKey(t.name())) {
                notes.add(new Note(NoteType.INFO, t.name(), null, null,
                        "Ignored: nothing from this sheet was copied into the template"));
            }
        }

        for (Map.Entry<String, List<Integer>> e : dataRows.entrySet()) {
            Set<Integer> used = placed.get(e.getKey());
            for (int r : e.getValue()) {
                if (!used.contains(r)) {
                    notes.add(new Note(NoteType.UNPLACED_ROW, e.getKey(), r + 1, null,
                            "No template row was produced from this row; copy it in by hand if it matters"));
                }
            }
            unmappedColumns(tableByName.get(e.getKey()), specByName.get(e.getKey()), e.getValue(),
                    readColumns.get(e.getKey()), notes);
        }

        for (TemplateSchema.SheetSpec sheet : schema.sheets()) {
            List<Row> rows = rowsBySheet.get(sheet.name());
            for (int i = 0; i < rows.size(); i++) {
                Row row = rows.get(i);
                for (TemplateSchema.ColumnSpec c : sheet.columns()) {
                    String flag = row.flags()[c.index()];
                    if (flag != null) {
                        notes.addCell(new Note(NoteType.CHECK_CELL, sheet.name(), i + 2, c.name(),
                                flag + " (from '" + row.sourceSheet() + "' row " + row.sourceRow() + ")"));
                    }
                }
            }
        }

        return new FormattedOutput(rowsBySheet, notes.finish());
    }

    // ------------------------------------------------------------------ rows

    /** 0-based indexes of the data rows the plan covers; skipped ones become notes. */
    private static List<Integer> dataRows(SourceTable table, SourceSpec spec, Notes notes) {
        SourceSpec s = spec != null ? spec : new SourceSpec(table.name(), 1, 2, 0, List.of());
        int first = Math.max(1, s.firstDataRow()) - 1;
        int size = table.rows().size();
        int last = s.lastDataRow() <= 0 ? size - 1 : Math.min(size - 1, s.lastDataRow() - 1);
        List<Integer> skipCols = s.skipIfBlank().stream().map(SourceTable::column).toList();
        List<Integer> out = new ArrayList<>();
        for (int r = s.headerRow(); r < size; r++) { // headerRow is 1-based, so r starts on the row after it
            if (table.isRowBlank(r)) continue;
            if (r < first || r > last) {
                notes.add(new Note(NoteType.SKIPPED_ROW, table.name(), r + 1, null, "Outside the data rows the AI chose"));
                continue;
            }
            final int row = r;
            if (!skipCols.isEmpty() && skipCols.stream().allMatch(c -> table.cell(row, c).isBlank())) {
                notes.add(new Note(NoteType.SKIPPED_ROW, table.name(), r + 1, null,
                        "Skipped: blank in " + String.join(", ", s.skipIfBlank()) + " (a sub-total or spacer row?)"));
                continue;
            }
            out.add(r);
        }
        return out;
    }

    private record Value(String value, String flag, boolean fromSourceCell) {
    }

    private static List<Row> rowsFor(TargetSpec target, TemplateSchema.SheetSpec sheet, SourceTable table, int r) {
        int width = sheet.columns().stream().mapToInt(TemplateSchema.ColumnSpec::index).max().orElse(-1) + 1;
        Map<String, Value> shared = new LinkedHashMap<>();
        boolean sharedHasData = false;
        List<ColumnMapping> numbered = new ArrayList<>(); // a shared GROUP_NUMBER takes each row's own number
        for (ColumnMapping m : target.columns()) {
            if (m.from() == MappingPlan.From.GROUP_NUMBER) {
                numbered.add(m);
                continue;
            }
            Value v = value(m, sheet, table, r, 0);
            shared.put(m.target(), v);
            sharedHasData |= v.fromSourceCell();
        }
        List<Row> out = new ArrayList<>();
        if (target.groups().isEmpty()) {
            // A target that reads no source column at all (one property named by a constant,
            // say) gets a row per data row; de-duplication folds them into one.
            boolean readsSource = target.columns().stream().anyMatch(m -> m.from() == MappingPlan.From.SOURCE);
            if (sharedHasData || !readsSource) {
                Map<String, Value> own = new LinkedHashMap<>();
                for (ColumnMapping m : numbered) own.put(m.target(), value(m, sheet, table, r, 1));
                out.add(row(width, sheet, shared, own, table, r));
            }
            return out;
        }
        int n = 0;
        for (GroupSpec g : target.groups()) {
            boolean hasData = false;
            for (ColumnMapping m : g.columns()) {
                if (m.from() == MappingPlan.From.SOURCE
                        && !table.cell(r, SourceTable.column(m.source())).isBlank()) {
                    hasData = true;
                    break;
                }
            }
            if (!hasData) continue;
            n++;
            Map<String, Value> own = new LinkedHashMap<>();
            for (ColumnMapping m : numbered) own.put(m.target(), value(m, sheet, table, r, n));
            for (ColumnMapping m : g.columns()) own.put(m.target(), value(m, sheet, table, r, n));
            out.add(row(width, sheet, shared, own, table, r));
        }
        return out;
    }

    private static Row row(int width, TemplateSchema.SheetSpec sheet, Map<String, Value> shared,
                           Map<String, Value> own, SourceTable table, int r) {
        String[] values = new String[width];
        String[] flags = new String[width];
        Arrays.fill(values, "");
        for (Map<String, Value> part : List.of(shared, own)) {
            for (Map.Entry<String, Value> e : part.entrySet()) {
                int idx = sheet.column(e.getKey()).orElseThrow().index();
                values[idx] = e.getValue().value();
                flags[idx] = e.getValue().flag();
            }
        }
        return new Row(values, flags, table.name(), r + 1);
    }

    /** One cell: read (or constant), split, enum-map, transform, then fit the template column. */
    private static Value value(ColumnMapping m, TemplateSchema.SheetSpec sheet, SourceTable table, int r, int groupNo) {
        TemplateSchema.ColumnSpec col = sheet.column(m.target()).orElseThrow();
        String raw = switch (m.from()) {
            case SOURCE -> table.cell(r, SourceTable.column(m.source())).trim();
            case CONSTANT -> m.constant() == null ? "" : m.constant().trim();
            case GROUP_NUMBER -> String.valueOf(groupNo);
        };
        boolean fromSourceCell = m.from() == MappingPlan.From.SOURCE && !raw.isEmpty();
        if (raw.isEmpty()) return new Value("", null, false);

        String v = raw;
        String problem = null;

        ValueTransforms.Result split = ValueTransforms.split(v, m.splitOn(), m.splitPart());
        v = split.value();
        problem = split.problem();

        if (problem == null) {
            for (EnumPair p : m.enumMap()) {
                if (p.from().trim().equalsIgnoreCase(v)) {
                    v = p.to().trim();
                    break;
                }
            }
            // 15 Dec 2026: a date is written DD/MM/YYYY, the form the importer's messages lead
            // with; one the formatter cannot read keeps its text for the validator to report.
            ValueTransforms.Result t = switch (m.transform()) {
                case DATE -> ValueTransforms.templateDate(v, m.dateOrder());
                case AMOUNT -> ValueTransforms.amount(v);
                case INTEGER -> ValueTransforms.integer(v);
                case EMAIL -> ValueTransforms.email(v);
                case PHONE -> ValueTransforms.phone(v);
                case BOOLEAN -> ValueTransforms.bool(v);
                case NONE, ENUM -> new ValueTransforms.Result(v, null);
            };
            v = t.value();
            problem = t.problem();
        }

        if (problem == null && !v.isEmpty()) {
            if (!col.allowedValues().isEmpty()) {
                var c = ValueTransforms.canonical(v, col.allowedValues());
                // 15 Dec 2026: a unit type through the importers' one normaliser, so the
                // formatter takes 1BHK, 1 Bedroom, PH or Shop exactly as the import does.
                if (c.isEmpty() && "UnitType".equalsIgnoreCase(col.name())) {
                    var t = com.datagami.rentaxis.domain.entity.enums.UnitType.parseOrNull(v);
                    if (t != null && col.allowedValues().contains(t.name())) c = java.util.Optional.of(t.name());
                }
                if (c.isPresent()) v = c.get();
                else problem = "\"" + v + "\" is not one of " + col.allowedValues();
            } else if (col.kind() == TemplateSchema.Kind.DATE && m.transform() != MappingPlan.Transform.DATE) {
                ValueTransforms.Result d = ValueTransforms.templateDate(v, DateOrder.AUTO);
                v = d.value();
                problem = d.problem();
            }
        }
        if (problem == null && m.confidence() == Confidence.LOW) {
            problem = "AI guess (low confidence)" + (m.note() == null || m.note().isBlank() ? "" : ": " + m.note());
        }
        // A constant is the model's own value, not the file's: always checked by a person,
        // however sure the model says it is.
        if (problem == null && m.from() == MappingPlan.From.CONSTANT) {
            problem = CONSTANT_FILLED + (m.note() == null || m.note().isBlank() ? "" : ": " + m.note());
        }
        return new Value(v, problem, fromSourceCell);
    }

    // ------------------------------------------------------------------ de-duplication

    /**
     * Rows sharing the {@code dedupeBy} values become one: blanks are filled from later
     * rows, a disagreement keeps the first value and is highlighted. With no
     * {@code dedupeBy}, only rows identical in every cell are collapsed — never, for a
     * target with repeated groups, rows from different source rows — and each
     * collapsed group gets a note, so no source row vanishes without a word.
     */
    private static List<Row> dedupe(List<Row> rows, TemplateSchema.SheetSpec sheet, List<String> by, boolean grouped,
                                    Notes notes) {
        List<Integer> keyCols = by.stream().map(b -> sheet.column(b).orElseThrow().index()).toList();
        Map<String, Row> kept = new LinkedHashMap<>();
        Map<Row, List<Integer>> identical = new LinkedHashMap<>();
        List<Row> out = new ArrayList<>();
        for (Row row : rows) {
            String key;
            if (keyCols.isEmpty()) {
                key = String.join("\u0001", row.values());
                // Repeated blocks are instalments: two identical ones on different source rows
                // (two cash payments of the same amount on the same day) are two payments.
                if (grouped) key += "\u0001" + row.sourceRow();
            } else {
                StringBuilder sb = new StringBuilder();
                boolean any = false;
                for (int c : keyCols) {
                    String v = row.values()[c].trim().toLowerCase(Locale.ROOT);
                    any |= !v.isEmpty();
                    sb.append(v).append('\u0001');
                }
                if (!any) {
                    out.add(row);
                    continue;
                }
                key = sb.toString();
            }
            Row first = kept.get(key);
            if (first == null) {
                kept.put(key, row);
                out.add(row);
                continue;
            }
            if (keyCols.isEmpty()) {
                identical.computeIfAbsent(first, k -> new ArrayList<>()).add(row.sourceRow());
                continue;
            }
            for (TemplateSchema.ColumnSpec c : sheet.columns()) {
                int i = c.index();
                String a = first.values()[i], b = row.values()[i];
                if (a.isBlank() && !b.isBlank()) {
                    first.values()[i] = b;
                    first.flags()[i] = row.flags()[i];
                } else if (!a.isBlank() && !b.isBlank() && !a.trim().equalsIgnoreCase(b.trim())) {
                    if (first.flags()[i] == null) {
                        first.flags()[i] = "Source rows disagree: kept \"" + a + "\" (row " + first.sourceRow()
                                + "), not \"" + b + "\" (row " + row.sourceRow() + ")";
                    }
                    notes.add(new Note(NoteType.MERGED_ROWS, sheet.name(), null, c.name(),
                            "Rows " + first.sourceRow() + " and " + row.sourceRow() + " of '" + row.sourceSheet()
                                    + "' were merged but disagree on " + c.name() + "; kept \"" + a + "\""));
                }
            }
        }
        for (Map.Entry<Row, List<Integer>> e : identical.entrySet()) {
            Row first = e.getKey();
            List<Integer> others = e.getValue();
            String listed = others.stream().limit(20).map(String::valueOf).reduce((a, b) -> a + ", " + b).orElse("")
                    + (others.size() > 20 ? " and " + (others.size() - 20) + " more" : "");
            notes.add(new Note(NoteType.MERGED_ROWS, sheet.name(), null, null,
                    "Row" + (others.size() == 1 ? " " : "s ") + listed + " of '" + first.sourceSheet()
                            + "' gave exactly the same " + sheet.name() + " row as row " + first.sourceRow()
                            + "; kept one"));
        }
        return out;
    }

    // ------------------------------------------------------------------ unmapped source columns

    private static void markRead(ColumnMapping m, SourceTable table, Map<String, Set<Integer>> readColumns) {
        if (m.from() == MappingPlan.From.SOURCE) readColumns.get(table.name()).add(SourceTable.column(m.source()));
    }

    private static void unmappedColumns(SourceTable table, SourceSpec spec, List<Integer> rows, Set<Integer> read,
                                        Notes notes) {
        int headerRow = spec == null ? 0 : spec.headerRow() - 1;
        Set<Integer> withData = new TreeSet<>();
        for (int r : rows) {
            List<String> row = table.rows().get(r);
            for (int c = 0; c < row.size(); c++) {
                if (row.get(c) != null && !row.get(c).isBlank()) withData.add(c);
            }
        }
        for (int c : withData) {
            if (read.contains(c)) continue;
            String header = table.cell(headerRow, c);
            notes.add(new Note(NoteType.UNMAPPED_SOURCE_COLUMN, table.name(), null, SourceTable.letter(c),
                    "Not copied into the template" + (header.isBlank() ? "" : ": \"" + header + "\"")));
        }
    }
}
