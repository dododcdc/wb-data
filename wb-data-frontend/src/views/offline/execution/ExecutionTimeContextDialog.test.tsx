import { useState } from 'react';
import { fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { ExecutionTimeContextDialog } from './ExecutionTimeContextDialog';

function TestDialog() {
    const [overrides, setOverrides] = useState<Record<string, string>>({});
    return (
        <ExecutionTimeContextDialog
            open
            timezone="Asia/Shanghai"
            parameterKeys={[]}
            definitions={[{
                key: 'tenant_name',
                valueSource: 'CONSTANT',
                constantValue: 'tom',
                offsetDays: 0,
                sortOrder: 0,
            }]}
            plannedTime=""
            parameterOverrides={overrides}
            pending={false}
            onOpenChange={vi.fn()}
            onPlannedTimeChange={vi.fn()}
            onParameterOverridesChange={setOverrides}
            onConfirm={vi.fn()}
        />
    );
}

describe('ExecutionTimeContextDialog', () => {
    it('distinguishes an empty-string override from no override', () => {
        render(<TestDialog />);

        fireEvent.click(screen.getByRole('button', { name: /参数临时覆盖/ }));
        const enabled = screen.getByRole('checkbox', { name: '覆盖参数 tenant_name' });
        const value = screen.getByLabelText('参数 tenant_name 覆盖值');

        expect((value as HTMLInputElement).disabled).toBe(true);
        fireEvent.click(enabled);
        expect((value as HTMLInputElement).disabled).toBe(false);
        expect(screen.getByText('已覆盖 1 项')).toBeTruthy();

        fireEvent.change(value, { target: { value: 'jack' } });
        fireEvent.change(value, { target: { value: '' } });
        expect((enabled as HTMLInputElement).checked).toBe(true);
        expect(screen.getByText('已覆盖 1 项')).toBeTruthy();

        fireEvent.click(enabled);
        expect((value as HTMLInputElement).disabled).toBe(true);
        expect(screen.queryByText('已覆盖 1 项')).toBeNull();
    });

    it('requires confirmation checkbox when selecting prod or hitting env fallback', () => {
        const onConfirm = vi.fn();
        function EnvDialog({ initialEnv }: { initialEnv: string }) {
            const [envCode, setEnvCode] = useState(initialEnv);
            return (
                <ExecutionTimeContextDialog
                    open
                    timezone="Asia/Shanghai"
                    parameterKeys={[]}
                    envCode={envCode}
                    environments={[
                        { id: 1, code: 'prod', name: '生产环境', description: null, isProd: true, isDefaultDebug: false, isBuiltin: true, status: 'ACTIVE', sortOrder: 0, createdAt: '', updatedAt: '' },
                        { id: 2, code: 'dev', name: '测试环境', description: null, isProd: false, isDefaultDebug: true, isBuiltin: true, status: 'ACTIVE', sortOrder: 10, createdAt: '', updatedAt: '' },
                        { id: 3, code: 'uat', name: '验收环境', description: null, isProd: false, isDefaultDebug: false, isBuiltin: false, status: 'ACTIVE', sortOrder: 20, createdAt: '', updatedAt: '' },
                    ]}
                    definitions={[
                        {
                            key: 'ADS',
                            valueSource: 'CONSTANT',
                            constantValue: 'ads',
                            envValues: { dev: 'dev_ads' },
                            offsetDays: 0,
                            sortOrder: 0,
                        },
                    ]}
                    plannedTime=""
                    parameterOverrides={{}}
                    pending={false}
                    onOpenChange={vi.fn()}
                    onPlannedTimeChange={vi.fn()}
                    onParameterOverridesChange={vi.fn()}
                    onEnvCodeChange={setEnvCode}
                    onConfirm={onConfirm}
                />
            );
        }

        const { rerender } = render(<EnvDialog key="dev" initialEnv="dev" />);
        let startBtn = screen.getByRole('button', { name: '开始执行' }) as HTMLButtonElement;
        expect(startBtn.disabled).toBe(false);

        rerender(<EnvDialog key="uat" initialEnv="uat" />);
        expect(screen.getByRole('alert')).toBeTruthy();
        startBtn = screen.getByRole('button', { name: '开始执行' }) as HTMLButtonElement;
        expect(startBtn.disabled).toBe(true);
        fireEvent.click(screen.getByRole('checkbox', { name: '我已知晓上述参数将回退生产值，继续调试' }));
        expect(startBtn.disabled).toBe(false);

        rerender(<EnvDialog key="prod" initialEnv="prod" />);
        expect(screen.getByText(/当前选择了生产环境（prod）/)).toBeTruthy();
        startBtn = screen.getByRole('button', { name: '开始执行' }) as HTMLButtonElement;
        expect(startBtn.disabled).toBe(true);
        fireEvent.click(screen.getByRole('checkbox', { name: '我已知晓风险，确认使用生产环境参数调试' }));
        expect(startBtn.disabled).toBe(false);
        fireEvent.click(startBtn);
        expect(onConfirm).toHaveBeenCalledTimes(1);
    });
});
