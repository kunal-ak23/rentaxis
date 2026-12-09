package com.datagami.rentaxis.core.service.aiformat;

import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.core.service.PortfolioImportService;
import com.datagami.rentaxis.core.service.PortfolioTemplateService;
import com.datagami.rentaxis.core.service.WorkbookGuard;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.ss.usermodel.Workbook;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * "Have your own file? Let AI format it." Any spreadsheet in, the portfolio import
 * template out — for the user to download, review and upload through the ordinary
 * import, which validates everything. <b>Nothing here writes to the database.</b>
 *
 * <ol>
 *   <li>{@link SourceFileReader} reads the upload into plain tables (no model);</li>
 *   <li>one model call sees the template's description (read from the live template)
 *       and a <em>sample</em> of those tables, and answers with a mapping plan;</li>
 *   <li>{@link MappingPlanParser} rejects or repairs the plan against the template and
 *       the file;</li>
 *   <li>{@link PlanApplier} applies it to every row, deterministically;</li>
 *   <li>{@link TemplateWorkbookWriter} writes the rows into a copy of the template,
 *       highlighting cells to check, plus a Notes sheet.</li>
 * </ol>
 *
 * <p>One model call per file regardless of its length keeps the request bounded (well
 * under a minute) and the result reproducible from the plan.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiImportFormatService {

    /** How many notes the response body carries for the screen; the workbook's Notes sheet has them all. */
    static final int NOTES_IN_RESPONSE = 300;

    private final PortfolioTemplateService templateService;
    private final ImportPlanClient planClient;
    private final PortfolioImportService importService;

    public record Formatted(byte[] workbook, String fileName, Map<String, Integer> rowsPerSheet,
                            int flaggedCells, int noteCount, List<FormattedOutput.Note> notes,
                            List<String> assumptions) {
    }

    public boolean isAvailable() {
        return planClient.isAvailable();
    }

    public Formatted format(byte[] bytes, String filename) {
        if (!planClient.isAvailable()) throw AiFormatException.notConfigured();
        List<SourceTable> tables = SourceFileReader.read(bytes, filename);

        byte[] template;
        try {
            template = templateService.generateTemplate();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        TemplateSchema schema = TemplateSchema.fromTemplate(template);

        String answer = planClient.requestPlan(PlanPrompt.SYSTEM_PROMPT,
                PlanPrompt.userMessage(schema, tables), PlanPrompt.PLAN_SCHEMA);
        MappingPlanParser.ParsedPlan parsed = MappingPlanParser.parse(answer, schema, tables);
        FormattedOutput output = PlanApplier.apply(parsed.plan(), parsed.repairs(), schema, tables);

        String intro = "Formatted by AI from \"" + safeName(filename) + "\". Check every yellow cell and the notes"
                + " below, then upload this workbook through Import portfolio. This Notes sheet is ignored by the import.";
        byte[] workbook = TemplateWorkbookWriter.write(template, schema, output, intro);

        Map<String, Integer> counts = new LinkedHashMap<>();
        for (TemplateSchema.SheetSpec s : schema.sheets()) counts.put(s.name(), output.rowCount(s.name()));
        int sourceRows = tables.stream().mapToInt(t -> t.rows().size()).sum();
        log.info("AI import format: ext={}, bytes={}, tables={}, sourceRows={}, out={}, flagged={}, repairs={}",
                SourceFileReader.extension(filename), bytes.length, tables.size(), sourceRows, counts,
                output.flaggedCells(), parsed.repairs().size());

        List<FormattedOutput.Note> notes = output.notes();
        return new Formatted(workbook, outputName(filename), counts, output.flaggedCells(), notes.size(),
                notes.size() > NOTES_IN_RESPONSE ? List.copyOf(notes.subList(0, NOTES_IN_RESPONSE)) : notes,
                parsed.plan().assumptions());
    }

    /**
     * The existing import's validation, run on a workbook without importing it: the same
     * {@link PortfolioImportService#validateAll} the upload runs first, in a read-only
     * transaction, scoped to the caller's organisation (its database checks — a property
     * or renter that already exists — use the ambient tenant).
     */
    @Transactional(readOnly = true)
    public PortfolioImportService.ValidationOutcome validate(byte[] xlsx) {
        Workbook wb;
        try {
            wb = WorkbookGuard.open(xlsx);
        } catch (BusinessRuleViolationException e) {
            throw AiFormatException.badFile(e.getMessage());
        }
        try (wb) {
            return importService.validateAll(wb);
        } catch (IOException e) {
            throw AiFormatException.badFile("This workbook could not be read");
        }
    }

    static String outputName(String filename) {
        String base = safeName(filename);
        int dot = base.lastIndexOf('.');
        if (dot > 0) base = base.substring(0, dot);
        return (base.isBlank() ? "portfolio" : base) + "-formatted.xlsx";
    }

    private static String safeName(String filename) {
        if (filename == null) return "upload";
        String f = filename.replace('\\', '/');
        f = f.substring(f.lastIndexOf('/') + 1).replaceAll("[^\\p{L}\\p{N} ._()-]", "_");
        return f.length() > 80 ? f.substring(0, 80) : f;
    }
}
