package com.datagami.rentaxis.api;

import com.datagami.rentaxis.core.service.UnitService;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.UnitStatus;
import com.datagami.rentaxis.domain.entity.enums.UnitType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockMultipartFile;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Tests the CSV parsing contract of {@code POST /api/v1/units/bulk}:
 * malformed rows (bad enum / bad number) must produce a 400 with row-level
 * error messages, not a bodyless 500.
 */
@ExtendWith(MockitoExtension.class)
class UnitControllerBulkUploadTest {

    @Mock
    UnitService service;

    UnitController controller;

    private final UUID propertyId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        controller = new UnitController(service);
    }

    private static MockMultipartFile csv(String content) {
        return new MockMultipartFile("file", "units.csv", "text/csv",
                content.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    @SuppressWarnings("unchecked")
    void validCsv_parsesRowsAndReturns200() {
        MockMultipartFile file = csv("""
                unitNumber,type,sizeSqft,expectedRent,status
                101,BHK1,850,55000,VACANT
                102,STUDIO,,,
                """);
        when(service.bulkCreateUnits(eq(propertyId), eq(null), any(), any())).thenAnswer(inv -> inv.getArgument(2));

        ResponseEntity<?> res = controller.bulkUploadUnits(file, propertyId, null);

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        ArgumentCaptor<List<Unit>> captor = ArgumentCaptor.forClass(List.class);
        verify(service).bulkCreateUnits(eq(propertyId), eq(null), captor.capture(), eq(List.of(2, 3)));
        List<Unit> units = captor.getValue();
        assertThat(units).hasSize(2);
        assertThat(units.get(0).getUnitNumber()).isEqualTo("101");
        assertThat(units.get(0).getType()).isEqualTo(UnitType.BHK1);
        assertThat(units.get(0).getSizeSqft()).isEqualByComparingTo(new BigDecimal("850"));
        assertThat(units.get(0).getExpectedRent()).isEqualByComparingTo(new BigDecimal("55000"));
        assertThat(units.get(0).getStatus()).isEqualTo(UnitStatus.VACANT);
        assertThat(units.get(1).getUnitNumber()).isEqualTo("102");
        assertThat(units.get(1).getType()).isEqualTo(UnitType.STUDIO);
    }

    @Test
    void invalidEnumAndNumber_returns400WithRowLevelErrors() {
        MockMultipartFile file = csv("""
                unitNumber,type,sizeSqft,expectedRent,status
                101,BHK4,850,55000,VACANT
                102,BHK2,not-a-number,55000,VACANT
                103,BHK1,900,60000,SOMEDAY
                """);

        ResponseEntity<?> res = controller.bulkUploadUnits(file, propertyId, null);

        assertThat(res.getStatusCode().value()).isEqualTo(400);
        Map<?, ?> body = (Map<?, ?>) res.getBody();
        assertThat(body).isNotNull();
        assertThat(body.get("message")).isEqualTo("CSV contains invalid rows");
        assertThat(body.get("errors")).isEqualTo(List.of(
                "Row 2: Invalid unit type 'BHK4'. Accepted: " + com.datagami.rentaxis.domain.entity.enums.UnitType.ACCEPTED_SPELLINGS,
                "Row 3: Invalid Size 'not-a-number'",
                "Row 4: Invalid status 'SOMEDAY'"));
        verify(service, never()).bulkCreateUnits(any(), any(), any(), any());
    }

    @Test
    void missingUnitNumber_returns400() {
        MockMultipartFile file = csv("""
                unitNumber,type,sizeSqft,expectedRent,status
                ,BHK1,850,55000,VACANT
                """);

        ResponseEntity<?> res = controller.bulkUploadUnits(file, propertyId, null);

        assertThat(res.getStatusCode().value()).isEqualTo(400);
        Map<?, ?> body = (Map<?, ?>) res.getBody();
        assertThat(body).isNotNull();
        assertThat(body.get("errors")).isEqualTo(List.of("Row 2: UnitNumber is required"));
        verify(service, never()).bulkCreateUnits(any(), any(), any(), any());
    }

    @Test
    void emptyFile_returns400WithMessage() {
        ResponseEntity<?> res = controller.bulkUploadUnits(csv(""), propertyId, null);

        assertThat(res.getStatusCode().value()).isEqualTo(400);
        Map<?, ?> body = (Map<?, ?>) res.getBody();
        assertThat(body).isNotNull();
        assertThat(body.get("message")).isEqualTo("CSV file is empty");
        verify(service, never()).bulkCreateUnits(any(), any(), any(), any());
    }

    /**
     * Break-it R3 ops3 F2 / data3 F5: the rules Add Unit applies hold per row — a
     * negative size or rent, and a rent with a third decimal (never rounded), are row
     * errors and nothing reaches the service.
     */
    @Test
    void negativeSizeNegativeRentAndThirdDecimal_areRowErrors() {
        MockMultipartFile file = csv("""
                unitNumber,type,sizeSqft,expectedRent,status
                OPS-B101,BHK1,-50,-9000,VACANT
                OPS-B102,BHK1,850,1000.555,VACANT
                OPS-B103,BHK1,0,-5000,VACANT
                OPS-B104,BHK1,850,1000.50,VACANT
                """);

        ResponseEntity<?> res = controller.bulkUploadUnits(file, propertyId, null);

        assertThat(res.getStatusCode().value()).isEqualTo(400);
        Map<?, ?> body = (Map<?, ?>) res.getBody();
        assertThat(body).isNotNull();
        assertThat(body.get("errors")).isEqualTo(List.of(
                "Row 2: Size must be greater than 0",
                "Row 2: Expected rent: Amounts cannot be negative",
                "Row 3: Expected rent: Amounts can have at most 2 decimal places",
                "Row 4: Size must be greater than 0",
                "Row 4: Expected rent: Amounts cannot be negative"));
        verify(service, never()).bulkCreateUnits(any(), any(), any(), any());
    }
    /** Break-it R3 data3 F4 (review round 2): a reader failure never echoes the exception text. */
    @Test
    @SuppressWarnings("unchecked")
    void anUnreadableFileIsASentenceWithAReferenceNotTheExceptionText() throws Exception {
        org.springframework.web.multipart.MultipartFile file = org.mockito.Mockito.mock(org.springframework.web.multipart.MultipartFile.class);
        when(file.isEmpty()).thenReturn(false);
        when(file.getInputStream()).thenThrow(new java.io.IOException("/var/lib/rentaxis/tmp/upload_7f3a.tmp (Permission denied)"));

        ResponseEntity<?> res = controller.bulkUploadUnits(file, propertyId, null);

        assertThat(res.getStatusCode().value()).isEqualTo(400);
        String message = String.valueOf(((Map<String, Object>) res.getBody()).get("message"));
        assertThat(message).startsWith("The file could not be read as a CSV").containsPattern("reference [0-9A-F]{8}$");
        assertThat(message).doesNotContain("/var/lib").doesNotContain("Permission denied");
        verify(service, never()).bulkCreateUnits(any(), any(), any(), any());
    }

    // ------------------------------------------------------------------
    // B3 (end-to-end run on main, 2026-12-06): a workbook on the CSV upload
    // ------------------------------------------------------------------

    private static final String NOT_CSV =
            "This file is not a CSV. Save the sheet as CSV (comma-separated), or use Properties \u2192 More \u2192 Add to Portfolio for an Excel workbook.";

    private static MockMultipartFile named(String name, byte[] bytes) {
        return new MockMultipartFile("file", name, "text/csv", bytes);
    }

    @SuppressWarnings("unchecked")
    private void assertRefusedAsNotCsv(ResponseEntity<?> res) {
        assertThat(res.getStatusCode().value()).isEqualTo(400);
        Map<String, Object> body = (Map<String, Object>) res.getBody();
        assertThat(body).isNotNull();
        assertThat(body.get("message")).isEqualTo(NOT_CSV);
        assertThat(body.get("code")).isEqualTo("import.notCsv");
        // One sentence about the file, never a row error per line of zip bytes.
        assertThat(body).doesNotContainKey("errors");
        verify(service, never()).bulkCreateUnits(any(), any(), any(), any());
    }

    /** The real thing: an .xlsx workbook, renamed .csv so the name cannot give it away. */
    @Test
    void anXlsxWorkbookIsRefusedAsNotACsv() throws Exception {
        byte[] xlsx = new com.datagami.rentaxis.core.service.PortfolioTemplateService().generateTemplate();
        assertRefusedAsNotCsv(controller.bulkUploadUnits(named("units.csv", xlsx), propertyId, null));
    }

    @Test
    void anOldXlsWorkbookIsRefusedAsNotACsv() throws Exception {
        byte[] xls;
        try (org.apache.poi.hssf.usermodel.HSSFWorkbook wb = new org.apache.poi.hssf.usermodel.HSSFWorkbook()) {
            var row = wb.createSheet("Units").createRow(0);
            row.createCell(0).setCellValue("UnitNumber");
            wb.getSheet("Units").createRow(1).createCell(0).setCellValue("101");
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            wb.write(out);
            xls = out.toByteArray();
        }
        assertThat(xls).startsWith((byte) 0xD0, (byte) 0xCF, (byte) 0x11, (byte) 0xE0);
        assertRefusedAsNotCsv(controller.bulkUploadUnits(named("units.xls", xls), propertyId, null));
    }

    @Test
    void anyOtherBinaryFileIsRefusedAsNotACsv() {
        byte[] binary = "unitNumber,type\n101,BHK1\n".getBytes(StandardCharsets.UTF_8);
        byte[] withNul = java.util.Arrays.copyOf(binary, binary.length + 4);   // trailing NULs
        assertRefusedAsNotCsv(controller.bulkUploadUnits(named("units.csv", withNul), propertyId, null));
    }

    /** The guard does not touch real text: a CSV saved by Excel with a UTF-8 BOM still imports. */
    @Test
    void aRealCsvWithAByteOrderMarkStillImports() {
        byte[] text = "unitNumber,type,sizeSqft,expectedRent,status\n101,BHK1,850,55000,VACANT\n"
                .getBytes(StandardCharsets.UTF_8);
        byte[] bom = new byte[text.length + 3];
        bom[0] = (byte) 0xEF; bom[1] = (byte) 0xBB; bom[2] = (byte) 0xBF;
        System.arraycopy(text, 0, bom, 3, text.length);
        when(service.bulkCreateUnits(eq(propertyId), eq(null), any(), any())).thenAnswer(inv -> inv.getArgument(2));

        ResponseEntity<?> res = controller.bulkUploadUnits(named("units.csv", bom), propertyId, null);

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        verify(service).bulkCreateUnits(eq(propertyId), eq(null), any(), eq(List.of(2)));
    }

    /** The sample a user downloads next to the upload is, of course, a CSV. */
    @Test
    void theDownloadableSampleIsNotMistakenForABinaryFile() {
        assertThat(com.datagami.rentaxis.core.service.UnitCsvImportService.notCsv(
                com.datagami.rentaxis.core.service.UnitCsvImportService.TEMPLATE.getBytes(StandardCharsets.UTF_8)))
                .isFalse();
    }
}
