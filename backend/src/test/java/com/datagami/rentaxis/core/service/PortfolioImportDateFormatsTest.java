package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.ImportErrorDTO;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.repository.ImportJobRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.PropertyRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import org.apache.poi.ss.usermodel.Workbook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.UUID;

import static com.datagami.rentaxis.core.service.PortfolioImportErrorCellsTest.col;
import static com.datagami.rentaxis.core.service.PortfolioImportErrorCellsTest.roundTrip;
import static com.datagami.rentaxis.core.service.PortfolioImportServiceTest.addChequeRow;
import static com.datagami.rentaxis.core.service.PortfolioImportServiceTest.addChequesSheet;
import static com.datagami.rentaxis.core.service.PortfolioImportServiceTest.buildLegacyWorkbook;
import static com.datagami.rentaxis.core.service.PortfolioImportServiceTest.setCell;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 15 Dec 2026: a client's AI-formatted workbooks wrote dates year-first and with month
 * names, and the import refused every one with "Invalid date. Use DD/MM/YYYY…". A v1
 * workbook with such dates now validates with no date error.
 */
@ExtendWith(MockitoExtension.class)
class PortfolioImportDateFormatsTest {

    @Mock ImportJobRepository importJobRepository;
    @Mock PropertyRepository propertyRepository;
    @Mock RenterRepository renterRepository;
    @Mock UnitRepository unitRepository;
    @Mock LeaseRepository leaseRepository;
    @Mock PortfolioImportPersistService persistService;
    @Mock com.datagami.rentaxis.core.service.cutover.ContractImportValidator contractValidator;
    @Mock com.datagami.rentaxis.core.service.cutover.ContractImportPersistService contractPersistService;

    PortfolioImportService service;

    @BeforeEach
    void setUp() {
        service = new PortfolioImportService(importJobRepository, propertyRepository, renterRepository,
                unitRepository, leaseRepository, persistService, contractValidator, contractPersistService);
        TenantContextHolder.setTenantId(UUID.randomUUID());
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    /** One property, unit, tenant and lease, and one cheque for the year's rent, with these dates. */
    private static Workbook workbook(String start, String end, String due) {
        Workbook wb = buildLegacyWorkbook();
        for (String sheet : new String[]{"Properties", "Units", "Leases"}) {
            setCell(wb, sheet, 1, "PropertyName", "Tower A");
        }
        setCell(wb, "Renters", 1, "Name", "Test Tenant");
        setCell(wb, "Renters", 1, "Email", "test@example.com");
        setCell(wb, "Leases", 1, "RenterEmail", "test@example.com");
        setCell(wb, "Leases", 1, "StartDate", start);
        setCell(wb, "Leases", 1, "EndDate", end);
        addChequesSheet(wb);
        addChequeRow(wb, 1, "Tower A", "101", "test@example.com",
                "1", due, "", "C-1", "Sample Bank", "60000", "CHEQUE");
        return wb;
    }

    private static boolean isDateError(ImportErrorDTO e) {
        return (e.getField() != null && e.getField().toLowerCase().contains("date"))
                || (e.getMessage() != null && e.getMessage().contains("Invalid date"));
    }

    @Test
    void yearFirstLeaseDatesAndAMonthNameDueDateValidateWithNoDateError() throws Exception {
        Workbook wb = workbook("2026/01/15", "2027/01/14", "15-Jan-2026");
        // The cheque's own date as a number: a date column that lost its Excel format (15 Jan 2026).
        var cheques = wb.getSheet("Cheques");
        cheques.getRow(1).createCell(col(cheques, "ChequeOrPaymentDate")).setCellValue(46037d);

        var outcome = service.validateAll(roundTrip(wb));

        assertThat(outcome.errors()).as("no date errors").noneMatch(PortfolioImportDateFormatsTest::isDateError);
        assertThat(outcome.errors()).isEmpty();
        assertThat(outcome.warnings()).noneMatch(w -> w.getMessage() != null && w.getMessage().contains("month/day"));
    }

    @Test
    void theOtherUnambiguousFormsValidateToo() throws Exception {
        for (String[] dates : new String[][]{
                {"2026.01.15", "2027.01.14", "Jan 15, 2026"},
                {"15.01.2026", "14.01.2027", "15 January 2026"},
                {"January 15, 2026", "14 Jan 2027", "2026-01-15"}}) {
            var outcome = service.validateAll(roundTrip(workbook(dates[0], dates[1], dates[2])));
            assertThat(outcome.errors()).as(String.join(" | ", dates))
                    .noneMatch(PortfolioImportDateFormatsTest::isDateError);
        }
    }

    @Test
    void anImpossibleYearFirstDateIsStillRefusedAndTheMessageListsTheForms() throws Exception {
        var outcome = service.validateAll(roundTrip(workbook("2026/02/30", "2027/01/14", "15-Jan-2026")));

        assertThat(outcome.errors()).anySatisfy(e -> {
            assertThat(e.getSheet()).isEqualTo("Leases");
            assertThat(e.getField()).isEqualTo("StartDate");
            assertThat(e.getMessage()).startsWith("Invalid date. Use ").contains("YYYY/MM/DD").contains("15-Jan-2026");
        });
    }
}
