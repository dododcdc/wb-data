import { KeyRound } from 'lucide-react';

export function AuthProviderIcon({ protocol, size = 16 }: { protocol: string; size?: number }) {
    const upper = protocol?.toUpperCase();
    if (upper === 'FEISHU') {
        return (
            <svg width={size} height={size} viewBox="0 0 24 24" fill="none" aria-hidden="true">
                <path d="M4.5 5.2L13.6 9.8L10.3 15.1L4.5 5.2Z" fill="#00D6B9" />
                <path d="M13.6 9.8L19.8 6.4L14.6 18.8L10.3 15.1L13.6 9.8Z" fill="#3370FF" />
                <path d="M4.5 5.2L10.3 15.1L7.8 18.5L4.5 5.2Z" fill="#1456F0" />
            </svg>
        );
    }
    if (upper === 'DINGTALK') {
        return (
            <svg width={size} height={size} viewBox="0 0 24 24" fill="none" aria-hidden="true">
                <circle cx="12" cy="12" r="10" fill="#0089FF" />
                <path
                    d="M16.9 7.8C16.2 7.4 13.7 6.8 11.4 6.5C8.9 6.2 7.4 7.7 7.9 9.5C8.3 10.9 10.4 11.7 11.8 12.1L9.6 12.2C8.8 12.2 8.5 13 9.1 13.5C10 14.2 11.5 14.6 12.7 14.8L11.6 18.1L16.3 13.3C16.7 12.9 16.5 12.2 15.9 12.1L14.2 11.9C15.9 11.2 17.7 9.6 17.5 8.5C17.4 8.1 17.2 7.9 16.9 7.8Z"
                    fill="#FFFFFF"
                />
            </svg>
        );
    }
    if (upper === 'WECOM') {
        return (
            <svg width={size} height={size} viewBox="0 0 24 24" fill="none" aria-hidden="true">
                <path
                    d="M12 3.5C7 3.5 3 6.9 3 11.1C3 13.4 4.2 15.5 6.2 16.9L5.4 20.1L8.9 18.3C9.9 18.6 10.9 18.7 12 18.7C17 18.7 21 15.3 21 11.1C21 6.9 17 3.5 12 3.5Z"
                    fill="#2BAD13"
                />
                <circle cx="9.2" cy="10.8" r="1.35" fill="#FFFFFF" />
                <circle cx="14.8" cy="10.8" r="1.35" fill="#FFFFFF" />
            </svg>
        );
    }
    return <KeyRound size={size} aria-hidden="true" />;
}
