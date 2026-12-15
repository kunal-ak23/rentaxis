"use client";

import { useEffect, useState } from "react";
import { useTranslations } from "next-intl";
import { Landmark } from "lucide-react";
import {
    fetchLastBankDetails, fillEmptyBankDetails, noBankDetailsTyped, type BankDetails, type LastBankDetails,
} from "@/lib/cheques/bankPrefill";

/**
 * Client ask (14 Dec 2026): the renter's last-used bank, routing number and account
 * number, offered above a cheque grid while none is typed yet. One click fills the
 * empty bank fields of every cheque row; nothing is filled unasked, and every row
 * stays editable. Offers nothing when the renter has no cheque that carries them,
 * or when the read fails.
 */
export default function LastBankDetailsOffer<R extends BankDetails & { mode?: string | null }>({
    leaseId, rows, onChange, testIdPrefix,
}: {
    leaseId: string;
    rows: R[];
    onChange: (rows: R[]) => void;
    testIdPrefix: string;
}) {
    const t = useTranslations("Leasing");
    const [last, setLast] = useState<LastBankDetails | null>(null);

    useEffect(() => {
        const ctrl = new AbortController();
        setLast(null);
        fetchLastBankDetails(leaseId, ctrl.signal)
            .then(d => { if (!ctrl.signal.aborted) setLast(d); })
            .catch(() => { /* an offer, not a requirement: nothing to show */ });
        return () => ctrl.abort();
    }, [leaseId]);

    if (!last || !noBankDetailsTyped(rows)) return null;
    return (
        <div data-testid={`${testIdPrefix}-last-bank`}
             className="mb-2 flex flex-wrap items-center gap-x-3 gap-y-1.5 rounded-lg border border-border bg-input/40 px-3 py-2 text-[11px]">
            <Landmark size={13} className="text-muted shrink-0" aria-hidden />
            <span className="text-muted">
                {t("lastBankOffer")}{" "}
                <span className="font-semibold text-foreground">{last.payeeBank || "—"}</span>
                {" · "}{t("routingNo")} <bdi dir="ltr" className="font-mono tabular-nums text-foreground">{last.routingNumber}</bdi>
                {" · "}{t("accountNo")} <bdi dir="ltr" className="font-mono tabular-nums text-foreground">{last.draweeAccountNo}</bdi>
            </span>
            <button type="button" data-testid={`${testIdPrefix}-last-bank-use`}
                    onClick={() => onChange(fillEmptyBankDetails(rows, last))}
                    className="ms-auto px-2.5 py-1 rounded-md border border-border font-semibold text-foreground hover:bg-input cursor-pointer">
                {t("lastBankUse")}
            </button>
        </div>
    );
}
