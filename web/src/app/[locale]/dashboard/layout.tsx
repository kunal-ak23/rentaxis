import AuthenticatedLayout from "@/components/layout/AuthenticatedLayout";
import { serverIdleMs } from "@/lib/session/idle";

// Read per request, not at build: SESSION_IDLE_TIMEOUT_MINUTES is a run-time setting.
export const dynamic = "force-dynamic";

export default function DashboardLayout({
    children,
}: {
    children: React.ReactNode;
}) {
    return (
        <AuthenticatedLayout idleMs={serverIdleMs()}>
            {children}
        </AuthenticatedLayout>
    );
}
