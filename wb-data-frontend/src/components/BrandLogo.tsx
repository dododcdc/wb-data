import './BrandLogo.css';

export type BrandLogoSize = 'sm' | 'md' | 'lg';
export type BrandLogoVariant = 'lockup' | 'mark';

const MARK_SIZES: Record<BrandLogoSize, number> = {
    sm: 22,
    md: 26,
    lg: 34,
};

export interface BrandMarkProps {
    size?: BrandLogoSize;
    className?: string;
}

export function BrandMark({ size = 'md', className }: BrandMarkProps) {
    const dimension = MARK_SIZES[size];
    const classes = ['brand-mark', className].filter(Boolean).join(' ');

    return (
        <svg
            width={dimension}
            height={dimension}
            viewBox="0 0 32 32"
            fill="none"
            xmlns="http://www.w3.org/2000/svg"
            aria-hidden="true"
            className={classes}
        >
            <rect className="brand-mark-bg" width="32" height="32" rx="8.5" />
            <rect className="brand-mark-frame" x="0.5" y="0.5" width="31" height="31" rx="8" fill="none" />
            <path
                className="brand-mark-stroke"
                d="M7.6 10.8 L11.45 21.2 L15.8 12.8 L20.15 21.2 L21.65 16.73"
                fill="none"
                strokeWidth="2.85"
                strokeLinecap="round"
                strokeLinejoin="round"
            />
            <circle className="brand-mark-node" cx="23.65" cy="10.8" r="2.45" />
        </svg>
    );
}

export interface BrandLogoProps {
    variant?: BrandLogoVariant;
    size?: BrandLogoSize;
    className?: string;
}

export function BrandLogo({ variant = 'lockup', size = 'md', className }: BrandLogoProps) {
    const classes = ['brand-logo', `brand-logo--${size}`, className].filter(Boolean).join(' ');

    return (
        <span className={classes}>
            <BrandMark size={size} />
            {variant === 'lockup' && (
                <span className="brand-wordmark">
                    <span className="brand-wordmark-wb">WB</span>
                    <span className="brand-wordmark-data">Data</span>
                </span>
            )}
        </span>
    );
}
