import AuthenticatedLayout from "@/components/layout/AuthenticatedLayout";
import IdleTimeout from "@/components/layout/IdleTimeout";
import { serverIdleMs } from "@/lib/session/idle";

// Read per request, not at build: SESSION_IDLE_TIMEOUT_MINUTES is a run-time setting.
export const dynamic = "force-dynamic";

export default function DashboardLayout({
    children,
}: {
    children: React.ReactNode;
}) {
    return (
        <AuthenticatedLayout>
            <IdleTimeout idleMs={serverIdleMs()} />
            {children}
        </AuthenticatedLayout>
    );
}
