package com.datagami.rentaxis.core.service.aiformat;

import java.util.List;

/**
 * What the model returns: <em>how</em> to turn the source into the template, never the
 * rows themselves. Java applies it to every row ({@link PlanApplier}); the model only
 * ever sees a sample. Field names here are the JSON contract in {@link PlanPrompt#PLAN_SCHEMA}.
 *
 * <p>{@code cutoffDate} is the cut-off (takeover) date a building handover file states,
 * ISO yyyy-MM-dd, or "" — used only by the cut-over formatter, and only when it is a
 * value some cell of the file actually holds ({@link MappingPlanParser}).</p>
 *
 * <p>Source columns are referenced by letter (A, B, … AA), never by header text: headers
 * repeat, are blank, or are in Arabic, and a letter is unambiguous.</p>
 */
public record MappingPlan(
        boolean canExpress,
        String reason,
        List<SourceSpec> sources,
        List<TargetSpec> targets,
        List<String> assumptions,
        String cutoffDate) {

    /**
     * Where the data sits in one source sheet. Rows are 1-based as the user sees them;
     * {@code lastDataRow} 0 means "to the end". A row whose {@code skipIfBlank} columns
     * are all blank (a sub-total, a spacer) is skipped and listed in the notes.
     */
    public record SourceSpec(String sheet, int headerRow, int firstDataRow, int lastDataRow,
                             List<String> skipIfBlank) {
    }

    /**
     * One template sheet fed from one source sheet. With {@code groups}, each source row
     * yields one output row per group whose source cells are not all blank — that is how
     * cheque1_no / cheque1_date / cheque1_amount, cheque2_… become rows of the Cheques
     * sheet. {@code dedupeBy} names template columns: output rows with the same values
     * there are one row (a property repeated on every contract row, say).
     */
    public record TargetSpec(String sheet, String sourceSheet, List<String> dedupeBy,
                             List<ColumnMapping> columns, List<GroupSpec> groups) {
    }

    public record GroupSpec(String label, List<ColumnMapping> columns) {
    }

    /**
     * One template column's value. {@code from} SOURCE reads column {@code source};
     * CONSTANT writes {@code constant}; GROUP_NUMBER writes 1, 2, 3 … for the groups a
     * row actually produced (an instalment number). Then, in order: split on
     * {@code splitOn} and keep part {@code splitPart} (1-based, negative from the end;
     * empty {@code splitOn} = no split), map through {@code enumMap}, apply
     * {@code transform}.
     */
    public record ColumnMapping(String target, From from, String source, String constant,
                                Transform transform, DateOrder dateOrder, String splitOn, int splitPart,
                                List<EnumPair> enumMap, Confidence confidence, String note) {
    }

    public record EnumPair(String from, String to) {
    }

    public enum From { SOURCE, CONSTANT, GROUP_NUMBER }

    public enum Transform { NONE, DATE, AMOUNT, INTEGER, EMAIL, PHONE, BOOLEAN, ENUM }

    public enum DateOrder { AUTO, DMY, MDY, YMD }

    public enum Confidence { HIGH, MEDIUM, LOW }
}
