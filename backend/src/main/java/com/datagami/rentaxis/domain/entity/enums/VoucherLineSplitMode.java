package com.datagami.rentaxis.domain.entity.enums;

/**
 * How a "Common" supplier invoice line spreads its net amount across properties
 * (changeset 222): in equal shares, or by amounts the user typed. Either way the
 * last share absorbs the rounding, so the shares always sum to the line.
 */
public enum VoucherLineSplitMode {
    EQUAL,
    AMOUNT
}
