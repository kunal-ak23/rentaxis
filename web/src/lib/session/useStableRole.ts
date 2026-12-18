"use client";

import { useState } from "react";
import { useSession } from "next-auth/react";
import type { UserRole } from "@/lib/rbac";

/**
 * The signed-in user's role, kept through a transient null session.
 *
 * next-auth v4 refetches the session on window focus, and a refetch that fails
 * (a network blip) briefly reports no session. A page that renders a spinner
 * while the role is unknown would then unmount its form and mount a fresh one,
 * losing everything typed — the likely cause of the 16 Dec "choosing the
 * property reset the vendor" report on the payment voucher. Like
 * `AuthenticatedLayout` (QA-38), this keeps the last role it saw; a real
 * sign-out is the layout's to handle (it sends the user to sign in).
 *
 * Undefined only until the first session has loaded.
 */
export function useStableRole(): UserRole | undefined {
    const { data } = useSession();
    const live = data?.user?.role as UserRole | undefined;
    const [last, setLast] = useState<UserRole | undefined>(live);
    if (live && live !== last) setLast(live);
    return live ?? last;
}
