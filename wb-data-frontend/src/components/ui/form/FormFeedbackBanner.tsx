import type { CSSProperties, ReactNode } from 'react';
import { AlertCircle, CheckCircle } from 'lucide-react';
import '../form-input-group.css';

export interface FormFeedbackBannerProps {
    tone: 'info' | 'success' | 'error';
    message: ReactNode;
    loading?: boolean;
    className?: string;
    style?: CSSProperties;
    role?: 'status' | 'alert';
    ariaLive?: 'polite' | 'assertive' | 'off';
}

export function FormFeedbackBanner({
    tone,
    message,
    loading = false,
    className,
    style,
    role,
    ariaLive,
}: FormFeedbackBannerProps) {
    const toneClass = `form-feedback-${tone}`;
    const classes = ['form-feedback', toneClass, className].filter(Boolean).join(' ');

    return (
        <div className={classes} role={role} aria-live={ariaLive} style={style}>
            {loading ? (
                <div className="form-feedback-spinner" aria-hidden="true" />
            ) : tone === 'success' ? (
                <CheckCircle size={14} aria-hidden="true" />
            ) : (
                <AlertCircle size={14} aria-hidden="true" />
            )}
            <span>{message}</span>
        </div>
    );
}
