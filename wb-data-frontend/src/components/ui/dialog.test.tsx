import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { useState } from 'react';
import { afterEach, describe, expect, it } from 'vitest';

import { SimpleSelect } from '../SimpleSelect';
import { DateTimePicker } from './DateTimePicker';
import { Dialog, DialogContent, DialogHeader, DialogTitle } from './dialog';
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from './select';

afterEach(cleanup);

function DialogWithSimpleSelect() {
    const [open, setOpen] = useState(true);
    const [name, setName] = useState('sim_dev');
    const [role, setRole] = useState('DEVELOPER');
    return (
        <Dialog open={open} onOpenChange={setOpen}>
            <DialogContent>
                <DialogHeader>
                    <DialogTitle>新建用户</DialogTitle>
                </DialogHeader>
                <input aria-label="用户名" value={name} onChange={(e) => setName(e.target.value)} />
                <SimpleSelect
                    ariaLabel="系统角色"
                    value={role}
                    options={[
                        { value: 'DEVELOPER', label: '开发者' },
                        { value: 'ADMIN', label: '管理员' },
                    ]}
                    onChange={setRole}
                />
            </DialogContent>
        </Dialog>
    );
}

function DialogWithBaseSelect() {
    const [open, setOpen] = useState(true);
    const [value, setValue] = useState('mysql');
    return (
        <Dialog open={open} onOpenChange={setOpen}>
            <DialogContent>
                <DialogHeader>
                    <DialogTitle>新建数据源</DialogTitle>
                </DialogHeader>
                <Select value={value} onValueChange={(next) => next && setValue(next)}>
                    <SelectTrigger aria-label="数据源类型">
                        <SelectValue />
                    </SelectTrigger>
                    <SelectContent>
                        <SelectItem value="mysql">MySQL</SelectItem>
                        <SelectItem value="hive">Hive</SelectItem>
                    </SelectContent>
                </Select>
            </DialogContent>
        </Dialog>
    );
}

function DialogWithDateTimePicker() {
    const [open, setOpen] = useState(true);
    const [date, setDate] = useState('2026-12-27');
    return (
        <Dialog open={open} onOpenChange={setOpen}>
            <DialogContent>
                <DialogHeader>
                    <DialogTitle>新建批量补数批次</DialogTitle>
                </DialogHeader>
                <DateTimePicker
                    mode="date"
                    ariaLabel="开始业务日期"
                    value={date}
                    onChange={setDate}
                />
            </DialogContent>
        </Dialog>
    );
}

describe('Dialog nested overlay Escape handling (SIM-001)', () => {
    it('closes an open SimpleSelect on first Escape without closing the parent dialog, then closes dialog on second Escape', async () => {
        render(<DialogWithSimpleSelect />);

        const trigger = screen.getByRole('combobox', { name: '系统角色' });
        fireEvent.click(trigger);
        expect(await screen.findByRole('listbox')).toBeTruthy();

        fireEvent.keyDown(document.activeElement ?? document.body, { key: 'Escape' });
        await waitFor(() => {
            expect(screen.queryByRole('listbox')).toBeNull();
        });
        expect(screen.getByRole('dialog', { name: '新建用户' })).toBeTruthy();
        expect((screen.getByLabelText('用户名') as HTMLInputElement).value).toBe('sim_dev');

        fireEvent.keyDown(document.activeElement ?? document.body, { key: 'Escape' });
        await waitFor(() => {
            expect(screen.queryByRole('dialog', { name: '新建用户' })).toBeNull();
        });
    });

    it('closes an open ui/Select on first Escape without closing the parent dialog, then closes dialog on second Escape', async () => {
        render(<DialogWithBaseSelect />);

        const trigger = screen.getByRole('combobox', { name: '数据源类型' });
        fireEvent.click(trigger);
        expect(await screen.findByRole('listbox')).toBeTruthy();

        fireEvent.keyDown(document.activeElement ?? document.body, { key: 'Escape' });
        await waitFor(() => {
            expect(screen.queryByRole('listbox')).toBeNull();
        });
        expect(screen.getByRole('dialog', { name: '新建数据源' })).toBeTruthy();

        fireEvent.keyDown(document.activeElement ?? document.body, { key: 'Escape' });
        await waitFor(() => {
            expect(screen.queryByRole('dialog', { name: '新建数据源' })).toBeNull();
        });
    });

    it('closes an open DateTimePicker popover on first Escape without closing the parent dialog, then closes dialog on second Escape', async () => {
        render(<DialogWithDateTimePicker />);

        const trigger = screen.getByRole('button', { name: '开始业务日期' });
        fireEvent.click(trigger);
        expect(await screen.findByText('快捷选择')).toBeTruthy();

        fireEvent.keyDown(document.activeElement ?? document.body, { key: 'Escape' });
        await waitFor(() => {
            expect(screen.queryByText('快捷选择')).toBeNull();
        });
        expect(screen.getByRole('dialog', { name: '新建批量补数批次' })).toBeTruthy();

        fireEvent.keyDown(document.activeElement ?? document.body, { key: 'Escape' });
        await waitFor(() => {
            expect(screen.queryByRole('dialog', { name: '新建批量补数批次' })).toBeNull();
        });
    });

    it('renders right-side drawer layout classes and closes on Escape when drawer prop is set', async () => {
        function DrawerHost() {
            const [open, setOpen] = useState(true);
            return (
                <Dialog open={open} onOpenChange={setOpen}>
                    <DialogContent drawer hideClose aria-describedby={undefined}>
                        <DialogTitle>侧边抽屉</DialogTitle>
                        <div>内容区</div>
                    </DialogContent>
                </Dialog>
            );
        }

        render(<DrawerHost />);

        const dialog = screen.getByRole('dialog', { name: '侧边抽屉' });
        expect(dialog.className).toContain('dialog-content-drawer');
        expect(dialog.parentElement?.className).toContain('dialog-positioner-drawer');

        fireEvent.keyDown(dialog, { key: 'Escape' });
        await waitFor(() => {
            expect(screen.queryByRole('dialog', { name: '侧边抽屉' })).toBeNull();
        });
    });
});
