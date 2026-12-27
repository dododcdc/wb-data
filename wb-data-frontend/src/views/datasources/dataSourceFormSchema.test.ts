import { describe, expect, it } from 'vitest';
import type { DataSourcePluginDescriptor } from '../../api/datasource';
import {
    applyPluginDefaults,
    createEmptyFormValues,
    validateDataSourceValues,
} from './dataSourceFormSchema';

const mysqlPlugin: DataSourcePluginDescriptor = {
    type: 'MYSQL',
    label: 'MySQL',
    order: 10,
    helperText: '',
    supportsConnectionTest: true,
    fields: [
        { key: 'host', section: 'connection', label: '主机地址', placeholder: '', inputType: 'text', required: true, defaultValue: null },
        { key: 'port', section: 'connection', label: '端口', placeholder: '3306', inputType: 'text', required: true, defaultValue: '3306' },
        { key: 'databaseName', section: 'connection', label: '数据库名', placeholder: '', inputType: 'text', required: true, defaultValue: null },
        { key: 'useSsl', section: 'connectionParams', label: 'SSL', placeholder: '', inputType: 'text', required: true, defaultValue: 'false' },
        { key: 'username', section: 'authentication', label: '用户名', placeholder: '', inputType: 'text', required: true, defaultValue: null },
        { key: 'password', section: 'authentication', label: '密码', placeholder: '', inputType: 'password', required: false, defaultValue: null },
    ],
};

const hivePlugin: DataSourcePluginDescriptor = {
    type: 'HIVE',
    label: 'Hive',
    order: 20,
    helperText: '',
    supportsConnectionTest: true,
    fields: [
        { key: 'host', section: 'connection', label: 'HiveServer2 地址', placeholder: '', inputType: 'text', required: true, defaultValue: null },
        { key: 'port', section: 'connection', label: '端口', placeholder: '10000', inputType: 'text', required: true, defaultValue: '10000' },
        { key: 'databaseName', section: 'connection', label: '默认数据库', placeholder: '', inputType: 'text', required: true, defaultValue: 'default' },
        { key: 'username', section: 'authentication', label: '用户名', placeholder: '', inputType: 'text', required: true, defaultValue: null },
    ],
};

describe('dataSourceFormSchema', () => {
    it('allows empty name in test mode while still requiring name in save mode', () => {
        const values = {
            ...createEmptyFormValues(1),
            type: 'HIVE',
            host: 'omarchy.local',
            port: '10000',
            databaseName: 'default',
            username: 'hive',
        };

        expect(validateDataSourceValues(values, hivePlugin, 'test').success).toBe(true);
        const saveResult = validateDataSourceValues(values, hivePlugin, 'save');
        expect(saveResult.success).toBe(false);
        if (!saveResult.success) {
            expect(saveResult.error.issues.map((issue) => issue.path.join('.'))).toContain('name');
        }
    });

    it('validates port format and range and required connectionParams', () => {
        const baseValues = {
            ...createEmptyFormValues(1),
            name: 'prod_mysql',
            type: 'MYSQL',
            host: 'localhost',
            port: 'abc',
            databaseName: 'analytics',
            username: 'root',
            connectionParams: {},
        };

        const nonNumeric = validateDataSourceValues(baseValues, mysqlPlugin, 'save');
        expect(nonNumeric.success).toBe(false);
        if (!nonNumeric.success) {
            expect(nonNumeric.error.issues).toEqual(
                expect.arrayContaining([
                    expect.objectContaining({ path: ['port'], message: '端口必须为数字' }),
                    expect.objectContaining({ path: ['connectionParams', 'useSsl'] }),
                ]),
            );
        }

        const outOfRange = validateDataSourceValues(
            { ...baseValues, port: '70000', connectionParams: { useSsl: 'true' } },
            mysqlPlugin,
            'save',
        );
        expect(outOfRange.success).toBe(false);
        if (!outOfRange.success) {
            expect(outOfRange.error.issues).toEqual(
                expect.arrayContaining([
                    expect.objectContaining({ path: ['port'], message: '端口必须在 1-65535 之间' }),
                ]),
            );
        }
    });

    it('produces Chinese required messages without Invalid input (SIM-002)', () => {
        const values = {
            ...createEmptyFormValues(1),
            type: 'MYSQL',
            host: '',
            port: '',
            databaseName: '',
            username: '',
            password: '',
            connectionParams: { useSsl: '' },
        };

        const result = validateDataSourceValues(values, mysqlPlugin, 'save');
        expect(result.success).toBe(false);
        if (!result.success) {
            for (const issue of result.error.issues) {
                expect(issue.message).toBeTruthy();
                expect(issue.message).not.toBe('Invalid input');
                expect(issue.message).toMatch(/[一-龥]/);
            }
            const byPath = Object.fromEntries(
                result.error.issues.map((issue) => [issue.path.join('.'), issue.message]),
            );
            expect(byPath).toMatchObject({
                name: '请输入数据源名称',
                host: '请输入主机地址',
                port: '请输入端口',
                databaseName: '请输入数据库名',
                username: '请输入用户名',
                'connectionParams.useSsl': '请输入SSL',
            });
            expect(byPath.password).toBeUndefined();
        }

        const noType = validateDataSourceValues({ ...values, type: '' }, mysqlPlugin, 'test');
        expect(noType.success).toBe(false);
        if (!noType.success) {
            expect(noType.error.issues.map((issue) => issue.message)).not.toContain('Invalid input');
            expect(noType.error.issues.find((issue) => issue.path[0] === 'type')?.message).toBe('请选择数据源类型');
        }
    });

    it('replaces unchanged plugin default values when switching plugin descriptors', () => {
        const initial = applyPluginDefaults(
            { ...createEmptyFormValues(1), type: 'MYSQL' },
            mysqlPlugin,
        );
        expect(initial.port).toBe('3306');
        expect(initial.connectionParams).toEqual({ useSsl: 'false' });

        const switched = applyPluginDefaults(
            { ...initial, type: 'HIVE', host: 'custom-host' },
            hivePlugin,
            mysqlPlugin,
        );
        expect(switched.host).toBe('custom-host');
        expect(switched.port).toBe('10000');
        expect(switched.databaseName).toBe('default');
        expect(switched.connectionParams).toEqual({});
    });
});
