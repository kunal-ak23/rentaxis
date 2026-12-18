package com.datagami.rentaxis.api.dto.voucher;

import com.datagami.rentaxis.core.service.voucher.PurchaseInvoiceBatchService;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Batch purchase invoice booking over HTTP. No bean-validation annotations on the
 * row on purpose: a missing or wrong field is a row error the screen shows on that
 * row, with every other row's, rather than one 400 for the whole request.
 */
public final class PurchaseInvoiceBatchDTO {

    private PurchaseInvoiceBatchDTO() { }

    /** The request: up to {@link PurchaseInvoiceBatchService#MAX_ROWS} rows. */
    public record Request(List<Row> rows) { }

    /**
     * One supplier invoice. {@code glDate} null: the invoice date. {@code propertyId},
     * or {@code commonPropertyIds} (two or more, split equally). {@code vatRate} 0 or
     * 5; {@code vatAmount} optional, checked against it.
     */
    public record Row(UUID vendorId, String invoiceNumber, LocalDate invoiceDate, LocalDate glDate,
                      UUID propertyId, List<UUID> commonPropertyIds, UUID accountId, BigDecimal net,
                      BigDecimal vatRate, BigDecimal vatAmount, String description) {
        public PurchaseInvoiceBatchService.Row toInput() {
            return new PurchaseInvoiceBatchService.Row(vendorId, invoiceNumber, invoiceDate, glDate, propertyId,
                    commonPropertyIds, accountId, net, vatRate, vatAmount, description);
        }
    }

    /** {@code row}: 0-based index into the request's rows. */
    public record RowError(int row, String field, String code, String message, Map<String, Object> args) {
        public static RowError of(PurchaseInvoiceBatchService.RowError e) {
            return new RowError(e.row(), e.field(), e.code(), e.message(), e.args());
        }
    }

    public record PostedInvoice(int row, UUID voucherId, String voucherNumber, BigDecimal gross) {
        static PostedInvoice of(PurchaseInvoiceBatchService.Posted p) {
            return new PostedInvoice(p.row(), p.voucherId(), p.voucherNumber(), p.gross());
        }
    }

    /** {@code valid}: no row has a problem. {@code posted}: the invoices written, empty unless all posted. */
    public record Response(boolean valid, List<RowError> errors, List<PostedInvoice> posted) {
        public static Response of(List<PurchaseInvoiceBatchService.RowError> errors,
                                  List<PurchaseInvoiceBatchService.Posted> posted) {
            return new Response(errors.isEmpty(), errors.stream().map(RowError::of).toList(),
                    posted.stream().map(PostedInvoice::of).toList());
        }
    }
}
