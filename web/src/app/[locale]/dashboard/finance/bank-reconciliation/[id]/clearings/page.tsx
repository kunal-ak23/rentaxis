"use client";

import { useParams } from "next/navigation";
import { ClearingReview } from "@/components/finance/bankrec/ClearingReview";

/** Statement first (client meeting 14 Dec 2026): review the cheque clearings the imported statement proposes. */
export default function BankClearingReviewPage() {
    const params = useParams<{ id: string }>();
    return <ClearingReview bankAccountId={params.id} />;
}
