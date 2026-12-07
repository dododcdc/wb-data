import type { ReactNode } from 'react';
import '../form-input-group.css';

export interface FormFieldGroupProps {
    htmlFor?: string;
    label: ReactNode;
    required?: boolean;
    className?: string;
    error?: string | boolean | null;
    help?: ReactNode;
    children: ReactNode;
}

export function FormFieldGroup({
    htmlFor,
    label,
    required = false,
    className,
    error,
    help,
    children,
}: FormFieldGroupProps) {
    const hasError = Boolean(error);
    const errorMessage = typeof error === 'string' && error.trim().length > 0 ? error : null;
    const classes = ['form-input-group', className, hasError ? 'has-error' : '']
        .filter(Boolean)
        .join(' ');

    return (
        <div className={classes}>
            <label htmlFor={htmlFor}>
                {label}
                {required ? (
                    <>
                        {' '}
                        <span className="required">*</span>
                    </>
                ) : null}
            </label>
            {children}
            {help ? <span className="form-input-help">{help}</span> : null}
            {errorMessage ? (
                <span className="form-input-error" role="alert">
                    {errorMessage}
                </span>
            ) : null}
        </div>
    );
}
