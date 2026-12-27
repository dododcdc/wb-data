import { z } from 'zod';
import type { DataSourcePluginDescriptor, PluginFieldDescriptor } from '../../api/datasource';
import type { OwnerStatus } from '../../api/groupSettings';

export const PLUGIN_EDITABLE_FIELDS = ['host', 'port', 'databaseName', 'username', 'password'] as const;
export type PluginEditableField = (typeof PLUGIN_EDITABLE_FIELDS)[number];

export type ConnectionParamField = `connectionParams.${string}`;
export type DataSourceFormFieldKey = 'name' | 'type' | PluginEditableField | ConnectionParamField;

export interface DataSourceFormValues {
    name: string;
    type: string;
    description: string;
    owner: string;
    ownerUserId: number | null;
    ownerName: string;
    ownerUsername: string;
    ownerStatus: OwnerStatus | null;
    host: string;
    port: string;
    databaseName: string;
    username: string;
    password: string;
    connectionParams: Record<string, unknown>;
    queryReadOnly: boolean;
}

export const MASKED_PASSWORD = '••••••••';
const SECRET_PARAM_KEY = /password|secret|token|credential|passwd|private[_-]?key/i;

export const EMPTY_FORM_VALUES: DataSourceFormValues = {
    name: '',
    type: '',
    description: '',
    owner: '',
    ownerUserId: null,
    ownerName: '',
    ownerUsername: '',
    ownerStatus: null,
    host: '',
    port: '',
    databaseName: '',
    username: '',
    password: '',
    connectionParams: {},
    queryReadOnly: false,
};

export function createEmptyFormValues(defaultOwnerUserId: number | null = null): DataSourceFormValues {
    return {
        ...EMPTY_FORM_VALUES,
        ownerUserId: defaultOwnerUserId,
        connectionParams: {},
    };
}

export function isPluginEditableField(key: string): key is PluginEditableField {
    return PLUGIN_EDITABLE_FIELDS.includes(key as PluginEditableField);
}

export function normalizeConnectionParams(params: Record<string, unknown>) {
    return Object.fromEntries(
        Object.entries(params).filter(([, value]) => value !== '' && value !== null && value !== undefined),
    );
}

export function connectionParamFieldKey(key: string): ConnectionParamField {
    return `connectionParams.${key}`;
}

export function getPluginField(
    descriptor: DataSourcePluginDescriptor | undefined,
    key: PluginEditableField,
) {
    return descriptor?.fields.find((field) => field.key === key);
}

export function getPluginFieldDefaultValue(
    descriptor: DataSourcePluginDescriptor | undefined,
    key: PluginEditableField,
) {
    return getPluginField(descriptor, key)?.defaultValue ?? '';
}

export function applyPluginDefaults(
    previousState: DataSourceFormValues,
    nextDescriptor: DataSourcePluginDescriptor | undefined,
    previousDescriptor?: DataSourcePluginDescriptor,
): DataSourceFormValues {
    if (!nextDescriptor) {
        return previousState;
    }

    let changed = false;
    const nextState: DataSourceFormValues = {
        ...previousState,
        connectionParams: normalizeConnectionParams(previousState.connectionParams),
    };

    for (const field of PLUGIN_EDITABLE_FIELDS) {
        // Never invent a password default — edit forms keep password empty until the user types one.
        if (field === 'password') {
            continue;
        }

        const currentValue = previousState[field];
        const previousDefault = getPluginFieldDefaultValue(previousDescriptor, field);
        const nextDefault = getPluginFieldDefaultValue(nextDescriptor, field);

        if (!currentValue || currentValue === previousDefault) {
            const normalizedNextValue = nextDefault ?? '';
            if (normalizedNextValue !== currentValue) {
                nextState[field] = normalizedNextValue;
                changed = true;
            }
        }
    }

    const nextConnectionParamFields = nextDescriptor.fields.filter((field) => field.section === 'connectionParams');
    const previousConnectionParamFields = previousDescriptor?.fields.filter((field) => field.section === 'connectionParams') ?? [];
    const nextConnectionParams: Record<string, unknown> = {};

    for (const field of nextConnectionParamFields) {
        const currentValue = nextState.connectionParams[field.key];
        const previousDefault = previousConnectionParamFields.find((previousField) => previousField.key === field.key)?.defaultValue ?? '';
        const nextDefault = field.defaultValue ?? '';
        if (currentValue === undefined || currentValue === previousDefault) {
            if (nextDefault !== '') {
                nextConnectionParams[field.key] = nextDefault;
            }
            continue;
        }

        nextConnectionParams[field.key] = currentValue;
    }

    if (JSON.stringify(nextConnectionParams) !== JSON.stringify(nextState.connectionParams)) {
        nextState.connectionParams = nextConnectionParams;
        changed = true;
    }

    return changed ? nextState : previousState;
}

export function getFieldLayoutClass(field: PluginFieldDescriptor) {
    if (field.key === 'host' || field.key === 'databaseName') {
        return 'span-2';
    }
    return undefined;
}

export function getFieldPlaceholder(field: PluginFieldDescriptor, isEdit: boolean, readOnly: boolean) {
    if (field.key === 'password') {
        if (readOnly) {
            return '********';
        }
        if (isEdit) {
            return '留空则保持当前密码';
        }
        if (field.placeholder?.startsWith('请输入')) {
            return undefined;
        }
    }

    return field.placeholder ?? undefined;
}

export function formatPlainValue(value: unknown): string {
    if (value === null || value === undefined) {
        return '';
    }
    if (typeof value === 'string') {
        return value.trim();
    }
    if (typeof value === 'number' || typeof value === 'boolean') {
        return String(value);
    }
    try {
        return JSON.stringify(value);
    } catch {
        return '';
    }
}

export function isSecretConnectionParam(key: string, field?: PluginFieldDescriptor) {
    return field?.inputType === 'password' || SECRET_PARAM_KEY.test(key);
}

const baseDataSourceSchema = z.object({
    name: z.string(),
    type: z.string(),
    description: z.string(),
    owner: z.string(),
    ownerUserId: z.number().nullable(),
    ownerName: z.string(),
    ownerUsername: z.string(),
    ownerStatus: z.custom<OwnerStatus | null>(),
    host: z.string(),
    port: z.string(),
    databaseName: z.string(),
    username: z.string(),
    password: z.string(),
    connectionParams: z.record(z.string(), z.unknown()),
    queryReadOnly: z.boolean(),
});

export function buildDataSourceSchema(
    plugin: DataSourcePluginDescriptor | undefined,
    mode: 'test' | 'save',
) {
    return baseDataSourceSchema.superRefine((values, ctx) => {
        if (mode === 'save' && !values.name.trim()) {
            ctx.addIssue({
                code: 'custom',
                path: ['name'],
                message: '请输入数据源名称',
            });
        }

        if (!values.type) {
            ctx.addIssue({
                code: 'custom',
                path: ['type'],
                message: '请选择数据源类型',
            });
        }

        if (!plugin) {
            return;
        }

        for (const field of plugin.fields) {
            if (!field.required) {
                continue;
            }

            if (field.section === 'connectionParams') {
                const value = String(values.connectionParams?.[field.key] ?? '').trim();
                if (!value) {
                    ctx.addIssue({
                        code: 'custom',
                        path: ['connectionParams', field.key],
                        message: `请输入${field.label}`,
                    });
                }
                continue;
            }

            if (!isPluginEditableField(field.key)) {
                continue;
            }

            const fieldKey = field.key;
            const value = values[fieldKey].trim();

            if (fieldKey === 'port') {
                if (!value) {
                    ctx.addIssue({
                        code: 'custom',
                        path: ['port'],
                        message: '请输入端口',
                    });
                    continue;
                }
                if (!/^\d+$/.test(value)) {
                    ctx.addIssue({
                        code: 'custom',
                        path: ['port'],
                        message: '端口必须为数字',
                    });
                    continue;
                }
                const port = Number.parseInt(value, 10);
                if (port < 1 || port > 65535) {
                    ctx.addIssue({
                        code: 'custom',
                        path: ['port'],
                        message: '端口必须在 1-65535 之间',
                    });
                }
                continue;
            }

            if (!value) {
                ctx.addIssue({
                    code: 'custom',
                    path: [fieldKey],
                    message: `请输入${field.label}`,
                });
            }
        }
    });
}

export function validateDataSourceValues(
    values: DataSourceFormValues,
    plugin: DataSourcePluginDescriptor | undefined,
    mode: 'test' | 'save',
) {
    return buildDataSourceSchema(plugin, mode).safeParse(values);
}
