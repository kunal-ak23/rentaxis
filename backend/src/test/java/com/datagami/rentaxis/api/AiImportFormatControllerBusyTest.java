package com.datagami.rentaxis.api;

import com.datagami.rentaxis.core.service.PortfolioImportService;
import com.datagami.rentaxis.core.service.PortfolioTemplateService;
import com.datagami.rentaxis.core.service.aiformat.AiFormatException;
import com.datagami.rentaxis.core.service.aiformat.AiImportFormatService;
import com.datagami.rentaxis.core.service.aiformat.ImportPlanClient;
import com.datagami.rentaxis.core.service.aiformat.SourceFileReader;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.multipart.MultipartFile;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A format request that finds every AI slot taken answers 429 with its own code, for the
 * panel to word, and never copies its upload into memory; nor does one over the size limit.
 */
class AiImportFormatControllerBusyTest {

    @AfterEach
    void clear() {
        TenantContextHolder.clear();
    }

    @Test
    void busyIsA429WithItsOwnCode() throws Exception {
        AiImportFormatService service = mock(AiImportFormatService.class);
        when(service.isAvailable()).thenReturn(true);
        when(service.formatUpload(any(), any())).thenThrow(AiFormatException.busy());
        TenantContextHolder.setTenantId(UUID.randomUUID());

        ResponseEntity<?> res = new AiImportFormatController(service)
                .format(new MockMultipartFile("file", "roll.xlsx", null, new byte[]{1, 2, 3}));

        assertThat(res.getStatusCode().value()).isEqualTo(429);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) res.getBody();
        assertThat(body)
                .containsEntry("code", "aiFormat.busy")
                .containsEntry("error", AiFormatException.BUSY_MESSAGE);
    }

    @Test
    void aBusyRequestNeverReadsItsUpload() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ImportPlanClient held = new ImportPlanClient() {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public String requestPlan(String systemPrompt, String userMessage, String jsonSchema) {
                entered.countDown();
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return "{}"; // unmappable: the held request ends in a 422, which is fine here
            }
        };
        AiImportFormatService service = new AiImportFormatService(new PortfolioTemplateService(), held,
                mock(PortfolioImportService.class), 1, 1);
        AiImportFormatController controller = new AiImportFormatController(service);
        byte[] csv = "Unit,Rent\nG01,60000\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);

        CompletableFuture<ResponseEntity<?>> first = CompletableFuture.supplyAsync(() -> {
            TenantContextHolder.setTenantId(UUID.randomUUID());
            try {
                return controller.format(new MockMultipartFile("file", "roll.csv", null, csv));
            } finally {
                TenantContextHolder.clear();
            }
        });
        try {
            assertThat(entered.await(30, TimeUnit.SECONDS)).isTrue();
            TenantContextHolder.setTenantId(UUID.randomUUID());
            MultipartFile second = upload(csv.length);

            ResponseEntity<?> res = controller.format(second);

            assertThat(res.getStatusCode().value()).isEqualTo(429);
            verify(second, never()).getBytes();
            verify(second, never()).getInputStream();
        } finally {
            release.countDown();
        }
        first.get(60, TimeUnit.SECONDS);
    }

    @Test
    void anUploadOverTheSizeLimitIsRefusedBeforeItIsRead() throws Exception {
        AiImportFormatService service = mock(AiImportFormatService.class);
        when(service.isAvailable()).thenReturn(true);
        TenantContextHolder.setTenantId(UUID.randomUUID());
        MultipartFile big = upload(SourceFileReader.MAX_FILE_BYTES + 1);

        ResponseEntity<?> res = new AiImportFormatController(service).format(big);

        assertThat(res.getStatusCode().value()).isEqualTo(400);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) res.getBody();
        assertThat(body).containsEntry("code", "aiFormat.badFile").containsEntry("error", SourceFileReader.TOO_LARGE);
        verify(big, never()).getBytes();
        verify(big, never()).getInputStream();
        verify(service, never()).formatUpload(any(), any());
    }

    /** PR #561 review M1: a bad file whose sentence has its own code carries it, for the screen to translate. */
    @Test
    void aBadFileCarriesTheCodeOfItsSentence() throws Exception {
        AiImportFormatService service = mock(AiImportFormatService.class);
        when(service.isAvailable()).thenReturn(true);
        when(service.formatUpload(any(), any())).thenThrow(AiFormatException.badFile(
                com.datagami.rentaxis.core.service.WorkbookGuard.UNREADABLE,
                com.datagami.rentaxis.core.service.WorkbookGuard.UNREADABLE_CODE));
        TenantContextHolder.setTenantId(UUID.randomUUID());

        ResponseEntity<?> res = new AiImportFormatController(service)
                .format(new MockMultipartFile("file", "roll.xlsx", null, new byte[]{1, 2, 3}));

        assertThat(res.getStatusCode().value()).isEqualTo(400);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) res.getBody();
        assertThat(body)
                .containsEntry("code", "aiFormat.badFile")
                .containsEntry("detailCode", "import.workbookUnreadable")
                .containsEntry("error", com.datagami.rentaxis.core.service.WorkbookGuard.UNREADABLE);
    }

    /** A mock upload of {@code size} bytes whose content is never meant to be read. */
    private static MultipartFile upload(long size) throws Exception {
        MultipartFile file = mock(MultipartFile.class);
        when(file.isEmpty()).thenReturn(false);
        when(file.getSize()).thenReturn(size);
        when(file.getOriginalFilename()).thenReturn("roll.csv");
        when(file.getBytes()).thenReturn(new byte[(int) Math.min(size, 16)]);
        return file;
    }
}
