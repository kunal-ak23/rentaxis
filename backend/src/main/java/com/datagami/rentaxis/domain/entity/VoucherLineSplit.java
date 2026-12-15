package com.datagami.rentaxis.domain.entity;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * One property's share of a "Common" voucher line (changeset 222). The shares of
 * a line sum to its net amount; at posting each becomes its own debit on its
 * property, so that property's GL and P&L carry it. Written by VoucherService only.
 */
@Entity
@Table(name = "voucher_line_splits")
@Getter
@Setter
public class VoucherLineSplit extends BaseTenantEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.AUTO)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "voucher_line_id", nullable = false)
    @JsonIgnore
    private VoucherLine line;

    @Column(name = "split_no", nullable = false)
    private int splitNo;

    @Column(name = "property_id", nullable = false)
    private UUID propertyId;

    @Column(nullable = false, precision = 14, scale = 2)
    private BigDecimal amount = BigDecimal.ZERO;

    /**
     * This property's part of the line's VAT, spread like the net with the last
     * share taking the remainder, so the shares' gross adds up to the line's.
     * Not posted per property (input VAT stays one line); read by the payables
     * and statement-pack property shares.
     */
    @Column(name = "vat_amount", nullable = false, precision = 14, scale = 2)
    private BigDecimal vatAmount = BigDecimal.ZERO;
}
