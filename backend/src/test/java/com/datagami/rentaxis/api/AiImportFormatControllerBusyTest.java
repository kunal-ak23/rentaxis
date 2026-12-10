package com.datagami.rentaxis.api;

import com.datagami.rentaxis.core.service.aiformat.AiFormatException;
import com.datagami.rentaxis.core.service.aiformat.AiImportFormatService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockMultipartFile;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A format request that finds every AI slot taken answers 429 with its own code, for the panel to word. */
class AiImportFormatControllerBusyTest {

    @AfterEach
    void clear() {
        TenantContextHolder.clear();
    }

    @Test
    void busyIsA429WithItsOwnCode() {
        AiImportFormatService service = mock(AiImportFormatService.class);
        when(service.isAvailable()).thenReturn(true);
        when(service.format(any(), any())).thenThrow(AiFormatException.busy());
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
}
