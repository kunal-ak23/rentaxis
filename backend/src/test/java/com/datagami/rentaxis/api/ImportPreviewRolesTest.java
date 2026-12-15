package com.datagami.rentaxis.api;

import org.junit.jupiter.api.Test;
import org.springframework.security.access.prepost.PreAuthorize;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Ruling 10 Dec 2026: the dry run adds routes, not roles. Every preview route answers to
 * exactly the roles of the upload it replaces (the Units CSV's are also exercised over
 * HTTP in {@code UnitCsvPreviewIT}).
 */
class ImportPreviewRolesTest {

    private static String roles(Class<?> c, String method) {
        Method m = Arrays.stream(c.getDeclaredMethods()).filter(x -> x.getName().equals(method)).findFirst()
                .orElseThrow(() -> new AssertionError("no method " + method));
        PreAuthorize p = m.getAnnotation(PreAuthorize.class);
        assertThat(p).as(method + " has @PreAuthorize").isNotNull();
        return p.value().replace(" ", "");
    }

    @Test
    void portfolioPreviewRoutesTakeTheUploadsRoles() {
        String upload = roles(PortfolioImportController.class, "importPortfolio");
        for (String m : List.of("previewPortfolio", "getPortfolioPreview", "approvePortfolioPreview", "cancelPortfolioPreview")) {
            assertThat(roles(PortfolioImportController.class, m)).as(m).isEqualTo(upload);
        }
    }

    /**
     * 15 Dec 2026: an import resolves a property the sheet leaves out to the
     * organisation's own (tenant-scoped). A property manager may only use the
     * properties assigned to them, so no workbook import is open to one at all.
     */
    @Test
    void noWorkbookImportIsOpenToAPropertyManager() {
        for (String m : List.of("importPortfolio", "previewPortfolio", "approvePortfolioPreview",
                "importCutOver", "previewCutOver", "approveCutOverPreview")) {
            assertThat(roles(PortfolioImportController.class, m)).as(m).doesNotContain("PROPERTY_MANAGER");
        }
        for (Method m : AiImportFormatController.class.getDeclaredMethods()) {
            PreAuthorize p = m.getAnnotation(PreAuthorize.class);
            if (p != null) assertThat(p.value()).as(m.getName()).doesNotContain("PROPERTY_MANAGER");
        }
    }

    @Test
    void cutoverPreviewRoutesTakeTheCutoverUploadsRoles() {
        String upload = roles(PortfolioImportController.class, "importCutOver");
        assertThat(upload).contains("ACCOUNTANT");
        for (String m : List.of("previewCutOver", "getCutOverPreview", "approveCutOverPreview", "cancelCutOverPreview")) {
            assertThat(roles(PortfolioImportController.class, m)).as(m).isEqualTo(upload);
        }
    }

    @Test
    void unitsCsvPreviewRoutesTakeTheBulkUploadsRoles() {
        String upload = roles(UnitController.class, "bulkUploadUnits");
        for (String m : List.of("previewUnits", "getUnitsPreview", "approveUnitsPreview", "cancelUnitsPreview")) {
            assertThat(roles(UnitController.class, m)).as(m).isEqualTo(upload);
        }
    }
}
