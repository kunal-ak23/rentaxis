package com.datagami.rentaxis.core.service.aiformat;

import com.datagami.rentaxis.core.service.PortfolioTemplateService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What the reader and the prompt make of the shapes real building-handover files have
 * (production refusals, 14 Dec 2026): headers below title rows, an Excel Table with
 * formula cells, side-by-side original/replacement cheque blocks, formatting run out to
 * column 16,000, two buildings in one file, copies and junk sheets. Synthetic files only
 * ({@link CutoffFixture}).
 */
class CutoffSheetsReadTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static SourceTable table(List<SourceTable> tables, String name) {
        return tables.stream().filter(t -> t.name().equals(name)).findFirst().orElseThrow();
    }

    private static JsonNode promptTable(JsonNode prompt, String name) {
        for (JsonNode t : prompt.path("source").path("tables")) if (t.path("name").asText().equals(name)) return t;
        throw new AssertionError("no table " + name);
    }

    private static List<Integer> sampledRows(JsonNode table) {
        List<Integer> rows = new ArrayList<>();
        table.path("rows").forEach(r -> rows.add(r.path("row").asInt()));
        return rows;
    }

    @Test
    void theSingleBuildingWorkbookReadsAsSixTablesWithTheHeaderBelowTheTitleAndCachedFormulaValues() throws Exception {
        List<SourceTable> tables = SourceFileReader.read(CutoffFixture.singleBuilding(), "handover.xlsx");

        assertThat(tables).extracting(SourceTable::name).containsExactly("sec depo", "sec depo (2)", "Cutoff Sheet",
                "old owner pdc", "Old Owner Payment Details", "Vendor payment ");

        SourceTable cut = table(tables, "Cutoff Sheet");
        assertThat(cut.cell(0, 0)).startsWith(CutoffFixture.PROPERTY);
        assertThat(cut.cell(1, 7)).as("the cut-off date, ISO").isEqualTo("2026-10-06");
        assertThat(cut.cell(2, 0)).isEqualTo("Unit");
        assertThat(cut.cell(3, 0)).isEqualTo("G01");
        assertThat(cut.cell(3, 2)).isEqualTo("2026-08-02");
        assertThat(cut.cell(3, 6)).as("a formula's cached value, never evaluated").isEqualTo("365");
        assertThat(cut.cell(5, 4)).as("a string formula's cached value").isEqualTo("Notice");
        assertThat(cut.cell(3, 18)).as("a 15-digit ID, not in E notation").isEqualTo("784199000000001");
        assertThat(PlanPrompt.headerRowGuess(cut)).isEqualTo(2);

        SourceTable pdc = table(tables, "old owner pdc");
        assertThat(pdc.columnCount()).as("formatting out to column 16,000 is not data").isEqualTo(15);
        assertThat(PlanPrompt.columnBlocks(pdc.rows().get(0))).containsExactly("A-G", "I-N");
    }

    @Test
    void thePromptShowsTitlesHeaderDataAndTheBlocksBelowAndSendsACopiedSheetOnlyByName() throws Exception {
        List<SourceTable> tables = SourceFileReader.read(CutoffFixture.singleBuilding(), "handover.xlsx");
        JsonNode prompt = JSON.readTree(PlanPrompt.userMessage(AcquisitionSchema.schema(), tables));

        assertThat(prompt.path("template").path("sheets")).extracting(s -> s.path("name").asText())
                .containsExactly("Properties", "Units", "Leases", "Instruments");

        JsonNode cut = promptTable(prompt, "Cutoff Sheet");
        assertThat(cut.path("headerRowGuess").asInt()).isEqualTo(3);
        assertThat(cut.path("rowRanges").asText()).isEqualTo("1-9,11,14-15");
        // Title, cut-off date row, header, every data row, the TOTAL row and the notes block.
        assertThat(sampledRows(cut)).containsExactly(1, 2, 3, 4, 5, 6, 7, 8, 9, 11, 14, 15);

        JsonNode pdc = promptTable(prompt, "old owner pdc");
        assertThat(pdc.path("columnBlocks")).extracting(JsonNode::asText).containsExactly("A-G", "I-N");

        JsonNode copy = promptTable(prompt, "sec depo (2)");
        assertThat(copy.path("sameSampleAs").asText()).isEqualTo("sec depo");
        assertThat(copy.has("rows")).isFalse();
        assertThat(promptTable(prompt, "sec depo").path("rows").size()).isPositive();
    }

    @Test
    void twoBuildingsKeepTheirOwnSheetsWithHeadersOnRowsNineAndSeven() throws Exception {
        List<SourceTable> tables = SourceFileReader.read(CutoffFixture.twoBuildings(), "towers.xlsx");

        assertThat(tables).extracting(SourceTable::name).as("the empty sheet is dropped").containsExactly(
                "TOWER 6 Calculation", "Tower6 PDC- Old owner-", "TOWER 7 Calculation", "Tower7 PDC- Old owner-",
                "chq and cash deposit summary", "chq and cash deposit summar (2)");
        assertThat(PlanPrompt.headerRowGuess(table(tables, "TOWER 6 Calculation"))).isEqualTo(8);
        assertThat(PlanPrompt.headerRowGuess(table(tables, "TOWER 7 Calculation"))).isEqualTo(6);
        assertThat(PlanPrompt.headerRowGuess(table(tables, "Tower6 PDC- Old owner-"))).isEqualTo(2);
        assertThat(PlanPrompt.columnBlocks(table(tables, "Tower6 PDC- Old owner-").rows().get(2)))
                .containsExactly("B-F", "I-M");

        JsonNode prompt = JSON.readTree(PlanPrompt.userMessage(AcquisitionSchema.schema(), tables));
        JsonNode t6 = promptTable(prompt, "TOWER 6 Calculation");
        assertThat(sampledRows(t6)).contains(4, 5, 6, 8, 9, 10, 11, 12, 14);
        assertThat(promptTable(prompt, "chq and cash deposit summar (2)").path("sameSampleAs").asText())
                .isEqualTo("chq and cash deposit summary");
    }

    @Test
    void theInstructionsMapWhatFitsAndRefuseOnlyWhenNothingDoes() {
        for (PlanPrompt.Target target : PlanPrompt.Target.values()) {
            String system = PlanPrompt.systemPrompt(target);
            assertThat(system).contains("MAP WHAT FITS AND IGNORE THE REST")
                    .contains("canExpress false ONLY when no table holds any units, tenants, contracts or cheques")
                    .contains("Several targets may fill the SAME")
                    .contains("is often NOT row 1");
        }
        assertThat(PlanPrompt.systemPrompt(PlanPrompt.Target.CUTOVER))
                .contains("Role CONSTANT \"REPLACEMENT\"").contains("\"cutoffDate\": the cut-off");
        assertThat(PlanPrompt.SYSTEM_PROMPT).isEqualTo(PlanPrompt.systemPrompt(PlanPrompt.Target.PORTFOLIO));
    }

    @Test
    void aCutOffSheetIsRecognisedSoThePortfolioPathCanPointToTheCutOverOne() throws Exception {
        assertThat(CutoffSheets.looksLikeCutoff(SourceFileReader.read(CutoffFixture.singleBuilding(), "a.xlsx"))).isTrue();
        assertThat(CutoffSheets.looksLikeCutoff(SourceFileReader.read(CutoffFixture.twoBuildings(), "b.xlsx"))).isTrue();
        assertThat(CutoffSheets.looksLikeCutoff(SourceFileReader.read(ClientStyleFixture.workbook(), "c.xlsx"))).isFalse();
    }

    @Test
    void thePortfolioPromptStillFitsAndKeepsItsSchema() throws Exception {
        TemplateSchema schema = TemplateSchema.fromTemplate(new PortfolioTemplateService().generateTemplate());
        String prompt = PlanPrompt.userMessage(schema, SourceFileReader.read(CutoffFixture.twoBuildings(), "b.xlsx"));
        assertThat(prompt.length()).isLessThan(PlanPrompt.MAX_PROMPT_CHARS);
        assertThat(JSON.readTree(prompt).path("template").path("sheets")).extracting(s -> s.path("name").asText())
                .contains("Properties", "Units", "Cheques");
    }
}
