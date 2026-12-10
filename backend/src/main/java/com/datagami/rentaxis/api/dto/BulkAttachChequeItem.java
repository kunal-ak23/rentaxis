package com.datagami.rentaxis.api.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * One scanned cheque assigned to one row of the lease's register.
 *
 * <p>{@code chequeId} names the row. {@code scheduleId} is what the same field
 * was called while instalments were payment schedules; it is kept as a JSON alias
 * so the dashboard's existing upload screen keeps binding without a change, and
 * either spelling carries a cheque id.</p>
 */
@Data
public class BulkAttachChequeItem {

    @NotNull
    @JsonAlias("scheduleId")
    private UUID chequeId;

    @NotBlank
    private String chequeNumber;

    @NotNull
    private LocalDate chequeDate;

    @NotBlank
    private String bankName;

    private String payerName;

    /** The account the cheque is drawn on, as the scan's OCR read it or the operator typed it (changeset 208). */
    @jakarta.validation.constraints.Size(max = 50)
    private String draweeAccountNo;

    /**
     * The bank routing number on the cheque's MICR line (changeset 210; UAE: 9 digits),
     * as the scan's OCR read it or the operator typed it. Format-checked when given.
     */
    @jakarta.validation.constraints.Size(max = 20)
    private String routingNumber;

    @NotBlank
    private String imageUrl;

    @NotBlank
    private String imageBlobPath;

    @NotNull
    private OffsetDateTime imageUploadedAt;

    /**
     * The operator ticked "attach anyway" for a scan whose payee matches none of
     * the organisation's valid payee names. Required for such a scan; ignored
     * otherwise. There is deliberately no payee field: the check reads the payee
     * the server recorded at extract time, not one from the request.
     */
    private Boolean payeeMismatchConfirmed;

    /** The register row this scan belongs to. */
    public UUID targetId() {
        return chequeId;
    }
}
