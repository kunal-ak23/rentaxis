package com.datagami.rentaxis.core.service.aiformat;

import com.datagami.rentaxis.core.service.PortfolioTemplateService;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The schema is read from the live template, so template changes (a new column, a
 * rename, a new dropdown) reach the AI formatter with no edit to it.
 */
class TemplateSchemaTest {

    @Test
    void everySheetAndHeaderOfTheTemplateIsInTheSchemaInOrder() throws Exception {
        byte[] template = new PortfolioTemplateService().generateTemplate();
        TemplateSchema schema = TemplateSchema.fromTemplate(template);
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(template))) {
            assertThat(schema.sheets()).hasSize(wb.getNumberOfSheets());
            for (int s = 0; s < wb.getNumberOfSheets(); s++) {
                XSSFSheet sheet = wb.getSheetAt(s);
                Row header = sheet.getRow(0);
                List<String> headers = new ArrayList<>();
                for (int c = 0; c < header.getLastCellNum(); c++) headers.add(header.getCell(c).getStringCellValue());
                assertThat(schema.sheets().get(s).name()).isEqualTo(sheet.getSheetName());
                assertThat(schema.sheets().get(s).headers()).isEqualTo(headers);
            }
        }
    }

    @Test
    void dropdownsDatesAndRequiredHintsComeThrough() throws Exception {
        TemplateSchema schema = TemplateSchema.fromTemplate(new PortfolioTemplateService().generateTemplate());
        var emirate = schema.sheet("Properties").orElseThrow().column("Emirate").orElseThrow();
        assertThat(emirate.allowedValues()).contains("DUBAI", "SHARJAH");
        assertThat(emirate.kind()).isEqualTo(TemplateSchema.Kind.ENUM);
        assertThat(emirate.required()).isTrue();

        var contracts = schema.sheet("Tenancy Contracts").orElseThrow();
        assertThat(contracts.column("PaymentMethod").orElseThrow().allowedValues())
                .containsExactly("CHEQUE", "BANK_TRANSFER", "ONLINE", "CASH");
        assertThat(contracts.column("StartDate").orElseThrow().kind()).isEqualTo(TemplateSchema.Kind.DATE);
        assertThat(contracts.column("StartDate").orElseThrow().required()).isTrue();
        assertThat(contracts.column("EjariNumber").orElseThrow().required()).isFalse();
        assertThat(contracts.column("StartDate").orElseThrow().example()).isNotBlank();
    }

    @Test
    void aColumnAddedToATemplateIsPickedUpAndAMissingRequiredHintIsHarmless() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            XSSFSheet units = wb.createSheet("Units");
            Row h = units.createRow(0);
            String[] headers = {"PropertyName", "BuildingName", "UnitNumber", "Size", "AreaUnit"};
            for (int i = 0; i < headers.length; i++) h.createCell(i).setCellValue(headers[i]);
            var helper = units.getDataValidationHelper();
            units.addValidationData(helper.createValidation(
                    helper.createExplicitListConstraint(new String[]{"SQFT", "SQM"}),
                    new org.apache.poi.ss.util.CellRangeAddressList(1, 100, 4, 4)));
            var out = new java.io.ByteArrayOutputStream();
            wb.write(out);
            TemplateSchema schema = TemplateSchema.fromTemplate(out.toByteArray());
            var sheet = schema.sheet("Units").orElseThrow();
            assertThat(sheet.headers()).containsExactly(headers);
            assertThat(sheet.column("AreaUnit").orElseThrow().allowedValues()).containsExactly("SQFT", "SQM");
            assertThat(sheet.column("UnitNumber").orElseThrow().required()).isTrue();
        }
    }
}
