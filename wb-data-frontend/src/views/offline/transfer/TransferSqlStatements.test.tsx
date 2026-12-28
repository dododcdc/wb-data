import { fireEvent, render, screen } from '@testing-library/react';
import { useState } from 'react';
import { describe, expect, it, vi } from 'vitest';

import { SqlStatements } from './TransferSqlStatements';

const help = '传输前执行，前置 SQL 失败则不进行传输。';

describe('SqlStatements', () => {
    it('renders an empty list for a null statement list without emitting changes', () => {
        const onChange = vi.fn();
        render(<SqlStatements label="前置 SQL" statements={null} help={help} onChange={onChange} />);

        expect(screen.getByRole('button', { name: '前置 SQL 0/5' })).toBeTruthy();
        expect(screen.queryByRole('textbox')).toBeNull();
        expect(onChange).not.toHaveBeenCalled();
    });

    it('renders an empty list for an undefined statement list without emitting changes', () => {
        const onChange = vi.fn();
        render(<SqlStatements label="前置 SQL" statements={undefined} help={help} onChange={onChange} />);

        expect(screen.getByRole('button', { name: '前置 SQL 0/5' })).toBeTruthy();
        expect(screen.queryByRole('textbox')).toBeNull();
        expect(onChange).not.toHaveBeenCalled();
    });

    it('shows the unconfigured hint for a null statement list in read-only mode', () => {
        render(<SqlStatements label="前置 SQL" statements={null} help={help} readOnly onChange={vi.fn()} />);

        expect(screen.getByRole('button', { name: '前置 SQL 0 条' })).toBeTruthy();
        expect(screen.getByText('未配置前置 SQL')).toBeTruthy();
    });

    it('emits a clean empty statement when the user adds one to a null list', () => {
        const onChange = vi.fn();
        render(<SqlStatements label="前置 SQL" statements={null} help={help} onChange={onChange} />);

        fireEvent.click(screen.getByRole('button', { name: '前置 SQL 0/5' }));
        fireEvent.click(screen.getByRole('button', { name: '添加前置 SQL' }));

        expect(onChange).toHaveBeenCalledTimes(1);
        const emitted = onChange.mock.calls[0][0];
        expect(Array.isArray(emitted)).toBe(true);
        expect(emitted).toEqual(['']);
    });

    it('edits and deletes statements of a null list through clean arrays', () => {
        const onChange = vi.fn();
        function ControlledStatements() {
            const [statements, setStatements] = useState<string[] | null>(null);
            return (
                <SqlStatements
                    label="前置 SQL"
                    statements={statements}
                    help={help}
                    onChange={(next) => {
                        onChange(next);
                        setStatements(next);
                    }}
                />
            );
        }
        render(<ControlledStatements />);

        fireEvent.click(screen.getByRole('button', { name: '前置 SQL 0/5' }));
        fireEvent.click(screen.getByRole('button', { name: '添加前置 SQL' }));
        expect(onChange.mock.lastCall?.[0]).toEqual(['']);
        onChange.mockClear();

        fireEvent.change(screen.getByRole('textbox', { name: '前置 SQL 第 1 条' }), { target: { value: 'SELECT 1' } });
        const edited = onChange.mock.calls[0][0];
        expect(Array.isArray(edited)).toBe(true);
        expect(edited).toEqual(['SELECT 1']);

        onChange.mockClear();
        fireEvent.click(screen.getByRole('button', { name: '删除前置 SQL第 1 条' }));
        const removed = onChange.mock.calls[0][0];
        expect(Array.isArray(removed)).toBe(true);
        expect(removed).toEqual([]);
    });
});
