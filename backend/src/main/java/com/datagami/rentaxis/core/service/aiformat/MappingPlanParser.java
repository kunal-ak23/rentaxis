package com.datagami.rentaxis.core.service.aiformat;

import com.datagami.rentaxis.core.service.aiformat.MappingPlan.ColumnMapping;
import com.datagami.rentaxis.core.service.aiformat.MappingPlan.Confidence;
import com.datagami.rentaxis.core.service.aiformat.MappingPlan.DateOrder;
import com.datagami.rentaxis.core.service.aiformat.MappingPlan.EnumPair;
import com.datagami.rentaxis.core.service.aiformat.MappingPlan.From;
import com.datagami.rentaxis.core.service.aiformat.MappingPlan.GroupSpec;
import com.datagami.rentaxis.core.service.aiformat.MappingPlan.SourceSpec;
import com.datagami.rentaxis.core.service.aiformat.MappingPlan.TargetSpec;
import com.datagami.rentaxis.core.service.aiformat.MappingPlan.Transform;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The gate between the model and the applier. Whatever the model said, what leaves
 * here names only template sheets and columns that exist, source tables and column
 * letters that exist, and stays within fixed size limits.
 *
 * <p>Two outcomes for anything wrong: a <b>malformed</b> answer (not JSON, wrong types,
 * unknown fields) or one with nothing usable left is <b>rejected</b>
 * ({@link AiFormatException.Reason#UNMAPPABLE}); a single bad mapping inside an otherwise
 * good plan (an unknown target column, a letter past the last column) is <b>repaired</b>
 * by dropping it, and the drop is reported in the workbook's Notes sheet.</p>
 */
public final class MappingPlanParser {

    static final int MAX_TARGETS = 30;
    static final int MAX_COLUMNS_PER_TARGET = 150;
    static final int MAX_GROUPS = 60;
    static final int MAX_ENUM_PAIRS = 200;
    static final int MAX_TEXT = 500;
    static final int MAX_ASSUMPTIONS = 50;

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true)
            .configure(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES, false)
            .configure(DeserializationFeature.READ_UNKNOWN_ENUM_VALUES_AS_NULL, false);

    /** The checked plan, plus one sentence per thing that was dropped from it. */
    public record ParsedPlan(MappingPlan plan, List<String> repairs) {
    }

    private MappingPlanParser() {
    }

    public static ParsedPlan parse(String json, TemplateSchema schema, List<SourceTable> tables) {
        MappingPlan raw;
        try {
            raw = MAPPER.readValue(json, MappingPlan.class);
        } catch (Exception e) {
            throw AiFormatException.unmappable("The AI returned a plan that could not be read. Try again.");
        }
        if (raw == null) {
            throw AiFormatException.unmappable("The AI returned an empty plan. Try again.");
        }
        if (!raw.canExpress()) {
            String why = clip(raw.reason());
            throw AiFormatException.unmappable("The AI could not map this file to the import template"
                    + (why.isBlank() ? "." : ": " + why));
        }

        List<String> repairs = new ArrayList<>();
        Map<String, SourceTable> tablesByName = new LinkedHashMap<>();
        for (SourceTable t : tables) tablesByName.put(t.name().toLowerCase(Locale.ROOT), t);

        // Sources.
        Map<String, SourceSpec> sources = new LinkedHashMap<>();
        for (SourceSpec s : nonNull(raw.sources())) {
            if (s == null) continue;
            SourceTable t = s.sheet() == null ? null : tablesByName.get(s.sheet().trim().toLowerCase(Locale.ROOT));
            if (t == null) {
                repairs.add("Ignored a source sheet the file does not have: " + clip(s.sheet()));
                continue;
            }
            // 0: a list with no header row (its first row is data).
            int header = Math.max(0, Math.min(s.headerRow(), t.rows().size()));
            int first = Math.max(header + 1, s.firstDataRow());
            int last = Math.max(0, s.lastDataRow());
            List<String> skip = new ArrayList<>();
            for (String l : nonNull(s.skipIfBlank())) {
                int col = SourceTable.column(l);
                if (col >= 0 && col < t.columnCount()) skip.add(SourceTable.letter(col));
            }
            sources.putIfAbsent(t.name().toLowerCase(Locale.ROOT), new SourceSpec(t.name(), header, first, last, skip));
        }

        // Targets.
        List<TargetSpec> targets = new ArrayList<>();
        for (TargetSpec tgt : nonNull(raw.targets())) {
            if (tgt == null) continue;
            if (targets.size() >= MAX_TARGETS) {
                repairs.add("Ignored targets past the first " + MAX_TARGETS);
                break;
            }
            Optional<TemplateSchema.SheetSpec> sheet = schema.sheet(tgt.sheet());
            if (sheet.isEmpty()) {
                repairs.add("Ignored a mapping to a sheet the template does not have: " + clip(tgt.sheet()));
                continue;
            }
            SourceTable table = tgt.sourceSheet() == null ? null
                    : tablesByName.get(tgt.sourceSheet().trim().toLowerCase(Locale.ROOT));
            if (table == null) {
                repairs.add("Ignored the " + sheet.get().name() + " mapping: it reads a source sheet the file does not have ("
                        + clip(tgt.sourceSheet()) + ")");
                continue;
            }
            sources.putIfAbsent(table.name().toLowerCase(Locale.ROOT), new SourceSpec(table.name(), 1, 2, 0, List.of()));

            String where = sheet.get().name();
            Set<String> used = new HashSet<>();
            List<ColumnMapping> shared = columns(nonNull(tgt.columns()), sheet.get(), table, used, where, repairs);
            List<GroupSpec> groups = new ArrayList<>();
            for (GroupSpec g : nonNull(tgt.groups())) {
                if (g == null) continue;
                if (groups.size() >= MAX_GROUPS) {
                    repairs.add(where + ": ignored repeated groups past the first " + MAX_GROUPS);
                    break;
                }
                // Each group may set the same targets as its siblings, never a shared one.
                Set<String> groupUsed = new HashSet<>(used);
                List<ColumnMapping> gc = columns(nonNull(g.columns()), sheet.get(), table, groupUsed,
                        where + " (" + clip(g.label()) + ")", repairs);
                if (gc.isEmpty()) continue;
                groups.add(new GroupSpec(clip(g.label()), gc));
            }
            if (shared.isEmpty() && groups.isEmpty()) {
                repairs.add("Ignored the " + where + " mapping: none of its columns could be used");
                continue;
            }
            List<String> dedupe = new ArrayList<>();
            for (String d : nonNull(tgt.dedupeBy())) {
                sheet.get().column(d).ifPresentOrElse(c -> {
                    if (!dedupe.contains(c.name())) dedupe.add(c.name());
                }, () -> repairs.add(where + ": ignored an unknown de-duplication column " + clip(d)));
            }
            targets.add(new TargetSpec(sheet.get().name(), table.name(), dedupe, shared, groups));
        }
        if (targets.isEmpty()) {
            throw AiFormatException.unmappable("The AI found nothing in this file it could place in the import template.");
        }

        List<String> assumptions = nonNull(raw.assumptions()).stream()
                .filter(a -> a != null && !a.isBlank()).limit(MAX_ASSUMPTIONS).map(MappingPlanParser::clip).toList();
        return new ParsedPlan(new MappingPlan(true, "", List.copyOf(sources.values()), targets, assumptions,
                cutoffDate(raw.cutoffDate(), tables, repairs)),
                List.copyOf(repairs));
    }

    private static List<ColumnMapping> columns(List<ColumnMapping> in, TemplateSchema.SheetSpec sheet,
                                               SourceTable table, Set<String> used, String where,
                                               List<String> repairs) {
        List<ColumnMapping> out = new ArrayList<>();
        for (ColumnMapping m : in) {
            if (m == null) continue;
            if (out.size() >= MAX_COLUMNS_PER_TARGET) {
                repairs.add(where + ": ignored columns past the first " + MAX_COLUMNS_PER_TARGET);
                break;
            }
            Optional<TemplateSchema.ColumnSpec> col = sheet.column(m.target());
            if (col.isEmpty()) {
                repairs.add(where + ": ignored a mapping to a column the template does not have: " + clip(m.target()));
                continue;
            }
            String target = col.get().name();
            if (!used.add(target.toLowerCase(Locale.ROOT))) {
                repairs.add(where + ": " + target + " was mapped twice; the first mapping was kept");
                continue;
            }
            if (m.from() == null) {
                repairs.add(where + ": ignored the " + target + " mapping (no value source given)");
                continue;
            }
            String source = "";
            if (m.from() == From.SOURCE) {
                int idx = SourceTable.column(m.source());
                if (idx < 0 || idx >= Math.max(1, table.columnCount())) {
                    repairs.add(where + ": ignored the " + target + " mapping; column " + clip(m.source())
                            + " is not in '" + table.name() + "'");
                    used.remove(target.toLowerCase(Locale.ROOT));
                    continue;
                }
                source = SourceTable.letter(idx);
            }
            List<EnumPair> pairs = nonNull(m.enumMap()).stream()
                    .filter(p -> p != null && p.from() != null && p.to() != null)
                    .limit(MAX_ENUM_PAIRS)
                    .map(p -> new EnumPair(clip(p.from()), clip(p.to())))
                    .toList();
            out.add(new ColumnMapping(target, m.from(), source,
                    m.from() == From.CONSTANT ? clip(m.constant()) : "",
                    m.transform() == null ? Transform.NONE : m.transform(),
                    m.dateOrder() == null ? DateOrder.AUTO : m.dateOrder(),
                    m.splitOn() == null ? "" : clip(m.splitOn()),
                    m.splitPart(),
                    pairs,
                    m.confidence() == null ? Confidence.MEDIUM : m.confidence(),
                    clip(m.note())));
        }
        return out;
    }

    /**
     * The model's cut-off date, kept only when it is an ISO date some cell of the file
     * holds (cells render dates as yyyy-MM-dd): a date the model made up is dropped.
     */
    static String cutoffDate(String raw, List<SourceTable> tables, List<String> repairs) {
        if (raw == null || raw.isBlank()) return "";
        String d = raw.trim();
        try {
            java.time.LocalDate.parse(d);
        } catch (java.time.format.DateTimeParseException e) {
            repairs.add("Ignored a cut-off date that is not a date: " + clip(d));
            return "";
        }
        for (SourceTable t : tables) {
            for (List<String> row : t.rows()) {
                for (String v : row) if (d.equals(v)) return d;
            }
        }
        repairs.add("Ignored a cut-off date the file does not hold: " + d);
        return "";
    }

    private static <T> List<T> nonNull(List<T> list) {
        return list == null ? List.of() : list;
    }

    static String clip(String s) {
        if (s == null) return "";
        String t = s.replaceAll("[\\p{Cntrl}&&[^\\n\\t]]", "").strip();
        return t.length() > MAX_TEXT ? t.substring(0, MAX_TEXT) : t;
    }
}
