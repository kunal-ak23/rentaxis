package com.datagami.rentaxis.core.service.aiformat;

import com.datagami.rentaxis.api.dto.ImportErrorDTO;
import com.datagami.rentaxis.core.service.PortfolioImportPersistService;
import com.datagami.rentaxis.core.service.PortfolioImportService;
import com.datagami.rentaxis.core.service.PortfolioTemplateService;
import com.datagami.rentaxis.core.service.importpreview.ImportPlan;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.repository.ImportJobRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.PropertyRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;

/**
 * 15 Dec 2026: the client ran their file through the AI formatter, left the property
 * that already exists off it, and was told the property was missing. A workbook
 * exactly as the formatter writes it (the live template, its rows replaced) goes
 * through the same validator as an upload, so the unit types and the existing
 * property resolve the same way.
 */
@ExtendWith(MockitoExtension.class)
class FormattedWorkbookImportTest {

    @Mock ImportJobRepository importJobRepository;
    @Mock PropertyRepository propertyRepository;
    @Mock RenterRepository renterRepository;
    @Mock UnitRepository unitRepository;
    @Mock LeaseRepository leaseRepository;
    @Mock PortfolioImportPersistService persistService;
    @Mock com.datagami.rentaxis.core.service.cutover.ContractImportValidator contractValidator;
    @Mock com.datagami.rentaxis.core.service.cutover.ContractImportPersistService contractPersistService;

    PortfolioImportService service;
    final UUID tenantId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        service = new PortfolioImportService(importJobRepository, propertyRepository, renterRepository,
                unitRepository, leaseRepository, persistService, contractValidator, contractPersistService);
        TenantContextHolder.setTenantId(tenantId);
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    @Test
    void aFormattedWorkbookWithoutTheExistingPropertyAndWith1BHK_validatesClean() throws Exception {
        Property held = new Property();
        held.setId(UUID.randomUUID());
        held.setNameEn("Tower A");
        held.setTenantId(tenantId);
        lenient().when(propertyRepository.findByTenantIdAndNameEnLowerIn(eq(tenantId), anyCollection()))
                .thenReturn(List.of(held));

        byte[] template = new PortfolioTemplateService().generateTemplate();
        TemplateSchema schema = TemplateSchema.fromTemplate(template);
        SourceTable t = new SourceTable("S", List.of(List.of("Unit", "Type"),
                List.of("101", "1BHK"), List.of("102", "2 Bedroom")));
        // The model's plan: the property as a constant on Units, no Properties target at all.
        String plan = """
                {"canExpress":true,"reason":"","sources":[],"assumptions":[],
                 "targets":[{"sheet":"Units","sourceSheet":"S","dedupeBy":[],"groups":[],
                  "columns":[%s,%s,%s]}]}""".formatted(
                ClientStyleFixture.constant("PropertyName", "Tower A", "HIGH"),
                ClientStyleFixture.src("UnitNumber", "A"), ClientStyleFixture.src("UnitType", "B"));
        var parsed = MappingPlanParser.parse(plan, schema, List.of(t));
        FormattedOutput out = PlanApplier.apply(parsed.plan(), parsed.repairs(), schema, List.of(t));
        byte[] formatted = TemplateWorkbookWriter.write(template, schema, out, "test");

        try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(formatted))) {
            assertThat(wb.getSheet("Properties").getLastRowNum()).as("no Properties rows").isZero();
            PortfolioImportService.ValidationOutcome v = service.validateAll(wb);
            assertThat(v.errors()).extracting(ImportErrorDTO::getField).doesNotContain("PropertyName", "UnitType");
            assertThat(v.warnings()).anySatisfy(w -> {
                assertThat(w.getSheet()).isEqualTo("Units");
                assertThat(w.getMessage()).isEqualTo(ImportPlan.reusedProperty("Tower A"));
                assertThat(w.getSeverity()).isEqualTo(ImportErrorDTO.Severity.WARNING);
            });
        }
    }
}
