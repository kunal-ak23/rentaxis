package com.datagami.rentaxis.core.service.aiformat;

import com.datagami.rentaxis.core.service.PortfolioTemplateService;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MappingPlanParserTest {

    private static TemplateSchema schema;
    private static final List<SourceTable> TABLES = List.of(new SourceTable("S", List.of(
            List.of("Unit", "Rent", "Mode"), List.of("101", "1000", "TT"))));

    @BeforeAll
    static void schema() throws Exception {
        schema = TemplateSchema.fromTemplate(new PortfolioTemplateService().generateTemplate());
    }

    private static String plan(String targets) {
        return """
                {"canExpress":true,"reason":"","sources":[],"assumptions":[],"targets":[%s]}""".formatted(targets);
    }

    private static String units(String... columns) {
        return """
                {"sheet":"Units","sourceSheet":"S","dedupeBy":[],"groups":[],"columns":[%s]}"""
                .formatted(String.join(",", columns));
    }

    private static void rejected(String json, String message) {
        assertThatThrownBy(() -> MappingPlanParser.parse(json, schema, TABLES))
                .isInstanceOf(AiFormatException.class)
                .satisfies(e -> assertThat(((AiFormatException) e).reason())
                        .isEqualTo(AiFormatException.Reason.UNMAPPABLE))
                .hasMessageContaining(message);
    }

    @Test
    void notJsonIsRejected() {
        rejected("Sure! Here is your plan: ...", "could not be read");
    }

    @Test
    void aFieldTheSchemaDoesNotHaveIsRejected() {
        rejected("""
                {"canExpress":true,"reason":"","sources":[],"assumptions":[],"targets":[],"runSql":"drop"}""",
                "could not be read");
    }

    @Test
    void anUnknownEnumValueIsRejected() {
        rejected(plan(units(ClientStyleFixture.col("UnitNumber", "SHELL", "A", "", "NONE", "AUTO", "", 0, "[]", "HIGH"))),
                "could not be read");
    }

    @Test
    void theModelSayingItCannotIsPassedOnClipped() {
        rejected("""
                {"canExpress":false,"reason":"This is a photo of a cat.","sources":[],"assumptions":[],"targets":[]}""",
                "This is a photo of a cat.");
    }

    @Test
    void aPlanWithOnlyUnknownSheetsIsRejected() {
        rejected(plan("""
                {"sheet":"Payroll","sourceSheet":"S","dedupeBy":[],"groups":[],"columns":[%s]}"""
                .formatted(ClientStyleFixture.src("Salary", "B"))), "nothing in this file");
    }

    @Test
    void aPlanReadingASheetTheFileDoesNotHaveIsRejected() {
        rejected(plan("""
                {"sheet":"Units","sourceSheet":"Secret","dedupeBy":[],"groups":[],"columns":[%s]}"""
                .formatted(ClientStyleFixture.src("UnitNumber", "A"))), "nothing in this file");
    }

    @Test
    void unknownColumnsAndOutOfRangeLettersAreDroppedAndReported() {
        var parsed = MappingPlanParser.parse(plan(units(
                ClientStyleFixture.src("UnitNumber", "A"),
                ClientStyleFixture.src("Colour", "B"),
                ClientStyleFixture.src("ExpectedRent", "Z"),
                ClientStyleFixture.src("ExpectedRent", "B"))), schema, TABLES);
        var cols = parsed.plan().targets().get(0).columns();
        assertThat(cols).extracting(MappingPlan.ColumnMapping::target).containsExactly("UnitNumber", "ExpectedRent");
        assertThat(cols.get(1).source()).isEqualTo("B");
        assertThat(parsed.repairs()).anySatisfy(r -> assertThat(r).contains("Colour"))
                .anySatisfy(r -> assertThat(r).contains("column Z"));
    }

    @Test
    void namesAreCanonicalisedToTheTemplatesOwnSpelling() {
        var parsed = MappingPlanParser.parse(plan("""
                {"sheet":"units","sourceSheet":"s","dedupeBy":["unitnumber"],"groups":[],"columns":[%s]}"""
                .formatted(ClientStyleFixture.src("unitNUMBER", "a"))), schema, TABLES);
        var t = parsed.plan().targets().get(0);
        assertThat(t.sheet()).isEqualTo("Units");
        assertThat(t.sourceSheet()).isEqualTo("S");
        assertThat(t.dedupeBy()).containsExactly("UnitNumber");
        assertThat(t.columns().get(0).target()).isEqualTo("UnitNumber");
        assertThat(t.columns().get(0).source()).isEqualTo("A");
    }

    @Test
    void anOlderSheetNameIsAcceptedAsTheCurrentOne() {
        var parsed = MappingPlanParser.parse(plan("""
                {"sheet":"Leases","sourceSheet":"S","dedupeBy":[],"groups":[],"columns":[%s]}"""
                .formatted(ClientStyleFixture.src("UnitNumber", "A"))), schema, TABLES);
        assertThat(parsed.plan().targets().get(0).sheet()).isEqualTo("Tenancy Contracts");
    }

    @Test
    void aColumnMappedTwiceKeepsTheFirst() {
        var parsed = MappingPlanParser.parse(plan(units(
                ClientStyleFixture.src("UnitNumber", "A"), ClientStyleFixture.src("UnitNumber", "B"))), schema, TABLES);
        assertThat(parsed.plan().targets().get(0).columns()).hasSize(1);
        assertThat(parsed.plan().targets().get(0).columns().get(0).source()).isEqualTo("A");
        assertThat(parsed.repairs()).anySatisfy(r -> assertThat(r).contains("mapped twice"));
    }

    @Test
    void aHugeConstantIsClipped() {
        String huge = "x".repeat(5000);
        var parsed = MappingPlanParser.parse(plan(units(
                ClientStyleFixture.src("UnitNumber", "A"),
                ClientStyleFixture.constant("PropertyName", huge, "LOW"))), schema, TABLES);
        assertThat(parsed.plan().targets().get(0).columns().get(1).constant()).hasSize(MappingPlanParser.MAX_TEXT);
    }
}
