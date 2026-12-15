package com.datagami.rentaxis.api.dto.voucher;

import com.datagami.rentaxis.domain.entity.VoucherLine;
import com.datagami.rentaxis.domain.entity.enums.VoucherLineSplitMode;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/** {@code splitMode} / {@code splits}: a "Common" line's per-property shares (AP item 2); null / empty otherwise. */
public record VoucherLineDTO(int lineNo, UUID accountId, String accountCode, String accountName,
                             String description, BigDecimal amount, BigDecimal vatRate,
                             BigDecimal vatAmount, UUID propertyId, UUID unitId,
                             VoucherLineSplitMode splitMode, List<SplitDTO> splits) {

    public record SplitDTO(UUID propertyId, BigDecimal amount, BigDecimal vatAmount) { }

    public static VoucherLineDTO of(VoucherLine l) {
        return new VoucherLineDTO(l.getLineNo(), l.getAccount().getId(), l.getAccount().getCode(),
                l.getAccount().getName(), l.getDescription(), l.getAmount(), l.getVatRate(),
                l.getVatAmount(), l.getPropertyId(), l.getUnitId(), l.getSplitMode(),
                l.getSplits().stream().map(s -> new SplitDTO(s.getPropertyId(), s.getAmount(), s.getVatAmount())).toList());
    }
}
