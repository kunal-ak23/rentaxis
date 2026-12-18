package com.datagami.rentaxis.api;

import com.datagami.rentaxis.api.dto.voucher.PurchaseInvoiceBatchDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.core.service.voucher.PurchaseInvoiceBatchService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Batch purchase invoice booking: {@code POST .../validate} answers every row's
 * problems and writes nothing; {@code POST ...} posts every row as its own purchase
 * invoice when all pass, and otherwise posts none and answers 422 with the
 * problems. Same role gate and organisation guard as {@link VoucherController}.
 */
@RestController
@RequestMapping("/api/v1/finance/vouchers/purchase-invoice-batch")
@RequiredArgsConstructor
@PreAuthorize("hasAnyRole('SUPER_ADMIN','TENANT_ADMIN','ACCOUNTANT')")
public class PurchaseInvoiceBatchController {

    private final PurchaseInvoiceBatchService batches;

    @PostMapping("/validate")
    public ResponseEntity<PurchaseInvoiceBatchDTO.Response> validate(@RequestBody PurchaseInvoiceBatchDTO.Request body) {
        requireTenantSelected();
        return ResponseEntity.ok(PurchaseInvoiceBatchDTO.Response.of(batches.validate(rows(body)), List.of()));
    }

    @PostMapping
    public ResponseEntity<PurchaseInvoiceBatchDTO.Response> post(@RequestBody PurchaseInvoiceBatchDTO.Request body) {
        requireTenantSelected();
        PurchaseInvoiceBatchService.Result result = batches.post(rows(body));
        PurchaseInvoiceBatchDTO.Response response = PurchaseInvoiceBatchDTO.Response.of(result.errors(), result.posted());
        return ResponseEntity.status(result.ok() ? HttpStatus.CREATED : HttpStatus.UNPROCESSABLE_CONTENT).body(response);
    }

    /** A refusal while posting a row: the batch rolled back; the row is named. */
    @ExceptionHandler(PurchaseInvoiceBatchService.RowFailure.class)
    public ResponseEntity<PurchaseInvoiceBatchDTO.Response> rowFailure(PurchaseInvoiceBatchService.RowFailure e) {
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT).body(new PurchaseInvoiceBatchDTO.Response(false,
                List.of(PurchaseInvoiceBatchDTO.RowError.of(e.error())), List.of()));
    }

    private static List<PurchaseInvoiceBatchService.Row> rows(PurchaseInvoiceBatchDTO.Request body) {
        if (body == null || body.rows() == null) return List.of();
        return body.rows().stream().map(r -> r == null ? null : r.toInput()).toList();
    }

    private static void requireTenantSelected() {
        if (TenantContextHolder.getTenantId() == null) {
            throw new BusinessRuleViolationException(VoucherController.NO_TENANT);
        }
    }
}
