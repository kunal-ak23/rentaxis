package com.datagami.rentaxis.api;

import com.datagami.rentaxis.core.service.PortfolioImportService;
import com.datagami.rentaxis.core.service.PortfolioTemplateService;
import com.datagami.rentaxis.core.service.importpreview.ImportPreviewService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.ImportPreview;
import com.datagami.rentaxis.domain.repository.ImportJobRepository;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockMultipartFile;

import java.io.ByteArrayOutputStream;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Review of #528 (M2): when the import executor refuses the work, nothing is stranded.
 * A refused preview leaves its preview and job FAILED (uploading again starts afresh); a
 * refused Approve puts the preview back to READY, so pressing Approve again retries.
 */
@ExtendWith(MockitoExtension.class)
class ImportPreviewExecutorRejectedTest {

    @Mock PortfolioImportService importService;
    @Mock PortfolioTemplateService templateService;
    @Mock ImportJobRepository importJobRepository;
    @Mock ImportPreviewService previewService;

    PortfolioImportController controller;
    final UUID tenantId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        controller = new PortfolioImportController(importService, templateService, importJobRepository);
        controller.setPreviewService(previewService);
        TenantContextHolder.setTenantId(tenantId);
    }

    @AfterEach
    void clear() {
        TenantContextHolder.clear();
    }

    private static byte[] workbook() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            wb.createSheet("Properties");
            wb.write(out);
            return out.toByteArray();
        }
    }

    @Test
    void aPreviewTheExecutorRefusesIsMarkedFailedAndAnswers503() throws Exception {
        ImportPreview staged = new ImportPreview();
        UUID previewId = UUID.randomUUID();
        staged.setId(previewId);
        when(previewService.startWorkbook(eq(ImportPreview.Kind.CUTOVER), any(), any(), any())).thenReturn(staged);
        doThrow(new TaskRejectedException("full")).when(importService).previewAsync(previewId, tenantId);

        ResponseEntity<?> res = controller.previewCutOver(new MockMultipartFile("file", "c.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", workbook()));

        assertThat(res.getStatusCode().value()).isEqualTo(503);
        assertThat(((Map<?, ?>) res.getBody()).get("code")).isEqualTo(ImportPreviewService.BUSY_CODE);
        verify(previewService).failed(previewId, tenantId);
    }

    @Test
    void anApproveTheExecutorRefusesGoesBackToReadyAndAnswers503() {
        UUID previewId = UUID.randomUUID();
        when(previewService.approveWorkbook(eq(previewId), eq(ImportPreview.Kind.CUTOVER), any()))
                .thenReturn(new ImportPreviewService.Approved(previewId, UUID.randomUUID(), true));
        doThrow(new TaskRejectedException("full")).when(importService).applyPreviewAsync(eq(previewId), eq(tenantId), any());

        ResponseEntity<?> res = controller.approveCutOverPreview(previewId);

        assertThat(res.getStatusCode().value()).isEqualTo(503);
        assertThat(((Map<?, ?>) res.getBody()).get("code")).isEqualTo(ImportPreviewService.BUSY_CODE);
        verify(previewService).approvalNotStarted(previewId, tenantId);
    }
}
