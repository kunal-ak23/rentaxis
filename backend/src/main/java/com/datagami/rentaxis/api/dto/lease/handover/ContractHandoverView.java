package com.datagami.rentaxis.api.dto.lease.handover;

import com.datagami.rentaxis.domain.entity.enums.HandoverStage;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * One contract's file handover, for the panel on the contract page.
 *
 * @param stage                where the file is now ({@code WITH_LEASING} when it has never moved)
 * @param team                 who holds it: {@code LEASING} or {@code ACCOUNTS}
 * @param nextStage            where the next forward move takes it; null once filed
 * @param checklist            the items the holding team ticks before that move (empty once filed)
 * @param previousStage        where a return takes it; null while with leasing
 * @param expectedChequeCount  the paper cheques the contract's schedule says the file should hold
 * @param otherInstalmentCount instalments paid other than by cheque (cash, transfer, online)
 * @param stageSince           when the file reached its stage; null when it has never moved
 * @param history              every move, oldest first
 * @param optionalItems        the checklist items that may be marked "Not applicable" instead of ticked
 */
public record ContractHandoverView(
        UUID leaseId,
        HandoverStage stage,
        HandoverStage.Team team,
        HandoverStage nextStage,
        List<String> checklist,
        HandoverStage previousStage,
        long expectedChequeCount,
        long otherInstalmentCount,
        Instant stageSince,
        List<HandoverEventView> history,
        List<String> optionalItems) {
}
