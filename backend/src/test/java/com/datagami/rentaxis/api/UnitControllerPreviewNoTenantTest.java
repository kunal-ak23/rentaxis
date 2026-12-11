package com.datagami.rentaxis.api;

import com.datagami.rentaxis.core.service.UnitCsvPreviewService;
import com.datagami.rentaxis.core.service.UnitService;
import com.datagami.rentaxis.core.service.importpreview.ImportPreviewService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockMultipartFile;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * Review of #528 (M7): the Units CSV preview routes answer 400 themselves when no
 * organisation is in context, and never reach the services that refuse unscoped work.
 * Over HTTP {@code OrganisationRequiredInterceptor} answers first (pinned in
 * {@code UnitCsvPreviewIT}); this pins the controller's own guard, so the routes stay
 * safe if that interceptor's allow-list ever admits them.
 */
@ExtendWith(MockitoExtension.class)
class UnitControllerPreviewNoTenantTest {

    @Mock UnitService unitService;
    @Mock UnitCsvPreviewService csvPreview;
    @Mock ImportPreviewService previewService;

    UnitController controller;

    @BeforeEach
    void setUp() {
        TenantContextHolder.clear();
        controller = new UnitController(unitService, null);
        controller.setCsvPreview(csvPreview);
        controller.setPreviewService(previewService);
    }

    @Test
    void everyPreviewRouteAnswers400WithNoOrganisation() {
        UUID id = UUID.randomUUID();
        Map<String, Supplier<ResponseEntity<?>>> calls = new LinkedHashMap<>();
        calls.put("preview", () -> controller.previewUnits(
                new MockMultipartFile("file", "u.csv", "text/csv", "unitNumber\nU-1\n".getBytes()), UUID.randomUUID(), null));
        calls.put("get", () -> controller.getUnitsPreview(id));
        calls.put("approve", () -> controller.approveUnitsPreview(id));
        calls.put("cancel", () -> controller.cancelUnitsPreview(id));
        calls.forEach((name, call) -> {
            ResponseEntity<?> res = call.get();
            assertThat(res.getStatusCode().value()).as(name).isEqualTo(400);
            assertThat(((Map<?, ?>) res.getBody()).get("message")).as(name).isEqualTo(PortfolioImportController.NO_TENANT);
        });
        verifyNoInteractions(csvPreview, previewService);
    }
}
