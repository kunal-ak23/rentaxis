package com.datagami.rentaxis.api.dto.moveout;

import java.math.BigDecimal;

/**
 * Settings › Move-out: the vacating SOP's figures for this organisation.
 *
 * @param noticeThresholdDays       notice given fewer days than this before expiry is short notice (default 60)
 * @param shortNoticePenaltyDays    the short-notice penalty, in days' rent (default 10)
 * @param optionAMonths             early termination option A, in months' rent (default 1)
 * @param optionBMonths             early termination option B, in months' rent (default 2)
 * @param chequePulloutFee          charged per post-dated cheque pulled back on an early termination (default 0)
 * @param requireClearanceDocuments true: accounts cannot approve a case until its DEWA, gas and inspection
 *                                  documents are uploaded; false (default): the case only warns
 */
public record MoveOutSettingsDTO(Integer noticeThresholdDays, Integer shortNoticePenaltyDays,
                                 Integer optionAMonths, Integer optionBMonths,
                                 BigDecimal chequePulloutFee, Boolean requireClearanceDocuments) { }
