package com.datagami.rentaxis.api.dto.noc;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * One reason a NOC cannot be issued yet.
 *
 * @param code    stable key the web translates ({@code BALANCE_OUTSTANDING}, {@code PENDING_CHEQUES}, ...)
 * @param message the English sentence, amounts and dates already in it
 * @param amount  the money behind it, when there is one (AED)
 * @param args    values for the translated sentence: strings already formatted
 * @param items   the cheques or charges behind it, oldest first; empty when none apply
 */
public record NocBlockerDTO(String code, String message, BigDecimal amount, Map<String, Object> args,
                            List<NocPendingItemDTO> items) {
}
