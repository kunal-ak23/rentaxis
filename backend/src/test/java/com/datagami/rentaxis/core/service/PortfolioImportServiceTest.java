package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.ImportErrorDTO;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.ImportJob;
import com.datagami.rentaxis.domain.repository.ImportJobRepository;
import com.datagami.rentaxis.domain.repository.PropertyRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import com.datagami.rentaxis.core.service.importpreview.ImportPlan;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.ByteArrayOutputStream;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PortfolioImportServiceTest {

    @Mock ImportJobRepository importJobRepository;
    @Mock PropertyRepository propertyRepository;
    @Mock RenterRepository renterRepository;
    @Mock com.datagami.rentaxis.domain.repository.UnitRepository unitRepository;
    @Mock com.datagami.rentaxis.domain.repository.LeaseRepository leaseRepository;
    @Mock PortfolioImportPersistService persistService;
    // The v2 cut-over collaborators: this test only exercises v1 workbooks (no
    // Contracts sheet), so neither is reached — but the constructor takes them.
    @Mock com.datagami.rentaxis.core.service.cutover.ContractImportValidator contractValidator;
    @Mock com.datagami.rentaxis.core.service.cutover.ContractImportPersistService contractPersistService;

    PortfolioImportService service;

    @BeforeEach
    void setUp() {
        service = new PortfolioImportService(importJobRepository, propertyRepository, renterRepository,
                unitRepository, leaseRepository, persistService, contractValidator, contractPersistService);
        // validateDbConflicts (called by validateAll) now uses the explicit
        // tenant-scoped repository methods and refuses to run without a
        // tenant context — set one up so the validator can proceed.
        TenantContextHolder.setTenantId(UUID.randomUUID());
        lenient().when(propertyRepository.findByTenantIdAndNameEnIn(any(), anyCollection())).thenReturn(Collections.emptyList());
        lenient().when(renterRepository.findByTenantIdAndEmailIn(any(), anyCollection())).thenReturn(Collections.emptyList());
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    @Test
    void oldTemplate_withoutNewColumns_parsesWithoutErrors() {
        Workbook wb = buildLegacyWorkbook();

        List<ImportErrorDTO> errors = service.validateAll(wb).errors();

        assertThat(errors)
                .as("legacy 10-column Leases sheet must not surface errors about new headers")
                .extracting(ImportErrorDTO::getField)
                .doesNotContain(
                        "MonthlyRent", "Status", "AdminFee", "ParkingRemoteFee",
                        "RentVatApplicable", "AdminFeeVatApplicable",
                        "SecurityDepositVatApplicable", "ParkingRemoteVatApplicable",
                        "DepositPaymentMethod", "AgreementDate",
                        "BookingDeposit_Amount", "BookingDeposit_Number",
                        "BookingDeposit_Date", "BookingDeposit_Bank");
    }

    @Test
    void unitsSheetDewaPremiseNo_nonDigitsIsARowErrorOnTheDewaColumn() {
        Workbook wb = buildLegacyWorkbook();
        setCell(wb, "Units", 1, "DewaPremiseNo", "12AB");
        List<ImportErrorDTO> errors = service.validateAll(wb).errors();
        assertThat(errors).anySatisfy(e -> {
            assertThat(e.getSheet()).isEqualTo("Units");
            assertThat(e.getRow()).isEqualTo(2);
            assertThat(e.getField()).isEqualTo("DewaPremiseNo");
        });
    }

    @Test
    void unitsSheetDewaPremiseNo_validOrBlankIsAccepted() {
        Workbook wb = buildLegacyWorkbook();
        setCell(wb, "Units", 1, "DewaPremiseNo", "123456789");
        assertThat(service.validateAll(wb).errors()).extracting(ImportErrorDTO::getField).doesNotContain("DewaPremiseNo");
        setCell(wb, "Units", 1, "DewaPremiseNo", "");
        assertThat(service.validateAll(wb).errors()).extracting(ImportErrorDTO::getField).doesNotContain("DewaPremiseNo");
    }

    /** Break-it R2 money2 review N2: a contract the ledger could not date is a row error at preview. */
    @Test
    void aLeaseDatedBefore2000IsARowError() {
        Workbook wb = buildLegacyWorkbook();
        setCell(wb, "Leases", 1, "StartDate", "1999-12-31");
        setCell(wb, "Leases", 1, "EndDate", "2000-12-30");
        List<ImportErrorDTO> errors = service.validateAll(wb).errors();
        assertThat(errors).anySatisfy(e -> {
            assertThat(e.getField()).isEqualTo("StartDate");
            assertThat(e.getMessage()).contains("outside 2000-01-01 to 2099-12-31");
        });
        assertThat(errors).extracting(ImportErrorDTO::getField).doesNotContain("EndDate");
    }

    @Test
    void rentXor_bothSet_isError() {
        Workbook wb = buildLegacyWorkbook();
        setCell(wb, "Leases", 1, "MonthlyRent", "5000");

        List<ImportErrorDTO> errors = service.validateAll(wb).errors();

        assertThat(errors).anySatisfy(e -> {
            assertThat(e.getSheet()).isEqualTo("Leases");
            assertThat(e.getField()).isIn("RentAmount", "MonthlyRent");
            assertThat(e.getMessage()).containsIgnoringCase("exactly one");
        });
    }

    @Test
    void rentXor_neitherSet_isError() {
        Workbook wb = buildLegacyWorkbook();
        clearCell(wb, "Leases", 1, "RentAmount");

        List<ImportErrorDTO> errors = service.validateAll(wb).errors();

        assertThat(errors).anySatisfy(e -> {
            assertThat(e.getSheet()).isEqualTo("Leases");
            assertThat(e.getField()).isIn("RentAmount", "MonthlyRent");
            assertThat(e.getMessage()).containsIgnoringCase("exactly one");
        });
    }

    @Test
    void status_invalidValue_isError() {
        Workbook wb = buildLegacyWorkbook();
        setCell(wb, "Leases", 1, "Status", "PENDING");

        List<ImportErrorDTO> errors = service.validateAll(wb).errors();

        assertThat(errors).anySatisfy(e -> {
            assertThat(e.getSheet()).isEqualTo("Leases");
            assertThat(e.getField()).isEqualTo("Status");
        });
    }

    @Test
    void status_blankDefaultsToActive_noError() {
        Workbook wb = buildLegacyWorkbook();
        setCell(wb, "Leases", 1, "Status", "");

        List<ImportErrorDTO> errors = service.validateAll(wb).errors();

        assertThat(errors).extracting(ImportErrorDTO::getField).doesNotContain("Status");
    }

    @Test
    void status_acceptsActiveAndDraft() {
        for (String value : new String[]{"ACTIVE", "DRAFT", "active", "draft"}) {
            Workbook wb = buildLegacyWorkbook();
            setCell(wb, "Leases", 1, "Status", value);
            List<ImportErrorDTO> errors = service.validateAll(wb).errors();
            assertThat(errors).extracting(ImportErrorDTO::getField).doesNotContain("Status");
        }
    }

    @Test
    void paymentMethod_acceptsBankTransferAndCash() {
        for (String method : new String[]{"BANK_TRANSFER", "CASH", "CHEQUE", "ONLINE"}) {
            Workbook wb = buildLegacyWorkbook();
            setCell(wb, "Leases", 1, "PaymentMethod", method);
            List<ImportErrorDTO> errors = service.validateAll(wb).errors();
            assertThat(errors).extracting(ImportErrorDTO::getField).doesNotContain("PaymentMethod");
        }
    }

    @Test
    void depositPaymentMethod_invalidValue_isError() {
        Workbook wb = buildLegacyWorkbook();
        setCell(wb, "Leases", 1, "DepositPaymentMethod", "BITCOIN");

        List<ImportErrorDTO> errors = service.validateAll(wb).errors();

        assertThat(errors).anySatisfy(e -> {
            assertThat(e.getSheet()).isEqualTo("Leases");
            assertThat(e.getField()).isEqualTo("DepositPaymentMethod");
        });
    }

    @Test
    void bookingDeposit_partialFill_isError() {
        Workbook wb = buildLegacyWorkbook();
        setCell(wb, "Leases", 1, "BookingDeposit_Amount", "10000");
        setCell(wb, "Leases", 1, "BookingDeposit_Number", "BD-1");
        setCell(wb, "Leases", 1, "BookingDeposit_Date", "2026-02-15");
        // Bank intentionally left blank.

        List<ImportErrorDTO> errors = service.validateAll(wb).errors();

        assertThat(errors).anySatisfy(e -> {
            assertThat(e.getSheet()).isEqualTo("Leases");
            assertThat(e.getField()).isEqualTo("BookingDeposit_Amount");
            assertThat(e.getMessage()).containsIgnoringCase("together");
        });
    }

    @Test
    void bookingDeposit_zeroAmount_isError() {
        Workbook wb = buildLegacyWorkbook();
        setCell(wb, "Leases", 1, "BookingDeposit_Amount", "0");
        setCell(wb, "Leases", 1, "BookingDeposit_Number", "BD-1");
        setCell(wb, "Leases", 1, "BookingDeposit_Date", "2026-02-15");
        setCell(wb, "Leases", 1, "BookingDeposit_Bank", "Emirates NBD");

        List<ImportErrorDTO> errors = service.validateAll(wb).errors();

        assertThat(errors).anySatisfy(e -> {
            assertThat(e.getField()).isEqualTo("BookingDeposit_Amount");
            assertThat(e.getMessage()).containsIgnoringCase("> 0");
        });
    }

    @Test
    void agreementDate_unparseable_isError() {
        Workbook wb = buildLegacyWorkbook();
        setCell(wb, "Leases", 1, "AgreementDate", "not-a-date");

        List<ImportErrorDTO> errors = service.validateAll(wb).errors();

        assertThat(errors).anySatisfy(e -> {
            assertThat(e.getField()).isEqualTo("AgreementDate");
        });
    }

    @Test
    void adminFee_negative_isError() {
        Workbook wb = buildLegacyWorkbook();
        setCell(wb, "Leases", 1, "AdminFee", "-100");

        List<ImportErrorDTO> errors = service.validateAll(wb).errors();

        assertThat(errors).anySatisfy(e -> {
            assertThat(e.getField()).isEqualTo("AdminFee");
            assertThat(e.getMessage()).containsIgnoringCase("negative");
        });
    }

    @Test
    void parkingRemoteFee_nonNumeric_isError() {
        Workbook wb = buildLegacyWorkbook();
        setCell(wb, "Leases", 1, "ParkingRemoteFee", "free");

        List<ImportErrorDTO> errors = service.validateAll(wb).errors();

        assertThat(errors).anySatisfy(e -> assertThat(e.getField()).isEqualTo("ParkingRemoteFee"));
    }

    @Test
    void vatToggle_invalidBool_isAWarning_notAnError() {
        // Client report, 15 Dec 2026 (coordinator ruling): ignored, the property type decides.
        Workbook wb = buildLegacyWorkbook();
        setCell(wb, "Leases", 1, "RentVatApplicable", "maybe");

        var result = service.validateAll(wb);

        assertThat(result.errors()).noneSatisfy(e -> assertThat(e.getField()).isEqualTo("RentVatApplicable"));
        assertThat(result.warnings()).anySatisfy(e -> assertThat(e.getField()).isEqualTo("RentVatApplicable"));
    }

    @Test
    void vatToggle_acceptsTrueFalseYesNo10() {
        for (String value : new String[]{"true", "false", "yes", "no", "1", "0", "TRUE", ""}) {
            Workbook wb = buildLegacyWorkbook();
            setCell(wb, "Leases", 1, "RentVatApplicable", value);
            List<ImportErrorDTO> errors = service.validateAll(wb).errors();
            assertThat(errors)
                    .as("VAT toggle should accept '%s'", value)
                    .extracting(ImportErrorDTO::getField)
                    .doesNotContain("RentVatApplicable");
        }
    }

    @Test
    void chequesSheet_absent_isFine() {
        // Legacy workbook has no Cheques sheet — must validate cleanly.
        Workbook wb = buildLegacyWorkbook();
        List<ImportErrorDTO> errors = service.validateAll(wb).errors();
        assertThat(errors).extracting(ImportErrorDTO::getSheet).doesNotContain("Cheques");
    }

    @Test
    void chequesSheet_referencingMissingLease_isError() {
        Workbook wb = buildLegacyWorkbook();
        addChequesSheet(wb);
        addChequeRow(wb, 1, "Marina Heights", "999", "ahmed@email.com",
                "1", "2026-01-01", "2026-01-01", "C-1", "Emirates NBD", "5000", "CHEQUE");

        List<ImportErrorDTO> errors = service.validateAll(wb).errors();

        assertThat(errors).anySatisfy(e -> {
            assertThat(e.getSheet()).isEqualTo("Cheques");
            assertThat(e.getField()).isEqualTo("PropertyName");
            assertThat(e.getMessage()).containsIgnoringCase("no leases row matches");
        });
    }

    @Test
    void chequesSheet_duplicateInstallmentNo_isError() {
        Workbook wb = buildLegacyWorkbook();
        addChequesSheet(wb);
        addChequeRow(wb, 1, "Marina Heights", "101", "ahmed@email.com",
                "1", "2026-01-01", "2026-01-01", "C-1", "Emirates NBD", "30000", "CHEQUE");
        addChequeRow(wb, 2, "Marina Heights", "101", "ahmed@email.com",
                "1", "2026-04-01", "2026-04-01", "C-2", "Emirates NBD", "30000", "CHEQUE");

        List<ImportErrorDTO> errors = service.validateAll(wb).errors();

        assertThat(errors).anySatisfy(e -> {
            assertThat(e.getSheet()).isEqualTo("Cheques");
            assertThat(e.getField()).isEqualTo("InstallmentNo");
            assertThat(e.getMessage()).containsIgnoringCase("duplicate");
        });
    }

    @Test
    void chequesSheet_sumNotEqualTotalRent_isImportedAsGivenWithAWarning() {
        Workbook wb = buildLegacyWorkbook();
        addChequesSheet(wb);
        // legacy lease has RentAmount=60000 → expect cheques to sum to 60000.
        addChequeRow(wb, 1, "Marina Heights", "101", "ahmed@email.com",
                "1", "2026-01-01", "2026-01-01", "C-1", "Emirates NBD", "20000", "CHEQUE");
        addChequeRow(wb, 2, "Marina Heights", "101", "ahmed@email.com",
                "2", "2026-07-01", "2026-07-01", "C-2", "Emirates NBD", "20000", "CHEQUE");

        var result = service.validateAll(wb);

        // Changeset 228 (Kunal's ruling, 15 Dec 2026): imported as given, said in the dry run.
        assertThat(result.errors()).isEmpty();
        assertThat(result.warnings()).anySatisfy(e -> {
            // On the contract's row (partial import drops the contract with its cheques).
            assertThat(e.getSheet()).isEqualTo("Leases");
            assertThat(e.getRow()).isEqualTo(2);
            assertThat(e.getField()).isEqualTo("Cheques");
            assertThat(e.getMessage()).contains("do not match its rent")
                    .contains("rent total 60,000.00, Cheques rows add up to 40,000.00, difference 20,000.00 short")
                    .contains("Imported as given; the difference stays on the tenant's account (a balance due of 20,000.00)");
        });
    }

    @Test
    void chequesSheet_chequeRowMissingChequeNumber_isError_whenMethodIsCheque() {
        Workbook wb = buildLegacyWorkbook();
        addChequesSheet(wb);
        addChequeRow(wb, 1, "Marina Heights", "101", "ahmed@email.com",
                "1", "2026-01-01", "2026-01-01", "", "Emirates NBD", "60000", "CHEQUE");

        List<ImportErrorDTO> errors = service.validateAll(wb).errors();

        assertThat(errors).anySatisfy(e -> {
            assertThat(e.getSheet()).isEqualTo("Cheques");
            assertThat(e.getField()).isEqualTo("UniqueId");
        });
    }

    /** Changeset 210 (7 Dec 2026 ruling): every CHEQUE row carries its MICR line's routing and account numbers. */
    @Test
    void chequesSheet_chequeRowWithoutRoutingOrAccount_isRefusedOnThatRow() {
        Workbook wb = buildLegacyWorkbook();
        addChequesSheet(wb);
        addChequeRow(wb, 1, "Marina Heights", "101", "ahmed@email.com",
                "1", "2026-01-01", "2026-01-01", "C-1", "Emirates NBD", "30000", "CHEQUE");
        addChequeRow(wb, 2, "Marina Heights", "101", "ahmed@email.com",
                "2", "2026-07-01", "2026-07-01", "C-2", "Emirates NBD", "30000", "CHEQUE");
        setCell(wb, "Cheques", 1, "RoutingNo", "");
        setCell(wb, "Cheques", 2, "AccountNo", "12-34");

        List<ImportErrorDTO> errors = service.validateAll(wb).errors();

        assertThat(errors).filteredOn(e -> "Cheques".equals(e.getSheet()))
                .extracting(ImportErrorDTO::getRow, ImportErrorDTO::getField)
                .contains(org.assertj.core.groups.Tuple.tuple(2, "RoutingNo"),
                        org.assertj.core.groups.Tuple.tuple(3, "AccountNo"));
    }

    /**
     * Owner ruling 14 Dec 2026: the portfolio import still requires both numbers (a blank one
     * stays an error, not a warning), and an all-zero placeholder is refused here too.
     */
    @Test
    void chequesSheet_blankMicrStaysAnError_andAnAllZeroPlaceholderIsRefused() {
        Workbook wb = buildLegacyWorkbook();
        addChequesSheet(wb);
        addChequeRow(wb, 1, "Marina Heights", "101", "ahmed@email.com",
                "1", "2026-01-01", "2026-01-01", "C-1", "Emirates NBD", "30000", "CHEQUE");
        addChequeRow(wb, 2, "Marina Heights", "101", "ahmed@email.com",
                "2", "2026-07-01", "2026-07-01", "C-2", "Emirates NBD", "30000", "CHEQUE");
        setCell(wb, "Cheques", 1, "RoutingNo", "000000000");
        setCell(wb, "Cheques", 2, "AccountNo", "");

        var outcome = service.validateAll(wb);

        assertThat(outcome.errors()).filteredOn(e -> "Cheques".equals(e.getSheet()) && e.getRow() == 2)
                .singleElement().satisfies(e -> {
                    assertThat(e.getField()).isEqualTo("RoutingNo");
                    assertThat(e.getMessage()).contains("is all zeros, which is a placeholder")
                            .doesNotContain("leave the cell blank");
                });
        assertThat(outcome.errors()).filteredOn(e -> "Cheques".equals(e.getSheet()) && e.getRow() == 3)
                .singleElement().satisfies(e -> assertThat(e.getMessage()).contains("AccountNo is required on a cheque row"));
        assertThat(outcome.warnings()).noneMatch(w -> w.getMessage().contains("routing/account missing"));
    }

    /**
     * Review of #526: a blank Method takes the lease's PaymentMethod in the validator and
     * the persist alike, and every row that resolves to a cheque is asked for the pair.
     */
    @Test
    void chequesSheet_blankMethodResolvesLikeThePersist_andAChequeRowIsAskedForTheMicrPair() {
        assertThat(PortfolioImportPersistService.resolvedMethod("", "")).isEqualTo("CHEQUE");
        assertThat(PortfolioImportPersistService.resolvedMethod(null, "bank_transfer")).isEqualTo("BANK_TRANSFER");
        assertThat(PortfolioImportPersistService.resolvedMethod(" cash ", "CHEQUE")).isEqualTo("CASH");
        assertThat(PortfolioImportPersistService.isPdcMethod("CHEQUE")).isTrue();
        assertThat(PortfolioImportPersistService.isPdcMethod("BANK_TRANSFER")).isFalse();
        assertThat(PortfolioImportPersistService.isPdcMethod("CASH")).isFalse();

        // A cheque lease: the blank-Method row is a cheque, so its missing pair is refused.
        Workbook wb = buildLegacyWorkbook();
        addChequesSheet(wb);
        addChequeRow(wb, 1, "Marina Heights", "101", "ahmed@email.com",
                "1", "2026-01-01", "2026-01-01", "C-1", "Emirates NBD", "60000", "");
        setCell(wb, "Cheques", 1, "RoutingNo", "");
        setCell(wb, "Cheques", 1, "AccountNo", "");
        assertThat(service.validateAll(wb).errors()).filteredOn(e -> "Cheques".equals(e.getSheet()))
                .extracting(ImportErrorDTO::getField).contains("RoutingNo", "AccountNo");

        // A transfer lease: the blank-Method row is a transfer, which carries no MICR line.
        Workbook transfer = buildLegacyWorkbook();
        setCell(transfer, "Leases", 1, "PaymentMethod", "BANK_TRANSFER");
        addChequesSheet(transfer);
        addChequeRow(transfer, 1, "Marina Heights", "101", "ahmed@email.com",
                "1", "2026-01-01", "2026-01-01", "", "Emirates NBD", "60000", "");
        setCell(transfer, "Cheques", 1, "RoutingNo", "");
        setCell(transfer, "Cheques", 1, "AccountNo", "");
        assertThat(service.validateAll(transfer).errors()).extracting(ImportErrorDTO::getField)
                .doesNotContain("RoutingNo", "AccountNo");
    }

    /**
     * Review of #526: a routing or account cell Excel holds as a number is refused with
     * the format-as-Text message, never padded back to 9 digits and accepted.
     */
    @Test
    void chequesSheet_numericMicrCellsAreRefusedNotPadded() {
        Workbook wb = buildLegacyWorkbook();
        addChequesSheet(wb);
        addChequeRow(wb, 1, "Marina Heights", "101", "ahmed@email.com",
                "1", "2026-01-01", "2026-01-01", "C-1", "Emirates NBD", "60000", "CHEQUE");
        Row row = wb.getSheet("Cheques").getRow(1);
        row.getCell(10).setCellValue(30262012d);      // 302620122 typed as an 8-digit number
        row.getCell(11).setCellValue(101234567001d);  // the account's leading zero gone

        assertThat(ChequeMicrColumns.routing(row, 10)).as("no guessed leading zero").isEqualTo("30262012");
        List<ImportErrorDTO> errors = service.validateAll(wb).errors();
        assertThat(errors).filteredOn(e -> "Cheques".equals(e.getSheet()) && "RoutingNo".equals(e.getField()))
                .singleElement().satisfies(e -> assertThat(e.getMessage())
                        .contains("Format the RoutingNo column as Text so leading zeros are kept"));
        assertThat(errors).filteredOn(e -> "Cheques".equals(e.getSheet()) && "AccountNo".equals(e.getField()))
                .singleElement().satisfies(e -> assertThat(e.getMessage())
                        .contains("Format the AccountNo column as Text so leading zeros are kept"));
    }

    @Test
    void chequesSheet_fromTheOldTemplate_refusesEachChequeRowAndNamesTheNewTemplate() {
        Workbook wb = buildLegacyWorkbook();
        Sheet sheet = wb.createSheet("Cheques");
        writeRow(sheet, 0, "PropertyName", "UnitNumber", "RenterEmail",
                "InstallmentNo", "DueDate", "ChequeOrPaymentDate", "UniqueId", "Bank", "Amount", "Method");
        writeRow(sheet, 1, "Marina Heights", "101", "ahmed@email.com",
                "1", "2026-01-01", "2026-01-01", "C-1", "Emirates NBD", "60000", "CHEQUE");

        List<ImportErrorDTO> errors = service.validateAll(wb).errors();

        assertThat(errors).filteredOn(e -> "Cheques".equals(e.getSheet()) && e.getRow() == 2)
                .anySatisfy(e -> assertThat(e.getMessage())
                        .contains("older template").contains("Download the new template"));
    }

    @Test
    void bookingDeposit_needsItsRoutingAndAccountNumbers() {
        Workbook wb = buildLegacyWorkbook();
        setCell(wb, "Leases", 1, "BookingDeposit_Amount", "1000");
        setCell(wb, "Leases", 1, "BookingDeposit_Number", "BD-1");
        setCell(wb, "Leases", 1, "BookingDeposit_Date", "2026-02-15");
        setCell(wb, "Leases", 1, "BookingDeposit_Bank", "Emirates NBD");
        assertThat(service.validateAll(wb).errors()).anySatisfy(e -> {
            assertThat(e.getSheet()).isEqualTo("Leases");
            assertThat(e.getField()).isEqualTo("BookingDeposit_RoutingNo");
            assertThat(e.getMessage()).contains("older template");
        });
        setCell(wb, "Leases", 1, "BookingDeposit_RoutingNo", ROUTING);
        setCell(wb, "Leases", 1, "BookingDeposit_AccountNo", ACCOUNT);
        assertThat(service.validateAll(wb).errors()).extracting(ImportErrorDTO::getField)
                .doesNotContain("BookingDeposit_RoutingNo", "BookingDeposit_AccountNo");
    }

    @Test
    void chequesSheet_cashRowOmitsBank_isFine() {
        Workbook wb = buildLegacyWorkbook();
        addChequesSheet(wb);
        addChequeRow(wb, 1, "Marina Heights", "101", "ahmed@email.com",
                "1", "2026-01-01", "", "", "", "60000", "CASH");

        List<ImportErrorDTO> errors = service.validateAll(wb).errors();

        assertThat(errors).filteredOn(e -> "Cheques".equals(e.getSheet())).isEmpty();
    }

    @Test
    void chequesSheet_dueDateOutsideLease_isWarningNotError() {
        Workbook wb = buildLegacyWorkbook();
        addChequesSheet(wb);
        // single cheque covers the whole 60000 totalRent, due BEFORE startDate (2026-01-01).
        addChequeRow(wb, 1, "Marina Heights", "101", "ahmed@email.com",
                "1", "2025-12-15", "2025-12-15", "C-1", "Emirates NBD", "60000", "CHEQUE");

        PortfolioImportService.ValidationOutcome outcome = service.validateAll(wb);

        assertThat(outcome.errors())
                .extracting(ImportErrorDTO::getField)
                .as("DueDate-outside-lease must not be a hard error")
                .doesNotContain("DueDate");
        assertThat(outcome.warnings()).anySatisfy(w -> {
            assertThat(w.getSheet()).isEqualTo("Cheques");
            assertThat(w.getField()).isEqualTo("DueDate");
        });
    }

    @Test
    void chequesSheet_invalidInstallmentNo_isError() {
        Workbook wb = buildLegacyWorkbook();
        addChequesSheet(wb);
        addChequeRow(wb, 1, "Marina Heights", "101", "ahmed@email.com",
                "abc", "2026-01-01", "2026-01-01", "C-1", "Emirates NBD", "60000", "CHEQUE");

        List<ImportErrorDTO> errors = service.validateAll(wb).errors();

        assertThat(errors).anySatisfy(e -> {
            assertThat(e.getSheet()).isEqualTo("Cheques");
            assertThat(e.getField()).isEqualTo("InstallmentNo");
        });
    }

    @Test
    void monthlyRentOnly_isFine() {
        Workbook wb = buildLegacyWorkbook();
        clearCell(wb, "Leases", 1, "RentAmount");
        setCell(wb, "Leases", 1, "MonthlyRent", "5000");

        List<ImportErrorDTO> errors = service.validateAll(wb).errors();

        assertThat(errors).extracting(ImportErrorDTO::getField).doesNotContain("RentAmount", "MonthlyRent");
    }

    // ----- #82: the dates a UAE user types -----

    @Test
    void dayFirstDates_areAcceptedInEveryLeasesDateColumn() {
        Workbook wb = buildLegacyWorkbook();
        setCell(wb, "Leases", 1, "StartDate", "01/03/2026");
        setCell(wb, "Leases", 1, "EndDate", "28/02/2027");
        setCell(wb, "Leases", 1, "AgreementDate", "20-02-2026");

        List<ImportErrorDTO> errors = service.validateAll(wb).errors();

        assertThat(errors).extracting(ImportErrorDTO::getField)
                .doesNotContain("StartDate", "EndDate", "AgreementDate");
    }

    /** Break round 1: the same 50-year cap as the lease wizard and LeaseService. */
    @Test
    void leaseTermOverFiftyYears_isARowError() {
        Workbook wb = buildLegacyWorkbook();
        setCell(wb, "Leases", 1, "StartDate", "01/03/2026");
        setCell(wb, "Leases", 1, "EndDate", "01/03/2999");

        List<ImportErrorDTO> errors = service.validateAll(wb).errors();

        assertThat(errors).anyMatch(e -> "EndDate".equals(e.getField())
                && e.getMessage().contains("at most 50 years")
                && e.getMessage().contains("01/03/2026") && e.getMessage().contains("01/03/2999"));
    }

    @Test
    void leaseTermOfExactlyFiftyYears_isAccepted() {
        Workbook wb = buildLegacyWorkbook();
        setCell(wb, "Leases", 1, "StartDate", "01/03/2026");
        setCell(wb, "Leases", 1, "EndDate", "28/02/2076");

        List<ImportErrorDTO> errors = service.validateAll(wb).errors();

        assertThat(errors).extracting(ImportErrorDTO::getField).doesNotContain("EndDate");
    }

    @Test
    void realExcelDateCells_areAccepted() {
        Workbook wb = buildLegacyWorkbook();
        org.apache.poi.ss.usermodel.CellStyle dateStyle = wb.createCellStyle();
        dateStyle.setDataFormat(wb.getCreationHelper().createDataFormat().getFormat("dd/mm/yyyy"));
        Row row = wb.getSheet("Leases").getRow(1);
        Cell start = row.getCell(4);
        start.setCellValue(java.time.LocalDate.of(2026, 3, 1));
        start.setCellStyle(dateStyle);
        Cell end = row.getCell(5);
        end.setCellValue(java.time.LocalDate.of(2027, 2, 28));
        end.setCellStyle(dateStyle);

        List<ImportErrorDTO> errors = service.validateAll(wb).errors();

        assertThat(errors).extracting(ImportErrorDTO::getField).doesNotContain("StartDate", "EndDate");
    }

    /** Month-first cannot be told from day-first, so it is not guessed at: 12/31 is refused. */
    @Test
    void monthFirstDates_areRefusedWithTheFormatsThatWork() {
        Workbook wb = buildLegacyWorkbook();
        setCell(wb, "Leases", 1, "EndDate", "12/31/2026");

        List<ImportErrorDTO> errors = service.validateAll(wb).errors();

        assertThat(errors).anySatisfy(e -> {
            assertThat(e.getField()).isEqualTo("EndDate");
            assertThat(e.getMessage()).contains("YYYY-MM-DD").contains("DD/MM/YYYY");
        });
    }

    @Test
    void chequesSheetDates_acceptDayFirstAndRefuseGarbage() {
        Workbook wb = buildLegacyWorkbook();
        setCell(wb, "Leases", 1, "PaymentTerms", "1");
        addChequesSheet(wb);
        addChequeRow(wb, 1, "Marina Heights", "101", "ahmed@email.com",
                "1", "01/01/2026", "not-a-date", "C-1", "ENBD", "60000", "CHEQUE");

        List<ImportErrorDTO> errors = service.validateAll(wb).errors();

        assertThat(errors).extracting(ImportErrorDTO::getField).doesNotContain("DueDate");
        assertThat(errors).anySatisfy(e -> assertThat(e.getField()).isEqualTo("ChequeOrPaymentDate"));
    }

    /**
     * Break-it R4 ops4 F1: the Import Portfolio dialog says "Sheets: Properties,
     * Units, Tenants, Tenancy Contracts" (the product's words), but the importer
     * wanted "Renters" and "Leases" and its refusal named only those. Both names
     * are accepted; the refusal names both, and row errors name the sheet the
     * workbook actually has.
     */
    @Test
    void theProductsSheetNamesTenantsAndTenancyContractsAreAccepted() {
        Workbook wb = buildLegacyWorkbook();
        wb.setSheetName(wb.getSheetIndex("Renters"), "Tenants");
        wb.setSheetName(wb.getSheetIndex("Leases"), "Tenancy Contracts");

        assertThat(service.validateAll(wb).errors()).isEmpty();

        setCell(wb, "Tenants", 1, "Email", "not-an-email");
        assertThat(service.validateAll(wb).errors())
                .anySatisfy(e -> assertThat(e.getSheet()).isEqualTo("Tenants"))
                .noneSatisfy(e -> assertThat(e.getSheet()).isEqualTo("Renters"));
    }

    /** Break-it R4 ops4 F1: the template uses the dialog's names, and imports as it stands. */
    @Test
    void theTemplateNamesItsSheetsLikeTheDialogAndValidates() throws Exception {
        byte[] template = new PortfolioTemplateService().generateTemplate();
        try (Workbook wb = new XSSFWorkbook(new java.io.ByteArrayInputStream(template))) {
            assertThat(wb.getSheet("Tenants")).isNotNull();
            assertThat(wb.getSheet("Tenancy Contracts")).isNotNull();
            assertThat(wb.getSheet("Renters")).isNull();
            assertThat(wb.getSheet("Leases")).isNull();
            assertThat(service.validateAll(wb).errors()).isEmpty();
        }
    }

    /** Client request 2026-10-29: a tenant needs an email and a mobile, in the import as on the form. */
    @Test
    void aTenantWithoutAMobileIsRefused() {
        Workbook wb = buildLegacyWorkbook();
        setCell(wb, "Renters", 1, "Phone", "");
        assertThat(service.validateAll(wb).errors())
                .extracting(ImportErrorDTO::getSheet, ImportErrorDTO::getRow, ImportErrorDTO::getField, ImportErrorDTO::getMessage)
                .contains(org.assertj.core.groups.Tuple.tuple("Renters", 2, "Phone", "Mobile is required"));
        setCell(wb, "Renters", 1, "Phone", "\u00A0");
        assertThat(service.validateAll(wb).errors())
                .extracting(ImportErrorDTO::getSheet, ImportErrorDTO::getRow, ImportErrorDTO::getField, ImportErrorDTO::getMessage)
                .as("a cell holding only a non-breaking space is empty")
                .contains(org.assertj.core.groups.Tuple.tuple("Renters", 2, "Phone", "Mobile is required"));
        setCell(wb, "Renters", 1, "Phone", "N/A");
        assertThat(service.validateAll(wb).errors())
                .extracting(ImportErrorDTO::getSheet, ImportErrorDTO::getRow, ImportErrorDTO::getField, ImportErrorDTO::getMessage)
                .contains(org.assertj.core.groups.Tuple.tuple("Renters", 2, "Phone", "Mobile may contain only digits, spaces, +, - and parentheses (7-15 digits)"));
    }

    @Test
    void aMissingTenantsOrContractsSheetIsNamedByBothItsNames() {
        Workbook wb = buildLegacyWorkbook();
        wb.removeSheetAt(wb.getSheetIndex("Renters"));
        wb.removeSheetAt(wb.getSheetIndex("Leases"));

        List<ImportErrorDTO> errors = service.validateAll(wb).errors();
        assertThat(errors).extracting(ImportErrorDTO::getMessage).containsExactlyInAnyOrder(
                "Sheet 'Tenants' is missing (the older name 'Renters' is accepted too)",
                "Sheet 'Tenancy Contracts' is missing (the older name 'Leases' is accepted too)");
    }

    // ----- Test helpers -----

    /** Builds the original 4-sheet, 10-column Leases workbook (no new columns, no Cheques sheet). */
    // ---- vacant units (client, 15 Dec 2026) ----

    @Test
    void aContractRowWithNoTenantAndNoTerms_isAVacantUnit_skippedWithANote() {
        Workbook wb = buildLegacyWorkbook();
        writeRow(wb.getSheet("Units"), 2, "Marina Heights", "Tower A", "102", "STUDIO", "450", "40000");
        writeRow(wb.getSheet("Leases"), 2, "Marina Heights", "Tower A", "102", "", "", "", "", "", "12", "CHEQUE");

        PortfolioImportService.ValidationOutcome o = service.validateAll(wb);

        assertThat(o.errors()).isEmpty();
        assertThat(o.warnings()).anySatisfy(w -> {
            assertThat(w.getSheet()).isEqualTo("Leases");
            assertThat(w.getRow()).isEqualTo(3);
            assertThat(w.getMessage()).isEqualTo(PortfolioSheets.VACANT_CONTRACT);
            assertThat(w.getSeverity()).isEqualTo(ImportErrorDTO.Severity.WARNING);
        });
    }

    @Test
    void aContractRowWithRentAndDatesButNoTenant_isStillRefused() {
        Workbook wb = buildLegacyWorkbook();
        writeRow(wb.getSheet("Units"), 2, "Marina Heights", "Tower A", "102", "STUDIO", "450", "40000");
        writeRow(wb.getSheet("Leases"), 2, "Marina Heights", "Tower A", "102", "", "2026-01-01", "2026-12-31", "40000");

        assertThat(service.validateAll(wb).errors()).anySatisfy(e -> {
            assertThat(e.getRow()).isEqualTo(3);
            assertThat(e.getMessage()).isEqualTo("Renter email is required");
        });
    }

    @Test
    void aContractRowWithATenantNameButNoEmail_isStillRefused() {
        Workbook wb = buildLegacyWorkbook();
        Sheet leases = wb.getSheet("Leases");
        int nameCol = leases.getRow(0).getLastCellNum();
        leases.getRow(0).createCell(nameCol).setCellValue("RenterName");
        writeRow(wb.getSheet("Units"), 2, "Marina Heights", "Tower A", "102", "STUDIO", "450", "40000");
        writeRow(leases, 2, "Marina Heights", "Tower A", "102");
        leases.getRow(2).createCell(nameCol).setCellValue("Test Tenant");

        assertThat(service.validateAll(wb).errors()).anySatisfy(e -> {
            assertThat(e.getRow()).isEqualTo(3);
            assertThat(e.getMessage()).isEqualTo("Renter email is required");
        });
    }

    @Test
    void aChequesRowWithNoTenantAndNoCheque_isSkippedWithANote() {
        Workbook wb = buildLegacyWorkbook();
        addChequesSheet(wb);
        addChequeRow(wb, 1, "Marina Heights", "101", "ahmed@email.com",
                "1", "2026-01-01", "2026-01-01", "C-1", "Emirates NBD", "60000", "CHEQUE");
        writeRow(wb.getSheet("Cheques"), 2, "Marina Heights", "102", "", "1");

        PortfolioImportService.ValidationOutcome o = service.validateAll(wb);

        assertThat(o.errors()).isEmpty();
        assertThat(o.warnings()).anySatisfy(w -> {
            assertThat(w.getSheet()).isEqualTo("Cheques");
            assertThat(w.getRow()).isEqualTo(3);
            assertThat(w.getMessage()).isEqualTo(PortfolioSheets.VACANT_CHEQUE);
        });
    }

    static Workbook buildLegacyWorkbook() {
        Workbook wb = new XSSFWorkbook();

        Sheet props = wb.createSheet("Properties");
        writeRow(props, 0, "PropertyName", "PropertyNameAr", "Emirate", "Address", "Type", "MakaniNumber");
        writeRow(props, 1, "Marina Heights", "", "DUBAI", "Dubai Marina", "RESIDENTIAL", "");

        Sheet units = wb.createSheet("Units");
        writeRow(units, 0, "PropertyName", "BuildingName", "UnitNumber", "UnitType", "SizeSqft", "ExpectedRent");
        writeRow(units, 1, "Marina Heights", "Tower A", "101", "BHK1", "850", "60000");

        Sheet renters = wb.createSheet("Renters");
        writeRow(renters, 0, "Name", "NameAr", "Email", "Phone");
        writeRow(renters, 1, "Ahmed Ali", "", "ahmed@email.com", "+971501234567");

        Sheet leases = wb.createSheet("Leases");
        writeRow(leases, 0,
                "PropertyName", "BuildingName", "UnitNumber", "RenterEmail",
                "StartDate", "EndDate",
                "RentAmount", "DepositAmount", "PaymentTerms", "PaymentMethod", "EjariNumber");
        writeRow(leases, 1,
                "Marina Heights", "Tower A", "101", "ahmed@email.com",
                "2026-01-01", "2026-12-31",
                "60000", "5000", "12", "CHEQUE", "EJ-2026-001");
        return wb;
    }

    static void writeRow(Sheet sheet, int rowIdx, String... values) {
        Row row = sheet.createRow(rowIdx);
        for (int i = 0; i < values.length; i++) {
            row.createCell(i).setCellValue(values[i]);
        }
    }

    /** Set or clear a named cell in an existing data row, looking up the column by header name. */
    static void setCell(Workbook wb, String sheetName, int rowIdx, String header, String value) {
        Sheet sheet = wb.getSheet(sheetName);
        Row hdr = sheet.getRow(0);
        int col = -1;
        for (int c = 0; c < hdr.getLastCellNum(); c++) {
            Cell h = hdr.getCell(c);
            if (h != null && header.equalsIgnoreCase(h.getStringCellValue().trim())) {
                col = c;
                break;
            }
        }
        if (col < 0) {
            // Header missing — append it and write into the new column.
            col = hdr.getLastCellNum();
            hdr.createCell(col).setCellValue(header);
        }
        Row row = sheet.getRow(rowIdx);
        if (row == null) row = sheet.createRow(rowIdx);
        row.createCell(col).setCellValue(value);
    }

    /** Clear a named cell in a data row by writing an empty string. */
    static void clearCell(Workbook wb, String sheetName, int rowIdx, String header) {
        setCell(wb, sheetName, rowIdx, header, "");
    }

    /** Adds an empty Cheques sheet with the standard header to an in-memory workbook. */
    static void addChequesSheet(Workbook wb) {
        Sheet sheet = wb.createSheet("Cheques");
        writeRow(sheet, 0,
                "PropertyName", "UnitNumber", "RenterEmail",
                "InstallmentNo", "DueDate", "ChequeOrPaymentDate",
                "UniqueId", "Bank", "Amount", "Method", "RoutingNo", "AccountNo");
    }

    static final String ROUTING = "302620122";
    static final String ACCOUNT = "0101234567001";

    static void addChequeRow(Workbook wb, int rowIdx,
                             String propertyName, String unitNumber, String renterEmail,
                             String installmentNo, String dueDate, String chequeOrPaymentDate,
                             String uniqueId, String bank, String amount, String method) {
        Sheet sheet = wb.getSheet("Cheques");
        writeRow(sheet, rowIdx,
                propertyName, unitNumber, renterEmail,
                installmentNo, dueDate, chequeOrPaymentDate,
                uniqueId, bank, amount, method, ROUTING, ACCOUNT);
    }

    /**
     * Changeset 228: the warning a sheet that does not add up gets (it is imported as
     * given), or null when it adds up. Never a refusal.
     */
    static String difference(java.math.BigDecimal sum, PortfolioImportService.LeaseRowSummary lease) {
        PortfolioImportService.SheetCheck c = PortfolioImportService.checkSheetTotal(sum, lease);
        assertThat(c.problem()).isNull();
        return c.notes().stream().filter(n -> n.contains("do not match")).findFirst().orElse(null);
    }

    /**
     * Client report, 15 Dec 2026: Cheques rows that pay the admin fee as well as the
     * rent were refused ("do not match its rent"). They are the rent and the fee now.
     */
    @Test
    void chequesThatPayRentAndTheAdminFee_areAccepted_andSaySo() {
        Workbook wb = buildLegacyWorkbook();
        setCell(wb, "Leases", 1, "AdminFee", "1000");
        addChequesSheet(wb);
        addChequeRow(wb, 1, "Marina Heights", "101", "ahmed@email.com",
                "1", "2026-01-01", "2026-01-01", "C-1", "Emirates NBD", "31000", "CHEQUE");
        addChequeRow(wb, 2, "Marina Heights", "101", "ahmed@email.com",
                "2", "2026-07-01", "2026-07-01", "C-2", "Emirates NBD", "30000", "CHEQUE");

        var result = service.validateAll(wb);

        assertThat(result.errors()).isEmpty();
        assertThat(result.warnings()).anySatisfy(w -> {
            assertThat(w.getField()).isEqualTo("Cheques");
            assertThat(w.getMessage()).contains("add up to 61,000.00, which is rent + admin fee");
        });
    }

    /**
     * Client report, 15 Dec 2026 (coordinator ruling): a figure typed in a
     * *VatApplicable column is a warning, never an error; the property type decides.
     */
    @Test
    void aFigureInRentVatApplicable_isAWarningAndThePropertyTypeDecides() {
        Workbook wb = buildLegacyWorkbook();
        setCell(wb, "Leases", 1, "RentVatApplicable", "56800");
        setCell(wb, "Leases", 1, "AdminFeeVatApplicable", "abc");
        addChequesSheet(wb);
        addChequeRow(wb, 1, "Marina Heights", "101", "ahmed@email.com",
                "1", "2026-01-01", "2026-01-01", "C-1", "Emirates NBD", "60000", "CHEQUE");

        var result = service.validateAll(wb);

        assertThat(result.errors()).isEmpty();
        assertThat(result.warnings()).anySatisfy(w -> {
            assertThat(w.getSheet()).isEqualTo("Leases");
            assertThat(w.getRow()).isEqualTo(2);
            assertThat(w.getField()).isEqualTo("RentVatApplicable");
            assertThat(w.getSeverity()).isEqualTo(ImportErrorDTO.Severity.WARNING);
            assertThat(w.getMessage()).isEqualTo("RentVatApplicable should be Yes/No; '56800' was ignored, so VAT on"
                    + " rent follows the property type (residential: no VAT)");
        });
        assertThat(result.warnings()).anySatisfy(w -> assertThat(w.getField()).isEqualTo("AdminFeeVatApplicable"));
    }

    /** Today, fixed: 15 Dec 2026 in Dubai. */
    private void onTheFifteenth() {
        service.setClock(java.time.Clock.fixed(java.time.Instant.parse("2026-12-15T08:00:00Z"),
                java.time.ZoneId.of("Asia/Dubai")));
    }

    /** The legacy fixture as Tower A, let to test@example.com. */
    private static Workbook towerA() {
        Workbook wb = buildLegacyWorkbook();
        setCell(wb, "Properties", 1, "PropertyName", "Tower A");
        setCell(wb, "Units", 1, "PropertyName", "Tower A");
        setCell(wb, "Renters", 1, "Name", "Test Tenant");
        setCell(wb, "Renters", 1, "Email", "test@example.com");
        setCell(wb, "Leases", 1, "PropertyName", "Tower A");
        setCell(wb, "Leases", 1, "RenterEmail", "test@example.com");
        addChequesSheet(wb);
        return wb;
    }

    private static void towerACheque(Workbook wb, int n, String date, String amount, String method, String status) {
        addChequeRow(wb, n, "Tower A", "101", "test@example.com", String.valueOf(n), date, date, "TA-" + n, "FAB",
                amount, method);
        setCell(wb, "Cheques", n, "Status", status);
    }

    /**
     * Owner, 18 Dec 2026 (was 15 Dec: taken as cleared): a Cheques row dated before today
     * with no Status is taken as deposited when the contract posts, for bank
     * reconciliation to clear — said once per contract, with the way to say otherwise. A
     * Status says what the bank did, and is not counted.
     */
    @Test
    void pastDatedRowsAreTakenAsDeposited_saidOncePerContract_andAStatusSaysOtherwise() {
        onTheFifteenth();
        Workbook wb = towerA();
        setCell(wb, "Leases", 1, "DepositPaymentMethod", "CASH");
        towerACheque(wb, 1, "2026-01-01", "15000", "CHEQUE", "");
        towerACheque(wb, 2, "2026-04-01", "15000", "CHEQUE", "BOUNCED");
        towerACheque(wb, 3, "2026-07-01", "15000", "CHEQUE", "in hand");
        towerACheque(wb, 4, "2026-12-20", "15000", "CHEQUE", "DEPOSITED");

        var result = service.validateAll(wb);

        assertThat(result.errors()).isEmpty();
        assertThat(result.warnings()).filteredOn(w -> w.getMessage().contains("past-dated"))
                .singleElement().satisfies(w -> {
                    assertThat(w.getSheet()).isEqualTo("Leases");
                    assertThat(w.getRow()).isEqualTo(2);
                    assertThat(w.getMessage()).isEqualTo("1 past-dated cheque taken as deposited on its date (cash and"
                            + " transfers as received), not cleared: bank reconciliation clears it against the"
                            + " statement. Add a Status column to the Cheques sheet (CLEARED, DEPOSITED, BOUNCED or"
                            + " IN_HAND) to mark any that cleared, bounced or are still held");
                });

        // A draft contract is not posted, so nothing is taken as deposited.
        setCell(wb, "Leases", 1, "Status", "DRAFT");
        assertThat(service.validateAll(wb).warnings()).noneSatisfy(w -> assertThat(w.getMessage())
                .contains("past-dated"));
    }

    /** A Status the import cannot act on is refused on its row, with what it may be. */
    @Test
    void aStatusItCannotActOn_isAnErrorOnItsRow() {
        onTheFifteenth();
        Workbook wb = towerA();
        setCell(wb, "Leases", 1, "DepositPaymentMethod", "CASH");
        towerACheque(wb, 1, "2026-01-01", "15000", "CHEQUE", "PAID");
        towerACheque(wb, 2, "2026-04-01", "15000", "CASH", "BOUNCED");
        towerACheque(wb, 3, "2026-07-01", "15000", "CHEQUE", "");
        towerACheque(wb, 4, "2026-12-20", "15000", "CHEQUE", "CLEARED");

        var errors = service.validateAll(wb).errors();

        assertThat(errors).filteredOn(e -> "Status".equals(e.getField()))
                .extracting(ImportErrorDTO::getRow, ImportErrorDTO::getMessage)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(2, "Status must be CLEARED, DEPOSITED, BOUNCED or IN_HAND,"
                                + " or blank; 'PAID' is not one"),
                        org.assertj.core.groups.Tuple.tuple(3, "A CASH payment is never banked, so it cannot be"
                                + " BOUNCED; a payment that arrived is CLEARED"),
                        org.assertj.core.groups.Tuple.tuple(5, "This row is dated 2026-12-20, after today (2026-12-15):"
                                + " it cannot have cleared yet. Leave Status blank or IN_HAND."));
    }

    /**
     * Kunal's ruling, 15 Dec 2026: a deposit no Cheques row pays, with DepositPaymentMethod
     * blank, is taken as received in cash and flagged — no longer a generated cheque that
     * leaves the contract a draft. Named as a cheque, it still is one.
     */
    @Test
    void aDepositNoRowPaysAndNoMethodNames_isTakenAsCash_andSaysSo() {
        onTheFifteenth();
        Workbook wb = towerA();
        setCell(wb, "Leases", 1, "AdminFee", "1000");
        towerACheque(wb, 1, "2026-01-01", "31000", "CHEQUE", "");
        towerACheque(wb, 2, "2026-07-01", "30000", "CHEQUE", "");

        var warnings = service.validateAll(wb).warnings();

        assertThat(warnings).anySatisfy(w -> {
            assertThat(w.getSheet()).isEqualTo("Leases");
            assertThat(w.getRow()).isEqualTo(2);
            assertThat(w.getMessage()).isEqualTo("Security deposit assumed received in cash at import — confirm:"
                    + " DepositPaymentMethod is blank and no Cheques row pays the security deposit (5,000.00), so it is"
                    + " recorded as paid in cash, and the contract carries a note to confirm it.");
        });
        assertThat(warnings).noneSatisfy(w -> assertThat(w.getMessage()).contains("do not include"));

        setCell(wb, "Leases", 1, "DepositPaymentMethod", "CHEQUE");
        var named = service.validateAll(wb).warnings();
        assertThat(named).noneSatisfy(w -> assertThat(w.getMessage()).contains("assumed received in cash"));
        assertThat(named).anySatisfy(w -> assertThat(w.getMessage())
                .contains("do not include the security deposit (5,000.00)"));
    }

    /** The template's Cheques sheet carries the Status column, its values and its help. */
    @Test
    void theTemplatesChequesSheetHasAStatusColumnWithHelp() throws Exception {
        byte[] template = new PortfolioTemplateService().generateTemplate();
        try (Workbook wb = new XSSFWorkbook(new java.io.ByteArrayInputStream(template))) {
            Sheet cheques = wb.getSheet("Cheques");
            Cell status = cheques.getRow(0).getCell(12);
            assertThat(status.getStringCellValue()).isEqualTo("Status");
            assertThat(status.getCellComment().getString().getString())
                    .contains("taken as deposited").contains("bank reconciliation").contains("IN_HAND")
                    .doesNotContain("taken as cleared");
            assertThat(cheques.getDataValidations()).anySatisfy(v -> assertThat(
                    v.getValidationConstraint().getExplicitListValues())
                    .containsExactly("CLEARED", "DEPOSITED", "BOUNCED", "IN_HAND"));
        }
    }

    /**
     * PR #344 review I1/I2/I3: the Cheques-sheet total is checked exactly, against
     * the rent including VAT when the rent carries it, and for MonthlyRent against
     * any rent whose monthly share rounds to the typed figure.
     */
    @Test
    void sheetTotal_isExact_vatInclusive_andAcceptsTheMonthlyRounding() {
        java.util.function.BiFunction<String, Boolean, PortfolioImportService.LeaseRowSummary> byAmount =
                (rent, vat) -> new PortfolioImportService.LeaseRowSummary("CHEQUE", new java.math.BigDecimal(rent),
                        java.time.LocalDate.of(2027, 1, 1), java.time.LocalDate.of(2027, 12, 31), null, 12, vat);
        assertThat(difference(new java.math.BigDecimal("72000"), byAmount.apply("72000", false)))
                .isNull();
        assertThat(difference(new java.math.BigDecimal("71999.99"), byAmount.apply("72000", false)))
                .contains("rent total 72,000.00, Cheques rows add up to 71,999.99, difference 0.01 short");
        // VAT on rent: the cheques carry it.
        assertThat(difference(new java.math.BigDecimal("105000"), byAmount.apply("100000", true)))
                .isNull();
        assertThat(difference(new java.math.BigDecimal("100000"), byAmount.apply("100000", true)))
                .contains("105,000.00 incl. 5% VAT on rent");

        PortfolioImportService.LeaseRowSummary monthly = new PortfolioImportService.LeaseRowSummary("CHEQUE",
                new java.math.BigDecimal("98000.00"), java.time.LocalDate.of(2027, 1, 1), java.time.LocalDate.of(2027, 12, 31),
                new java.math.BigDecimal("8166.67"), 12, false);
        assertThat(difference(new java.math.BigDecimal("98000.04"), monthly)).isNull();
        assertThat(difference(new java.math.BigDecimal("98000.00"), monthly)).isNull();
        assertThat(difference(new java.math.BigDecimal("98000.12"), monthly))
                .contains("MonthlyRent 8166.67 × 12 months");
    }

    /**
     * Round-2 F5: a cut-over workbook uploaded through the cut-over endpoint but
     * missing its own {@code Contracts} sheet must be told THAT sheet is
     * missing — not sent down {@link PortfolioImportService#validateAll}'s sniff,
     * which sees no {@code Contracts} sheet and checks for the v1 template's
     * {@code Leases} sheet instead (a sheet the cut-over template never has).
     * {@code processCutoverImportAsync} is the cut-over endpoint's own entry
     * point precisely so it never takes that fork: it always validates via
     * {@code contractValidator}, sniff or no sniff.
     */
    @Test
    void cutoverUpload_missingContractsSheet_isValidatedAsCutover_notPortfolio() throws Exception {
        // Only the sheets the two templates share; the discriminator (Contracts)
        // is the one thing left out, same as I01 in round-2-contracts2.md.
        Workbook wb = new XSSFWorkbook();
        wb.createSheet("Properties");
        wb.createSheet("Units");
        wb.createSheet("Renters");
        wb.createSheet("Cheques");
        byte[] bytes = toBytes(wb);

        // The cut-over path validates through the preview planner (#528): the 2-arg call,
        // then the planner's Parking rules (a mock here: no Parking sheet).
        service.setPreviewServices(org.mockito.Mockito.mock(com.datagami.rentaxis.core.service.importpreview.WorkbookPlanner.class),
                org.mockito.Mockito.mock(com.datagami.rentaxis.core.service.importpreview.ImportPreviewService.class));
        when(contractValidator.validate(any(Workbook.class), any(ImportPlan.class))).thenReturn(
                new PortfolioImportService.ValidationOutcome(
                        List.of(ImportErrorDTO.file("Contracts", "Sheet", "Sheet 'Contracts' is missing")),
                        Collections.emptyList()));

        ImportJob job = new ImportJob();
        service.processCutoverImportAsync(bytes, job, UUID.randomUUID());

        verify(contractValidator).validate(any(Workbook.class), any(ImportPlan.class));
        assertThat(job.getStatus()).isEqualTo("VALIDATION_FAILED");
        assertThat(job.getErrors()).contains("Sheet 'Contracts' is missing");
        assertThat(job.getErrors()).doesNotContain("Leases");
    }

    private static byte[] toBytes(Workbook wb) throws java.io.IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        wb.write(out);
        return out.toByteArray();
    }
}
