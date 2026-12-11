package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.core.service.importpreview.ImportPlan;
import com.datagami.rentaxis.core.service.importpreview.ImportPreviewService;
import com.datagami.rentaxis.domain.entity.ImportPreview;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The Units CSV's dry run (ruling 10 Dec 2026): {@link #preview} plans the file and keeps
 * it; {@link #approve} plans the same bytes again under the preview's row lock, applies
 * them only when the plan is the one previewed, and records the result so a second
 * Approve is answered with it instead of importing again. Synchronous: a units file is
 * small, and the upload it replaces was synchronous too.
 */
@Service
public class UnitCsvPreviewService {

    private final UnitCsvImportService csv;
    private final ImportPreviewService previews;
    private final UnitRepository units;

    public UnitCsvPreviewService(UnitCsvImportService csv, ImportPreviewService previews, UnitRepository units) {
        this.csv = csv;
        this.previews = previews;
        this.units = units;
    }

    /** Approve's answer: the import's result, or the refusal because the data moved. */
    public record Approval(boolean stale, Map<String, Object> result) {}

    /** Plan the file and keep it. Writes nothing but the preview row. */
    @Transactional
    public ImportPreviewService.PreviewDTO preview(UUID propertyId, UUID buildingId, String fileName, byte[] bytes,
                                                   UUID userId) throws IOException {
        UnitCsvImportService.CsvPlan plan = plan(propertyId, buildingId, bytes);
        ImportPreview staged = previews.stageUnitsCsv(propertyId, buildingId, fileName, bytes, userId, plan.preview(),
                ImportPlan.fingerprint(bytes, plan.preview()));
        return previews.dto(staged);
    }

    /**
     * Approve: one transaction holding the preview's row. A plan that differs from the
     * previewed one marks the preview STALE (committed, so it cannot be approved later)
     * and writes nothing else.
     */
    @Transactional
    public Approval approve(UUID previewId, UUID userId) throws IOException {
        ImportPreview p = previews.lockUnitsCsvForApprove(previewId);
        if (p.getStatus() == ImportPreview.Status.APPROVED) {
            return new Approval(false, previews.dto(p).result());
        }
        UnitCsvImportService.CsvPlan again = plan(p.getPropertyId(), p.getBuildingId(), p.getFileBytes());
        if (!ImportPlan.fingerprint(p.getFileBytes(), again.preview()).equals(p.getPlanFingerprint())) {
            p.setStatus(ImportPreview.Status.STALE);
            p.setFileBytes(null);
            return new Approval(true, null);
        }
        Map<String, Object> result = csv.apply(p.getPropertyId(), again);
        previews.unitsCsvApproved(p, userId, result);
        return new Approval(false, result);
    }

    /**
     * The upload without a preview ({@code POST /units/bulk}, kept for scripts): the same
     * plan, applied at once when it has no errors — so it reuses an existing unit too.
     *
     * @return every row's unit, created or reused, in file order
     */
    @Transactional
    public List<Unit> importNow(UUID propertyId, UUID buildingId, UnitCsvImportService.Parsed parsed) {
        UnitCsvImportService.CsvPlan plan = csv.plan(propertyId, buildingId, parsed);
        if (!plan.ok()) throw new UnitRowsRejectedException(plan.errorLines());
        @SuppressWarnings("unchecked")
        List<UUID> ids = (List<UUID>) csv.apply(propertyId, plan).get("unitIds");
        Map<UUID, Unit> byId = new HashMap<>();
        for (Unit u : units.findAllById(ids)) byId.put(u.getId(), u);
        List<Unit> out = new ArrayList<>();
        for (UUID id : ids) out.add(byId.get(id));
        return out;
    }

    private UnitCsvImportService.CsvPlan plan(UUID propertyId, UUID buildingId, byte[] bytes) throws IOException {
        UnitCsvImportService.Parsed parsed = UnitCsvImportService.parse(new ByteArrayInputStream(bytes));
        return csv.plan(propertyId, buildingId, parsed);
    }
}
