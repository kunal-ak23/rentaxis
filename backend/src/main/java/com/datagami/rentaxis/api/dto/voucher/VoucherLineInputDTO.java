package com.datagami.rentaxis.api.dto.voucher;

import com.datagami.rentaxis.api.validation.Money;
import com.datagami.rentaxis.domain.entity.enums.VoucherLineSplitMode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * {@code shared}: the line is deliberately a shared / head-office cost with no
 * property (finance-ops spec §1, S12). Not persisted — a null property already
 * means shared — it only answers the server's "which property?" check.
 *
 * <p>{@code splitMode} / {@code splits} (AP item 2, changeset 222): a "Common"
 * purchase invoice line, its net amount spread over the listed properties in
 * equal shares or by the typed amounts (the last property may leave its amount
 * out and take the remainder). Such a line names no property of its own.</p>
 */
public record VoucherLineInputDTO(
        @NotNull UUID accountId,
        String description,
        @NotNull @Money(positive = true) BigDecimal amount,
        BigDecimal vatRate,
        UUID propertyId,
        UUID unitId,
        Boolean shared,
        VoucherLineSplitMode splitMode,
        @Size(max = 200) @Valid List<SplitDTO> splits) {

    /** One property of a Common line; {@code amount} is read in AMOUNT mode only. */
    public record SplitDTO(@NotNull UUID propertyId, @Money(positive = true) BigDecimal amount) { }
}
