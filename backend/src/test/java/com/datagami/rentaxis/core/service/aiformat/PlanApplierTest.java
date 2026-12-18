package com.datagami.rentaxis.core.service.aiformat;

import com.datagami.rentaxis.core.service.PortfolioTemplateService;
import com.datagami.rentaxis.core.service.aiformat.FormattedOutput.Note;
import com.datagami.rentaxis.core.service.aiformat.FormattedOutput.NoteType;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The deterministic half, end to end on the synthetic client-style rent roll: a canned
 * plan (what a model would answer) applied to every row.
 */
class PlanApplierTest {

    private static TemplateSchema schema;
    private static List<SourceTable> tables;
    private static FormattedOutput out;
    private static MappingPlanParser.ParsedPlan parsed;

    @BeforeAll
    static void apply() throws Exception {
        schema = TemplateSchema.fromTemplate(new PortfolioTemplateService().generateTemplate());
        tables = SourceFileReader.read(ClientStyleFixture.workbook(), "rent roll.xlsx");
        parsed = MappingPlanParser.parse(ClientStyleFixture.plan(), schema, tables);
        out = PlanApplier.apply(parsed.plan(), parsed.repairs(), schema, tables);
    }

    private static String cell(String sheet, int row, String column) {
        int idx = schema.sheet(sheet).orElseThrow().column(column).orElseThrow().index();
        return out.rowsBySheet().get(sheet).get(row).values()[idx];
    }

    private static String flag(String sheet, int row, String column) {
        int idx = schema.sheet(sheet).orElseThrow().column(column).orElseThrow().index();
        return out.rowsBySheet().get(sheet).get(row).flags()[idx];
    }

    private static List<Note> notes(NoteType type) {
        return out.notes().stream().filter(n -> n.type() == type).toList();
    }

    @Test
    void aPropertyRepeatedOnEveryContractRowIsOneProperty() {
        assertThat(out.rowCount("Properties")).isEqualTo(1);
        assertThat(cell("Properties", 0, "PropertyName")).isEqualTo("Palm Crest Residences");
        assertThat(cell("Properties", 0, "Type")).isEqualTo("RESIDENTIAL");
    }

    @Test
    void aConstantIsFittedToTheDropdownAndAGuessIsHighlighted() {
        assertThat(cell("Properties", 0, "Emirate")).isEqualTo("DUBAI");
        assertThat(flag("Properties", 0, "Emirate")).startsWith("AI guess");
        // MEDIUM confidence, but a constant is the model's value, not the file's: still yellow.
        assertThat(flag("Properties", 0, "PropertyName")).startsWith(PlanApplier.CONSTANT_FILLED);
        assertThat(flag("Units", 0, "PropertyName")).startsWith(PlanApplier.CONSTANT_FILLED);
        assertThat(flag("Units", 0, "UnitNumber")).as("a value read from the file").isNull();
    }

    @Test
    void towerAndUnitAreSplitOutOfOneColumn() {
        assertThat(out.rowCount("Units")).isEqualTo(4);
        assertThat(cell("Units", 0, "BuildingName")).isEqualTo("Tower A");
        assertThat(cell("Units", 0, "UnitNumber")).isEqualTo("G01");
        assertThat(cell("Units", 3, "UnitNumber")).isEqualTo("G03");
    }

    @Test
    void aUnitStringTheSplitDoesNotFitIsKeptAsIsAndHighlighted() {
        assertThat(cell("Units", 2, "BuildingName")).isEqualTo("Tower B / 101");
        assertThat(flag("Units", 2, "BuildingName")).contains("could not split");
        assertThat(flag("Units", 2, "UnitNumber")).contains("could not split");
    }

    @Test
    void tenantsAreOnePerEmailWithArabicNamesAndNormalisedPhones() {
        assertThat(out.rowCount("Tenants")).isEqualTo(3);
        assertThat(cell("Tenants", 0, "Name")).isEqualTo("Omar Haddad");
        assertThat(cell("Tenants", 0, "NameAr")).isEqualTo("عمر حداد");
        assertThat(cell("Tenants", 0, "Email")).isEqualTo("omar@example.com");
        assertThat(cell("Tenants", 0, "Phone")).isEqualTo("0501112233");
        assertThat(cell("Tenants", 1, "Phone")).isEqualTo("+971502223344");
        assertThat(cell("Tenants", 2, "Phone")).as("Arabic-Indic digits").isEqualTo("0553334455");
    }

    @Test
    void contractsHaveDayFirstDatesPlainAmountsAndMappedModes() {
        assertThat(out.rowCount("Tenancy Contracts")).isEqualTo(4);
        assertThat(cell("Tenancy Contracts", 0, "StartDate")).isEqualTo("01/03/2025");
        assertThat(cell("Tenancy Contracts", 0, "EndDate")).isEqualTo("28/02/2026");
        assertThat(cell("Tenancy Contracts", 0, "RentAmount")).isEqualTo("60000");
        assertThat(cell("Tenancy Contracts", 2, "RentAmount")).isEqualTo("36500");
        assertThat(cell("Tenancy Contracts", 2, "StartDate")).isEqualTo("01/06/2025");
        assertThat(cell("Tenancy Contracts", 0, "PaymentMethod")).isEqualTo("CHEQUE");
        assertThat(cell("Tenancy Contracts", 1, "PaymentMethod")).isEqualTo("BANK_TRANSFER");
        assertThat(cell("Tenancy Contracts", 2, "PaymentMethod")).isEqualTo("CASH");
        assertThat(cell("Tenancy Contracts", 0, "RenterEmail")).isEqualTo("omar@example.com");
    }

    @Test
    void repeatedChequeColumnsBecomeOneChequeRowEach() {
        assertThat(out.rowCount("Cheques")).isEqualTo(5);
        // Omar, first contract: two cheques numbered 1 and 2.
        assertThat(cell("Cheques", 0, "UniqueId")).isEqualTo("000101");
        assertThat(cell("Cheques", 0, "InstallmentNo")).isEqualTo("1");
        assertThat(cell("Cheques", 0, "DueDate")).isEqualTo("01/03/2025");
        assertThat(cell("Cheques", 0, "Amount")).isEqualTo("30000");
        assertThat(cell("Cheques", 0, "Method")).isEqualTo("CHEQUE");
        assertThat(cell("Cheques", 1, "UniqueId")).isEqualTo("000102");
        assertThat(cell("Cheques", 1, "InstallmentNo")).isEqualTo("2");
        assertThat(cell("Cheques", 1, "DueDate")).isEqualTo("01/09/2025");
        // Lina: one transfer; Karim: cash with no number; Omar's second contract: one cheque.
        assertThat(cell("Cheques", 2, "Method")).isEqualTo("BANK_TRANSFER");
        assertThat(cell("Cheques", 3, "Method")).isEqualTo("CASH");
        assertThat(cell("Cheques", 3, "UniqueId")).isEmpty();
        assertThat(cell("Cheques", 3, "Amount")).isEqualTo("36500");
        assertThat(cell("Cheques", 4, "InstallmentNo")).isEqualTo("1");
        assertThat(cell("Cheques", 4, "UnitNumber")).isEqualTo("G03");
    }

    @Test
    void theTotalsRowIsSkippedAndSaidSo() {
        assertThat(notes(NoteType.SKIPPED_ROW)).extracting(Note::row).containsExactly(7);
        assertThat(notes(NoteType.UNPLACED_ROW)).isEmpty();
    }

    @Test
    void sourceColumnsNobodyReadAreListed() {
        assertThat(notes(NoteType.UNMAPPED_SOURCE_COLUMN)).extracting(Note::column).containsExactly("A", "Q");
        assertThat(notes(NoteType.UNMAPPED_SOURCE_COLUMN).get(1).detail()).contains("Remarks");
    }

    @Test
    void unknownTargetsAreRepairedAwayAndReported() {
        assertThat(notes(NoteType.PLAN_REPAIR)).extracting(Note::detail)
                .anySatisfy(d -> assertThat(d).contains("Bogus"))
                .anySatisfy(d -> assertThat(d).contains("Imaginary"));
        assertThat(notes(NoteType.ASSUMPTION)).hasSize(2);
    }

    @Test
    void requiredColumnsTheFileDoesNotHaveAreHighlightedNotInvented() {
        // The rent roll has no Ejari numbers: the column stays blank (optional, so not
        // highlighted); the cells that need a look are listed as CHECK_CELL notes.
        assertThat(cell("Tenancy Contracts", 0, "EjariNumber")).isEmpty();
        assertThat(flag("Tenancy Contracts", 0, "EjariNumber")).isNull();
        assertThat(notes(NoteType.CHECK_CELL)).extracting(Note::sheet).contains("Units", "Properties");
    }

    @Test
    void sameInputSamePlanSameOutput() {
        FormattedOutput again = PlanApplier.apply(parsed.plan(), parsed.repairs(), schema, tables);
        assertThat(again.notes()).isEqualTo(out.notes());
        for (String sheet : out.rowsBySheet().keySet()) {
            assertThat(again.rowCount(sheet)).isEqualTo(out.rowCount(sheet));
            for (int i = 0; i < out.rowCount(sheet); i++) {
                assertThat(again.rowsBySheet().get(sheet).get(i).values())
                        .containsExactly(out.rowsBySheet().get(sheet).get(i).values());
            }
        }
    }

    @Test
    void ambiguousDatesInAutoModeAreReadDayFirstAndHighlighted() {
        SourceTable t = new SourceTable("S", List.of(
                List.of("Unit", "Start"),
                List.of("101", "03/04/2025"),
                List.of("102", "25/04/2025")));
        String plan = """
                {"canExpress":true,"reason":"","sources":[],"assumptions":[],
                 "targets":[{"sheet":"Tenancy Contracts","sourceSheet":"S","dedupeBy":[],"groups":[],
                  "columns":[%s,%s]}]}""".formatted(
                ClientStyleFixture.src("UnitNumber", "A"),
                ClientStyleFixture.col("StartDate", "SOURCE", "B", "", "DATE", "AUTO", "", 0, "[]", "HIGH"));
        var p = MappingPlanParser.parse(plan, schema, List.of(t));
        FormattedOutput o = PlanApplier.apply(p.plan(), p.repairs(), schema, List.of(t));
        int start = schema.sheet("Tenancy Contracts").orElseThrow().column("StartDate").orElseThrow().index();
        assertThat(o.rowsBySheet().get("Tenancy Contracts").get(0).values()[start]).isEqualTo("03/04/2025");
        assertThat(o.rowsBySheet().get("Tenancy Contracts").get(0).flags()[start]).contains("day/month/year");
        assertThat(o.rowsBySheet().get("Tenancy Contracts").get(1).values()[start]).isEqualTo("25/04/2025");
        assertThat(o.rowsBySheet().get("Tenancy Contracts").get(1).flags()[start]).isNull();
    }

    /**
     * 15 Dec 2026: a client's files carry year-first and month-name dates. The formatter
     * writes every date it reads as DD/MM/YYYY, whether the plan asked for the DATE
     * transform (StartDate) or the column is a date column read as-is (EndDate), and
     * leaves a date it cannot read as it was, highlighted, for the validator to report.
     */
    @Test
    void yearFirstAndMonthNameDatesAreWrittenDayFirst() {
        SourceTable t = new SourceTable("S", List.of(
                List.of("Unit", "Start", "End"),
                List.of("101", "2026/01/15", "Jan 15, 2027"),
                List.of("102", "Jan 15, 2026", "2027.01.14"),
                List.of("103", "sometime soon", "2027-01-14")));
        String plan = """
                {"canExpress":true,"reason":"","sources":[],"assumptions":[],
                 "targets":[{"sheet":"Tenancy Contracts","sourceSheet":"S","dedupeBy":[],"groups":[],
                  "columns":[%s,%s,%s]}]}""".formatted(
                ClientStyleFixture.src("UnitNumber", "A"),
                ClientStyleFixture.col("StartDate", "SOURCE", "B", "", "DATE", "AUTO", "", 0, "[]", "HIGH"),
                ClientStyleFixture.src("EndDate", "C"));
        var p = MappingPlanParser.parse(plan, schema, List.of(t));
        FormattedOutput o = PlanApplier.apply(p.plan(), p.repairs(), schema, List.of(t));
        var sheet = schema.sheet("Tenancy Contracts").orElseThrow();
        int start = sheet.column("StartDate").orElseThrow().index();
        int end = sheet.column("EndDate").orElseThrow().index();
        var rows = o.rowsBySheet().get("Tenancy Contracts");
        assertThat(rows.get(0).values()[start]).isEqualTo("15/01/2026");
        assertThat(rows.get(0).flags()[start]).isNull();
        assertThat(rows.get(0).values()[end]).isEqualTo("15/01/2027");
        assertThat(rows.get(0).flags()[end]).isNull();
        assertThat(rows.get(1).values()[start]).isEqualTo("15/01/2026");
        assertThat(rows.get(1).values()[end]).isEqualTo("14/01/2027");
        assertThat(rows.get(2).values()[start]).as("unreadable: kept as typed").isEqualTo("sometime soon");
        assertThat(rows.get(2).flags()[start]).contains("unreadable date");
        assertThat(rows.get(2).values()[end]).isEqualTo("14/01/2027");
    }

    /**
     * Two cash payments of the same amount on the same day, on two rows of a cheque list,
     * are two payments: a target with repeated groups never collapses rows that came from
     * different source rows (real handover file: two replacement cash rows became one).
     */
    @Test
    void identicalInstalmentsOnDifferentRowsAreBothKept() {
        SourceTable t = new SourceTable("pdc", List.of(
                List.of("Unit", "Amount", "Date"),
                List.of("511", "9800", "2026-09-19"),
                List.of("511", "9800", "2026-09-19")));
        String plan = """
                {"canExpress":true,"reason":"","sources":[],"assumptions":[],
                 "targets":[{"sheet":"Cheques","sourceSheet":"pdc","dedupeBy":[],"columns":[%s],
                  "groups":[{"label":"1","columns":[%s,%s]}]}]}""".formatted(
                ClientStyleFixture.src("UnitNumber", "A"), ClientStyleFixture.src("Amount", "B"),
                ClientStyleFixture.src("DueDate", "C"));
        var p = MappingPlanParser.parse(plan, schema, List.of(t));
        FormattedOutput o = PlanApplier.apply(p.plan(), p.repairs(), schema, List.of(t));
        assertThat(o.rowsBySheet().get("Cheques")).hasSize(2);
    }

    /** A list with no header row ("pending pdc"): headerRow 0, and its first row is data. */
    @Test
    void headerRowZeroReadsAHeaderlessListFromItsFirstRow() {
        SourceTable t = new SourceTable("pending", List.of(List.of("101", "x"), List.of("102", "y")));
        String plan = """
                {"canExpress":true,"reason":"","assumptions":[],
                 "sources":[{"sheet":"pending","headerRow":0,"firstDataRow":1,"lastDataRow":0,"skipIfBlank":[]}],
                 "targets":[{"sheet":"Units","sourceSheet":"pending","dedupeBy":[],"groups":[],
                  "columns":[%s]}]}""".formatted(ClientStyleFixture.src("UnitNumber", "A"));
        var p = MappingPlanParser.parse(plan, schema, List.of(t));
        FormattedOutput o = PlanApplier.apply(p.plan(), p.repairs(), schema, List.of(t));
        int unit = schema.sheet("Units").orElseThrow().column("UnitNumber").orElseThrow().index();
        assertThat(o.rowsBySheet().get("Units")).extracting(r -> r.values()[unit]).containsExactly("101", "102");
    }

    @Test
    void aValueOutsideTheDropdownIsKeptAndHighlighted() {
        SourceTable t = new SourceTable("S", List.of(List.of("Unit", "Mode"), List.of("101", "Crypto")));
        String plan = """
                {"canExpress":true,"reason":"","sources":[],"assumptions":[],
                 "targets":[{"sheet":"Tenancy Contracts","sourceSheet":"S","dedupeBy":[],"groups":[],
                  "columns":[%s,%s]}]}""".formatted(
                ClientStyleFixture.src("UnitNumber", "A"), ClientStyleFixture.src("PaymentMethod", "B"));
        var p = MappingPlanParser.parse(plan, schema, List.of(t));
        FormattedOutput o = PlanApplier.apply(p.plan(), p.repairs(), schema, List.of(t));
        int pm = schema.sheet("Tenancy Contracts").orElseThrow().column("PaymentMethod").orElseThrow().index();
        assertThat(o.rowsBySheet().get("Tenancy Contracts").get(0).values()[pm]).isEqualTo("Crypto");
        assertThat(o.rowsBySheet().get("Tenancy Contracts").get(0).flags()[pm]).contains("is not one of");
    }

    /** 15 Dec 2026: the formatter reads a unit type through the import's own normaliser. */
    @Test
    void unitTypeSpellingsTheImportAcceptsAreFittedNotFlagged() {
        SourceTable t = new SourceTable("S", List.of(List.of("Unit", "Type"),
                List.of("101", "1BHK"), List.of("102", "2 Bedroom"), List.of("103", "PH"), List.of("104", "4BHK")));
        String plan = """
                {"canExpress":true,"reason":"","sources":[],"assumptions":[],
                 "targets":[{"sheet":"Units","sourceSheet":"S","dedupeBy":[],"groups":[],
                  "columns":[%s,%s]}]}""".formatted(
                ClientStyleFixture.src("UnitNumber", "A"), ClientStyleFixture.src("UnitType", "B"));
        var p = MappingPlanParser.parse(plan, schema, List.of(t));
        FormattedOutput o = PlanApplier.apply(p.plan(), p.repairs(), schema, List.of(t));
        int ut = schema.sheet("Units").orElseThrow().column("UnitType").orElseThrow().index();
        var rows = o.rowsBySheet().get("Units");
        assertThat(rows.get(0).values()[ut]).isEqualTo("BHK1");
        assertThat(rows.get(0).flags()[ut]).isNull();
        assertThat(rows.get(1).values()[ut]).isEqualTo("BHK2");
        assertThat(rows.get(2).values()[ut]).isEqualTo("PENTHOUSE");
        assertThat(rows.get(3).values()[ut]).isEqualTo("4BHK");
        assertThat(rows.get(3).flags()[ut]).contains("is not one of");
    }

    @Test
    void mergedRowsThatDisagreeKeepTheFirstValueAndSaySo() {
        SourceTable t = new SourceTable("S", List.of(
                List.of("Name", "Email", "Phone"),
                List.of("A One", "a@example.com", "0501111111"),
                List.of("A One", "a@example.com", "0502222222")));
        String plan = """
                {"canExpress":true,"reason":"","sources":[],"assumptions":[],
                 "targets":[{"sheet":"Tenants","sourceSheet":"S","dedupeBy":["Email"],"groups":[],
                  "columns":[%s,%s,%s]}]}""".formatted(
                ClientStyleFixture.src("Name", "A"), ClientStyleFixture.src("Email", "B"),
                ClientStyleFixture.src("Phone", "C"));
        var p = MappingPlanParser.parse(plan, schema, List.of(t));
        FormattedOutput o = PlanApplier.apply(p.plan(), p.repairs(), schema, List.of(t));
        assertThat(o.rowCount("Tenants")).isEqualTo(1);
        int phone = schema.sheet("Tenants").orElseThrow().column("Phone").orElseThrow().index();
        assertThat(o.rowsBySheet().get("Tenants").get(0).values()[phone]).isEqualTo("0501111111");
        assertThat(o.rowsBySheet().get("Tenants").get(0).flags()[phone]).contains("disagree");
        assertThat(o.notes()).anyMatch(n -> n.type() == NoteType.MERGED_ROWS);
    }

    @Test
    void aRowThatFeedsNoTargetIsListedAsUnplaced() {
        SourceTable t = new SourceTable("S", List.of(
                List.of("Unit", "Comment"),
                List.of("101", ""),
                List.of("", "a note row with no unit")));
        String plan = """
                {"canExpress":true,"reason":"","sources":[],"assumptions":[],
                 "targets":[{"sheet":"Units","sourceSheet":"S","dedupeBy":[],"groups":[],"columns":[%s]}]}"""
                .formatted(ClientStyleFixture.src("UnitNumber", "A"));
        var p = MappingPlanParser.parse(plan, schema, List.of(t));
        FormattedOutput o = PlanApplier.apply(p.plan(), p.repairs(), schema, List.of(t));
        assertThat(o.rowCount("Units")).isEqualTo(1);
        assertThat(o.notes()).filteredOn(n -> n.type() == NoteType.UNPLACED_ROW)
                .extracting(Note::row).containsExactly(3);
    }

    @Test
    void aConstantOnlyTargetMakesOneRowButPlacesNothing() {
        SourceTable t = new SourceTable("S", List.of(
                List.of("Unit", "Comment"),
                List.of("101", ""),
                List.of("", "a note row with no unit")));
        String plan = """
                {"canExpress":true,"reason":"","sources":[],"assumptions":[],
                 "targets":[{"sheet":"Properties","sourceSheet":"S","dedupeBy":["PropertyName"],"groups":[],"columns":[%s]},
                            {"sheet":"Units","sourceSheet":"S","dedupeBy":[],"groups":[],"columns":[%s]}]}"""
                .formatted(ClientStyleFixture.constant("PropertyName", "One Tower", "HIGH"),
                        ClientStyleFixture.src("UnitNumber", "A"));
        var p = MappingPlanParser.parse(plan, schema, List.of(t));
        FormattedOutput o = PlanApplier.apply(p.plan(), p.repairs(), schema, List.of(t));
        assertThat(o.rowCount("Properties")).isEqualTo(1);
        assertThat(o.notes()).filteredOn(n -> n.type() == NoteType.UNPLACED_ROW)
                .extracting(Note::row).containsExactly(3);
    }

    @Test
    void hundredsOfRowsAreAllAppliedNotJustTheSample() {
        List<List<String>> rows = new java.util.ArrayList<>();
        rows.add(List.of("Unit", "Rent"));
        for (int i = 1; i <= 600; i++) rows.add(List.of("U" + i, String.format("%,d", 1000 + i)));
        SourceTable t = new SourceTable("Big", rows);
        String plan = """
                {"canExpress":true,"reason":"","sources":[],"assumptions":[],
                 "targets":[{"sheet":"Units","sourceSheet":"Big","dedupeBy":[],"groups":[],"columns":[%s,%s]}]}"""
                .formatted(ClientStyleFixture.src("UnitNumber", "A"),
                        ClientStyleFixture.col("ExpectedRent", "SOURCE", "B", "", "AMOUNT", "AUTO", "", 0, "[]", "HIGH"));
        var p = MappingPlanParser.parse(plan, schema, List.of(t));
        FormattedOutput o = PlanApplier.apply(p.plan(), p.repairs(), schema, List.of(t));
        assertThat(o.rowCount("Units")).isEqualTo(600);
        int rent = schema.sheet("Units").orElseThrow().column("ExpectedRent").orElseThrow().index();
        assertThat(o.rowsBySheet().get("Units").get(599).values()[rent]).isEqualTo("1600");
    }

    @Test
    void aHighConfidenceConstantIsStillHighlightedAndListed() {
        SourceTable t = new SourceTable("S", List.of(List.of("Unit"), List.of("101")));
        String plan = """
                {"canExpress":true,"reason":"","sources":[],"assumptions":[],
                 "targets":[{"sheet":"Units","sourceSheet":"S","dedupeBy":[],"groups":[],"columns":[%s,%s]}]}"""
                .formatted(ClientStyleFixture.constant("PropertyName", "One Tower", "HIGH"),
                        ClientStyleFixture.src("UnitNumber", "A"));
        var p = MappingPlanParser.parse(plan, schema, List.of(t));
        FormattedOutput o = PlanApplier.apply(p.plan(), p.repairs(), schema, List.of(t));
        int prop = schema.sheet("Units").orElseThrow().column("PropertyName").orElseThrow().index();
        assertThat(o.rowsBySheet().get("Units").get(0).flags()[prop]).startsWith(PlanApplier.CONSTANT_FILLED);
        assertThat(o.notes()).anySatisfy(n -> {
            assertThat(n.type()).isEqualTo(NoteType.CHECK_CELL);
            assertThat(n.column()).isEqualTo("PropertyName");
            assertThat(n.detail()).startsWith(PlanApplier.CONSTANT_FILLED);
        });
    }

    @Test
    void identicalRowsCollapsedWithoutADedupeKeyAreNotedOncePerGroup() {
        SourceTable t = new SourceTable("S", List.of(
                List.of("Unit", "Rent"),
                List.of("101", "5000"),
                List.of("102", "6000"),
                List.of("101", "5000"),
                List.of("101", "5000"),
                List.of("102", "6000")));
        String plan = """
                {"canExpress":true,"reason":"","sources":[],"assumptions":[],
                 "targets":[{"sheet":"Units","sourceSheet":"S","dedupeBy":[],"groups":[],"columns":[%s,%s]}]}"""
                .formatted(ClientStyleFixture.src("UnitNumber", "A"),
                        ClientStyleFixture.col("ExpectedRent", "SOURCE", "B", "", "AMOUNT", "AUTO", "", 0, "[]", "HIGH"));
        var p = MappingPlanParser.parse(plan, schema, List.of(t));
        FormattedOutput o = PlanApplier.apply(p.plan(), p.repairs(), schema, List.of(t));
        assertThat(o.rowCount("Units")).isEqualTo(2);
        List<Note> merged = o.notes().stream().filter(n -> n.type() == NoteType.MERGED_ROWS).toList();
        assertThat(merged).hasSize(2);
        assertThat(merged.get(0).detail()).contains("Rows 4, 5").contains("row 2");
        assertThat(merged.get(1).detail()).contains("Row 6").contains("row 3");
    }

    /**
     * 18 Dec 2026: the highlighted cells are listed apart from the other notes' cap, since
     * the Notes sheet is the only place they say why (no cell comments any more): 6,000
     * highlighted cells, all 6,000 listed, nothing "not listed".
     */
    @Test
    void everyHighlightedCellIsListedPastTheOtherNotesCap() {
        List<List<String>> rows = new java.util.ArrayList<>();
        rows.add(List.of("Unit", "Start", "End"));
        for (int i = 1; i <= 3000; i++) rows.add(List.of("U" + i, "not a date", "nor this"));
        SourceTable t = new SourceTable("Big", rows);
        String plan = """
                {"canExpress":true,"reason":"","sources":[],"assumptions":[],
                 "targets":[{"sheet":"Tenancy Contracts","sourceSheet":"Big","dedupeBy":[],"groups":[],"columns":[%s,%s,%s]}]}"""
                .formatted(ClientStyleFixture.src("UnitNumber", "A"),
                        ClientStyleFixture.col("StartDate", "SOURCE", "B", "", "DATE", "DMY", "", 0, "[]", "HIGH"),
                        ClientStyleFixture.col("EndDate", "SOURCE", "C", "", "DATE", "DMY", "", 0, "[]", "HIGH"));
        var p = MappingPlanParser.parse(plan, schema, List.of(t));
        FormattedOutput o = PlanApplier.apply(p.plan(), p.repairs(), schema, List.of(t));
        assertThat(o.flaggedCells()).isGreaterThan(PlanApplier.MAX_NOTES);
        assertThat(o.notes()).filteredOn(n -> n.type() == NoteType.CHECK_CELL).hasSize(o.flaggedCells());
        assertThat(o.notes()).noneSatisfy(n -> assertThat(n.detail()).contains("not listed"));
    }

    /** Each list stops at its own cap with one line saying how many more. */
    @Test
    void notesAndCellNotesStopAtTheirCapsWithOneLineEach() {
        PlanApplier.Notes notes = new PlanApplier.Notes();
        for (int i = 0; i < PlanApplier.MAX_NOTES + 7; i++) {
            notes.add(new Note(NoteType.SKIPPED_ROW, "S", i + 1, null, "skipped"));
        }
        for (int i = 0; i < PlanApplier.MAX_CELL_NOTES + 3; i++) {
            notes.addCell(new Note(NoteType.CHECK_CELL, "Units", i + 2, "UnitNumber", "check"));
        }
        List<Note> out = notes.finish();
        assertThat(out).hasSize(PlanApplier.MAX_NOTES + PlanApplier.MAX_CELL_NOTES + 2);
        assertThat(out.get(out.size() - 2).detail()).isEqualTo("7 more notes were not listed");
        assertThat(out.get(out.size() - 1).detail()).startsWith("3 more highlighted cells were not listed");
        assertThat(PlanApplier.MAX_NOTES + PlanApplier.MAX_CELL_NOTES + 10)
                .as("the Notes sheet stays under the upload's row cap, so the workbook still uploads")
                .isLessThan(com.datagami.rentaxis.core.service.WorkbookGuard.MAX_ROWS_PER_SHEET);
    }
}
