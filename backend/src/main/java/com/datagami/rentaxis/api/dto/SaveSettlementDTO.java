package com.datagami.rentaxis.api.dto;

import com.datagami.rentaxis.domain.entity.enums.DeductionCategory;
import com.datagami.rentaxis.domain.entity.enums.LineItemType;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import lombok.Getter;
import lombok.Setter;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

@Getter
@Setter
public class SaveSettlementDTO {
    private String notes;
    private List<@jakarta.validation.Valid DeductionItemDTO> deductions;
    /**
     * Plan A7: apply the deposit held against what the tenant owes. Absent keeps the
     * draft's current choice (false on a new draft: the deposit is shown separately
     * and refunded on its own).
     */
    private Boolean applyDeposit;
    /**
     * Client answer #15: on a termination, keep the deposit left after the deductions
     * (credited to forfeited income) instead of refunding it. Needs the deposit applied.
     * Absent keeps the draft's current choice.
     */
    private Boolean forfeitDeposit;
    /** #15: how much of that remainder to keep; null = all of it. Read only with {@code forfeitDeposit}. */
    @DecimalMin(value = "0.00", inclusive = false)
    @com.datagami.rentaxis.api.validation.Money
    private BigDecimal forfeitAmount;

    @Getter
    @Setter
    public static class DeductionItemDTO {
        private UUID id; // optional — if set, updates existing deduction (preserving attachments)
        private DeductionCategory category; // nullable for additions
        private String description;
        @NotNull
        @DecimalMin(value = "0.00", inclusive = true)
        @com.datagami.rentaxis.api.validation.Money
        private BigDecimal amount;
        private boolean autoCalculated;
        private LineItemType type; // enum: DEDUCTION (default) or ADDITION
        private String additionCategory; // required when type = ADDITION

        /**
         * Override the leaf this line posts to. Omit to let the category resolve
         * it (spec §9.2). A deduction must name an active INCOME leaf of this
         * tenant, an addition an INCOME or EXPENSE one; anything else is a 400.
         */
        private UUID accountId;
    }
}
