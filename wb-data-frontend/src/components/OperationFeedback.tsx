import { AlertCircle, AlertTriangle, CheckCircle2, LoaderCircle } from 'lucide-react';
import { useFeedbackStore } from '../hooks/useOperationFeedback';

const toneConfig = {
    success: { icon: CheckCircle2, iconClass: 'text-[var(--color-success)]' },
    error: { icon: AlertCircle, iconClass: 'text-[var(--color-error)]' },
    warning: { icon: AlertTriangle, iconClass: 'text-[var(--color-warning)]' },
    info: { icon: LoaderCircle, iconClass: 'text-[var(--color-info)]' },
} as const;

export function OperationFeedback() {
    const current = useFeedbackStore((s) => s.current);
    const dismiss = useFeedbackStore((s) => s.dismiss);

    if (!current) return null;

    const { icon: Icon, iconClass } = toneConfig[current.tone];
    const detail = current.detail?.trim();
    const showDetail = Boolean(detail && detail !== current.title.trim());
    const action = current.action;

    return (
        <section
            className="animate-ofb-toast-in fixed top-5 left-1/2 z-[var(--z-toast)] flex min-w-[200px] max-w-[min(560px,calc(100vw-32px))] -translate-x-1/2 items-center gap-3 rounded-[var(--radius-lg)] border border-[var(--color-border)] bg-[var(--color-bg-primary)] px-4 py-2.5 shadow-[var(--shadow-lg)]"
            role={current.tone === 'error' || current.tone === 'warning' ? 'alert' : 'status'}
            aria-live="polite"
            data-tone={current.tone}
        >
            <div className="flex min-w-0 flex-1 items-start gap-2.5">
                <div className={`flex h-5 shrink-0 items-center justify-center ${iconClass}`} aria-hidden="true">
                    <Icon size={18} />
                </div>
                <div className="flex min-w-0 flex-wrap items-baseline gap-x-2 gap-y-0.5 text-[length:var(--text-md)] font-medium leading-5 text-[var(--color-text-primary)]">
                    <strong className="whitespace-nowrap font-semibold">{current.title}</strong>
                    {showDetail && (
                        <p title={detail} className="m-0 line-clamp-3 [overflow-wrap:anywhere] text-[length:var(--text-sm)] leading-[1.45] text-[var(--color-text-muted)]">
                            {detail}
                        </p>
                    )}
                </div>
            </div>
            {action ? (
                <button
                    type="button"
                    className="shrink-0 cursor-pointer rounded-[var(--radius-sm)] border border-[var(--color-border)] bg-[var(--color-bg-secondary)] px-2.5 py-1 text-[length:var(--text-sm)] font-medium text-[var(--color-accent)] transition-colors hover:border-[var(--color-accent)] hover:bg-[var(--color-accent-glow)] focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-[var(--color-accent)]"
                    onClick={() => {
                        dismiss();
                        action.onClick();
                    }}
                >
                    {action.label}
                </button>
            ) : null}
        </section>
    );
}
