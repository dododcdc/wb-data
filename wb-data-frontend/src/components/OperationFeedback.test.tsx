import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { useFeedbackStore } from '../hooks/useOperationFeedback';
import { OperationFeedback } from './OperationFeedback';

describe('OperationFeedback', () => {
    beforeEach(() => {
        useFeedbackStore.setState({ current: null, timerId: null });
    });

    afterEach(() => {
        cleanup();
        useFeedbackStore.setState({ current: null, timerId: null });
    });

    it('renders optional action button, dismisses current toast, and runs callback on click', () => {
        const onUndo = vi.fn();
        useFeedbackStore.getState().show({
            tone: 'success',
            title: '已填入历史 SQL',
            detail: '已切换至 ec_mysql / ecommerce_demo。',
            action: {
                label: '撤销',
                onClick: onUndo,
            },
        }, 6000);

        render(<OperationFeedback />);

        expect(screen.getByText('已填入历史 SQL')).toBeTruthy();
        const button = screen.getByRole('button', { name: '撤销' });
        fireEvent.click(button);

        expect(onUndo).toHaveBeenCalledTimes(1);
        expect(useFeedbackStore.getState().current).toBeNull();
    });
});
