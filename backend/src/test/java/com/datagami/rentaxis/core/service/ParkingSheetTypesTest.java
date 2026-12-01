package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.ImportErrorDTO;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Changeset 198: the Parking sheet's optional Handicap, Visitor and EvCharging columns. */
class ParkingSheetTypesTest {

    private static Sheet sheet(Workbook wb, List<String> headers) {
        Sheet s = wb.createSheet("Parking");
        Row r = s.createRow(0);
        for (int i = 0; i < headers.size(); i++) r.createCell(i).setCellValue(headers.get(i));
        return s;
    }

    private static void row(Sheet s, String... values) {
        Row r = s.createRow(s.getLastRowNum() + 1);
        for (int i = 0; i < values.length; i++) r.createCell(i).setCellValue(values[i]);
    }

    @Test
    void theTypeColumnsAreReadAndCheckedWhenPresent() throws Exception {
        try (Workbook wb = new XSSFWorkbook()) {
            List<String> headers = new ArrayList<>(PortfolioSheets.PARKING_HEADERS);
            headers.addAll(ParkingSheet.TYPE_HEADERS);
            Sheet s = sheet(wb, headers);
            row(s, "Sample Tower", "", "P-1", "B1", "TRUE", "", "yes", "", "TRUE");
            row(s, "Sample Tower", "", "P-2", "B1", "TRUE", "", "FALSE", "1", "no");
            row(s, "Sample Tower", "", "P-3", "B1", "TRUE", "", "maybe", "", "");
            List<ImportErrorDTO> errors = new ArrayList<>();
            List<ParkingSheet.Row> rows = ParkingSheet.read(s, errors);

            assertThat(rows).hasSize(2);
            assertThat(rows.get(0).handicap()).isTrue();
            assertThat(rows.get(0).visitor()).isFalse();
            assertThat(rows.get(0).evCharging()).isTrue();
            assertThat(rows.get(1).handicap()).isFalse();
            assertThat(rows.get(1).visitor()).isTrue();
            assertThat(rows.get(1).evCharging()).isFalse();
            assertThat(errors).hasSize(1);
            assertThat(errors.getFirst().getRow()).isEqualTo(4);
            assertThat(errors.getFirst().getMessage()).isEqualTo("Handicap must be TRUE or FALSE");
        }
    }

    @Test
    void anOlderSheetWithoutTheColumnsLeavesTheTypesUnset() throws Exception {
        try (Workbook wb = new XSSFWorkbook()) {
            Sheet s = sheet(wb, PortfolioSheets.PARKING_HEADERS);
            row(s, "Sample Tower", "", "P-1", "B1", "TRUE", "");
            List<ImportErrorDTO> errors = new ArrayList<>();
            List<ParkingSheet.Row> rows = ParkingSheet.read(s, errors);
            assertThat(errors).isEmpty();
            assertThat(rows.getFirst().handicap()).isNull();
            assertThat(rows.getFirst().visitor()).isNull();
            assertThat(rows.getFirst().evCharging()).isNull();
        }
    }
}
