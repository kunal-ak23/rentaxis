package com.datagami.rentaxis.core.service.aiformat;

import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.core.service.PortfolioImportService;
import com.datagami.rentaxis.core.service.PortfolioTemplateService;
import com.datagami.rentaxis.core.service.WorkbookGuard;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.ss.usermodel.Workbook;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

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
 *
 * <p>At most {@code azure.openai.import-format-max-concurrent} files are formatted at
 * once, server-wide. A model call can hold its request thread for minutes (timeout and
 * retry), so a request that finds every slot taken is refused at once ({@code BUSY})
 * rather than queued. One organisation holds at most
 * {@code azure.openai.import-format-max-concurrent-per-tenant} of those slots, so one
 * busy organisation cannot take them all. A slot is taken before the upload is copied
 * into memory: a refused request never reads its file.</p>
 */
@Slf4j
@Service
public class AiImportFormatService {

    /** How many notes the response body carries for the screen; the workbook's Notes sheet has them all. */
    static final int NOTES_IN_RESPONSE = 300;
    /** Files formatted at once when the property is not set. */
    static final int DEFAULT_MAX_CONCURRENT = 4;
    /** Files one organisation formats at once when the property is not set. */
    static final int DEFAULT_MAX_CONCURRENT_PER_TENANT = 2;
    /** The key for a call with no organisation (only tests make one: the endpoint needs an organisation). */
    private static final UUID NO_TENANT = new UUID(0, 0);

    private final PortfolioTemplateService templateService;
    private final ImportPlanClient planClient;
    private final PortfolioImportService importService;
    private final Semaphore slots;
    private final int maxPerTenant;
    /** Slots each organisation holds now; an entry is removed when its count returns to zero. */
    private final ConcurrentHashMap<UUID, Integer> heldByTenant = new ConcurrentHashMap<>();

    @Autowired
    public AiImportFormatService(PortfolioTemplateService templateService, ImportPlanClient planClient,
                                 PortfolioImportService importService,
                                 @Value("${azure.openai.import-format-max-concurrent:" + DEFAULT_MAX_CONCURRENT + "}")
                                 int maxConcurrent,
                                 @Value("${azure.openai.import-format-max-concurrent-per-tenant:"
                                         + DEFAULT_MAX_CONCURRENT_PER_TENANT + "}")
                                 int maxPerTenant) {
        this.templateService = templateService;
        this.planClient = planClient;
        this.importService = importService;
        this.slots = new Semaphore(Math.max(1, maxConcurrent));
        this.maxPerTenant = Math.max(1, maxPerTenant);
    }

    AiImportFormatService(PortfolioTemplateService templateService, ImportPlanClient planClient,
                          PortfolioImportService importService, int maxConcurrent) {
        this(templateService, planClient, importService, maxConcurrent, DEFAULT_MAX_CONCURRENT_PER_TENANT);
    }

    AiImportFormatService(PortfolioTemplateService templateService, ImportPlanClient planClient,
                          PortfolioImportService importService) {
        this(templateService, planClient, importService, DEFAULT_MAX_CONCURRENT);
    }

    /** The upload's bytes, read only once a slot is held. */
    @FunctionalInterface
    public interface Upload {
        byte[] bytes() throws IOException;
    }

    /**
     * The result. {@code cutoverSuggested}: a portfolio-path file that looks like a
     * building-handover cut-off sheet, which belongs on the cut-over path instead.
     * {@code cutoffDate}: the acquisition date the cut-over path used, "" otherwise.
     */
    public record Formatted(byte[] workbook, String fileName, Map<String, Integer> rowsPerSheet,
                            int flaggedCells, int noteCount, List<FormattedOutput.Note> notes,
                            List<String> assumptions, boolean cutoverSuggested, String cutoffDate) {
    }

    public boolean isAvailable() {
        return planClient.isAvailable();
    }

    public Formatted format(byte[] bytes, String filename) {
        try {
            return formatUpload(() -> bytes, filename);
        } catch (IOException e) {
            throw new UncheckedIOException(e); // never: the bytes are already in memory
        }
    }

    /**
     * Formats an upload whose bytes are read only after a slot is taken: a request refused
     * as {@code BUSY} never copies its file into memory, so the slots also bound how many
     * uploads are in memory at once.
     */
    public Formatted formatUpload(Upload upload, String filename) throws IOException {
        return formatUpload(upload, filename, PlanPrompt.Target.PORTFOLIO, null);
    }

    /**
     * {@link PlanPrompt.Target#CUTOVER}: a building-handover file into the cut-over
     * (acquisition) workbook. {@code cutoffDate} is the acquisition date the user typed, or
     * null to take the one the file states.
     */
    public Formatted formatUpload(Upload upload, String filename, PlanPrompt.Target target, LocalDate cutoffDate)
            throws IOException {
        if (!planClient.isAvailable()) throw AiFormatException.notConfigured();
        UUID tenant = TenantContextHolder.getTenantId();
        UUID key = tenant == null ? NO_TENANT : tenant;
        if (!acquireForTenant(key)) throw AiFormatException.busy();
        try {
            if (!slots.tryAcquire()) throw AiFormatException.busy();
            try {
                return target == PlanPrompt.Target.CUTOVER
                        ? formatCutoverHoldingSlot(upload.bytes(), filename, cutoffDate)
                        : formatHoldingSlot(upload.bytes(), filename);
            } finally {
                slots.release();
            }
        } finally {
            releaseForTenant(key);
        }
    }

    private boolean acquireForTenant(UUID key) {
        boolean[] taken = {false};
        heldByTenant.compute(key, (k, held) -> {
            int n = held == null ? 0 : held;
            if (n >= maxPerTenant) return held;
            taken[0] = true;
            return n + 1;
        });
        return taken[0];
    }

    private void releaseForTenant(UUID key) {
        heldByTenant.compute(key, (k, held) -> held == null || held <= 1 ? null : held - 1);
    }

    /** Organisations holding a slot now; for tests. */
    int tenantsHoldingSlots() {
        return heldByTenant.size();
    }

    private Formatted formatHoldingSlot(byte[] bytes, String filename) {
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
                parsed.plan().assumptions(), CutoffSheets.looksLikeCutoff(tables), "");
    }

    private Formatted formatCutoverHoldingSlot(byte[] bytes, String filename, LocalDate typedCutoff) {
        List<SourceTable> tables = SourceFileReader.read(bytes, filename);

        byte[] template;
        try {
            template = templateService.generateCutOverTemplate();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        TemplateSchema cutover = TemplateSchema.fromTemplate(template);
        TemplateSchema facts = AcquisitionSchema.schema();

        String answer = planClient.requestPlan(PlanPrompt.systemPrompt(PlanPrompt.Target.CUTOVER),
                PlanPrompt.userMessage(facts, tables), PlanPrompt.PLAN_SCHEMA);
        MappingPlanParser.ParsedPlan parsed = MappingPlanParser.parse(answer, facts, tables);
        FormattedOutput mapped = PlanApplier.apply(parsed.plan(), parsed.repairs(), facts, tables);

        LocalDate cutoff = typedCutoff;
        String dateSource = "as you entered it";
        if (cutoff == null && !parsed.plan().cutoffDate().isBlank()) {
            cutoff = LocalDate.parse(parsed.plan().cutoffDate());
            dateSource = "read from the file by the AI: check it";
        }
        if (cutoff == null) {
            throw AiFormatException.unmappable("The AI found no cut-off date in this file. Enter the cut-off"
                    + " (acquisition) date and format it again.");
        }
        FormattedOutput output = CutoverAssembler.assemble(mapped, cutover, cutoff, dateSource);

        String intro = "Formatted by AI from \"" + safeName(filename) + "\" for a building acquisition on " + cutoff
                + ". Check every highlighted cell (orange ones first; the notes below list each one with a link"
                + " to it and why), then upload this workbook under Finance > Import"
                + " Batches > Upload cut-over workbook and post it as an acquisition on " + cutoff + ". The import"
                + " reads only row 2 of this sheet, the cut-off date: the batch will not post as go-live or with"
                + " an earlier acquisition date.";
        byte[] workbook = TemplateWorkbookWriter.write(template, cutover, output, intro, cutoff);

        Map<String, Integer> counts = new LinkedHashMap<>();
        for (TemplateSchema.SheetSpec s : cutover.sheets()) counts.put(s.name(), output.rowCount(s.name()));
        int sourceRows = tables.stream().mapToInt(t -> t.rows().size()).sum();
        log.info("AI cut-over format: ext={}, bytes={}, tables={}, sourceRows={}, out={}, flagged={}, repairs={}",
                SourceFileReader.extension(filename), bytes.length, tables.size(), sourceRows, counts,
                output.flaggedCells(), parsed.repairs().size());

        List<FormattedOutput.Note> notes = output.notes();
        return new Formatted(workbook, outputName(filename), counts, output.flaggedCells(), notes.size(),
                notes.size() > NOTES_IN_RESPONSE ? List.copyOf(notes.subList(0, NOTES_IN_RESPONSE)) : notes,
                parsed.plan().assumptions(), false, cutoff.toString());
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
            throw AiFormatException.badFile(e.getMessage(), e.getCode());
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
