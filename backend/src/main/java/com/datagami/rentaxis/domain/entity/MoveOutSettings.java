package com.datagami.rentaxis.domain.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * An organisation's move-out rules (changeset 234). No row means the vacating SOP's own
 * figures, which are also the column defaults: 60 days' notice, 10 days' rent for short
 * notice, early-termination options of 1 and 2 months' rent, no cheque pull-out fee, and
 * missing clearance documents warn rather than block.
 */
@Entity
@Table(name = "move_out_settings")
@Getter
@Setter
public class MoveOutSettings extends BaseTenantEntity {

    public static final int DEFAULT_THRESHOLD_DAYS = 60;
    public static final int DEFAULT_PENALTY_DAYS = 10;
    public static final int DEFAULT_OPTION_A_MONTHS = 1;
    public static final int DEFAULT_OPTION_B_MONTHS = 2;

    @Id
    @GeneratedValue(strategy = GenerationType.AUTO)
    private UUID id;

    @Column(name = "notice_threshold_days", nullable = false)
    private int noticeThresholdDays = DEFAULT_THRESHOLD_DAYS;

    @Column(name = "short_notice_penalty_days", nullable = false)
    private int shortNoticePenaltyDays = DEFAULT_PENALTY_DAYS;

    @Column(name = "option_a_months", nullable = false)
    private int optionAMonths = DEFAULT_OPTION_A_MONTHS;

    @Column(name = "option_b_months", nullable = false)
    private int optionBMonths = DEFAULT_OPTION_B_MONTHS;

    /** Charged per post-dated cheque pulled back on an early termination. */
    @Column(name = "cheque_pullout_fee", nullable = false, precision = 14, scale = 2)
    private BigDecimal chequePulloutFee = BigDecimal.ZERO;

    /** True: approval is refused until the DEWA, gas and inspection documents are on the case. */
    @Column(name = "require_clearance_documents", nullable = false)
    private boolean requireClearanceDocuments;

    @Column(name = "created_at", insertable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at")
    private Instant updatedAt;
}
