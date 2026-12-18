package com.datagami.rentaxis.api.dto.moveout;

import com.datagami.rentaxis.domain.entity.enums.MoveOutKind;
import com.datagami.rentaxis.domain.entity.enums.MoveOutPenaltyBasis;
import com.datagami.rentaxis.domain.entity.enums.NoticeChannel;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * The body of a move-out case's create, update and preview.
 *
 * @param kind                   normal vacating or early termination
 * @param noticeDate             the day the tenant told the landlord; not in the future
 * @param noticeChannel          renewal notice reply, application, phone or e-mail
 * @param requestedMoveOutDate   the day the tenant asks to leave
 * @param penaltyOption          early termination: OPTION_A (default) or OPTION_B; ignored for normal vacating
 * @param appliedPenalty         the penalty to charge; null = the standard figure
 * @param penaltyOverrideReason  required when {@code appliedPenalty} is not the standard figure
 * @param appliedPullout         the cheque pull-out charge to charge; null = the standard figure
 * @param pulloutOverrideReason  required when {@code appliedPullout} is not the standard figure
 * @param notes                  free text
 */
public record MoveOutCaseRequest(MoveOutKind kind, LocalDate noticeDate, NoticeChannel noticeChannel,
                                 LocalDate requestedMoveOutDate, MoveOutPenaltyBasis penaltyOption,
                                 BigDecimal appliedPenalty, @Size(max = 2000) String penaltyOverrideReason,
                                 BigDecimal appliedPullout, @Size(max = 2000) String pulloutOverrideReason,
                                 @Size(max = 4000) String notes) { }
