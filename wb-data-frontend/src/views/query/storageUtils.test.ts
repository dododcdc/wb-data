import { describe, expect, it } from 'vitest';
import {
    QUERY_DRAFT_SQL_MAX_CHARS,
    getQueryDraftSqlStorageKey,
    getStoredQueryDraftSql,
    mergeDatabaseOptions,
    pickSelectedDatabase,
    resolveDatabaseAfterLoad,
    saveStoredQueryDraftSql,
    shouldPreferDefaultDataSourceOnMount,
} from './storageUtils';

describe('mergeDatabaseOptions', () => {
    it('does not inject an unknown fallback database into the options', () => {
        expect(mergeDatabaseOptions(['wb_data', 'mysql'], 'transfer_demo')).toEqual(['wb_data', 'mysql']);
    });
});

describe('pickSelectedDatabase', () => {
    it('prefers the datasource configured database over remembered sticky names', () => {
        expect(pickSelectedDatabase(['wb_data', 'mysql', 'transfer_demo'], 'transfer_demo', 'wb_data')).toBe('wb_data');
    });

    it('uses remembered database when configured default is absent from the list', () => {
        expect(pickSelectedDatabase(['mysql', 'transfer_demo'], 'transfer_demo', 'wb_data')).toBe('transfer_demo');
    });

    it('falls back to the first loaded database when neither preferred nor default exists', () => {
        expect(pickSelectedDatabase(['alpha', 'beta'], 'transfer_demo', 'missing')).toBe('alpha');
    });

    it('returns empty when the datasource has no databases', () => {
        expect(pickSelectedDatabase([], 'transfer_demo', 'wb_data')).toBe('');
    });

    it('with blank connectionDefault, remembered can win (non-switch path)', () => {
        expect(pickSelectedDatabase(['wb_data', 'transfer_demo'], 'transfer_demo', '')).toBe('transfer_demo');
        expect(pickSelectedDatabase(['wb_data', 'transfer_demo'], 'transfer_demo', undefined)).toBe('transfer_demo');
    });
});

describe('resolveDatabaseAfterLoad', () => {
    it('ignores remembered database entirely on datasource switch', () => {
        expect(
            resolveDatabaseAfterLoad(['transfer_demo', 'wb_data', 'mysql'], {
                connectionDefault: 'wb_data',
                rememberedDatabase: 'transfer_demo',
                ignoreRemembered: true,
            }),
        ).toBe('wb_data');
    });

    it('on switch without connection default, uses first list item (not remembered)', () => {
        expect(
            resolveDatabaseAfterLoad(['transfer_demo', 'wb_data'], {
                rememberedDatabase: 'transfer_demo',
                ignoreRemembered: true,
            }),
        ).toBe('transfer_demo');
        // Still first item — but if connection default is present it wins:
        expect(
            resolveDatabaseAfterLoad(['transfer_demo', 'wb_data'], {
                connectionDefault: 'wb_data',
                rememberedDatabase: 'transfer_demo',
                ignoreRemembered: true,
            }),
        ).toBe('wb_data');
    });

    it('switch policy is connectionDefault || list[0] even when remembered matches a later item', () => {
        // API prioritizeConfiguredDatabase puts wb_data first; remembered must not win.
        expect(
            resolveDatabaseAfterLoad(['wb_data', 'mysql', 'transfer_demo'], {
                connectionDefault: undefined,
                rememberedDatabase: 'transfer_demo',
                ignoreRemembered: true,
            }),
        ).toBe('wb_data');
    });

    it('missing connectionDefault on switch still never uses remembered (util-level fetch-default policy)', () => {
        // After loadDatabases awaits getDataSourceById, connectionDefault should be filled.
        // If still blank, resolve must pick list[0], not sticky memory — covers the util contract
        // that ignoreRemembered means remembered is never consulted.
        expect(
            resolveDatabaseAfterLoad(['wb_data', 'transfer_demo'], {
                connectionDefault: '',
                rememberedDatabase: 'transfer_demo',
                ignoreRemembered: true,
            }),
        ).toBe('wb_data');
    });

    it('uses remembered database when not switching', () => {
        expect(
            resolveDatabaseAfterLoad(['transfer_demo', 'wb_data'], {
                connectionDefault: undefined,
                rememberedDatabase: 'transfer_demo',
                ignoreRemembered: false,
            }),
        ).toBe('transfer_demo');
    });

    it('non-switch still prefers connectionDefault over remembered', () => {
        expect(
            resolveDatabaseAfterLoad(['wb_data', 'transfer_demo'], {
                connectionDefault: 'wb_data',
                rememberedDatabase: 'transfer_demo',
                ignoreRemembered: false,
            }),
        ).toBe('wb_data');
    });

    it('explicit preferredDatabase beats connectionDefault when present in loaded databases', () => {
        expect(
            resolveDatabaseAfterLoad(['wb_data', 'analytics_dw', 'mysql'], {
                connectionDefault: 'wb_data',
                preferredDatabase: 'ANALYTICS_DW',
                ignoreRemembered: true,
            }),
        ).toBe('analytics_dw');

        expect(
            resolveDatabaseAfterLoad(['wb_data', 'mysql'], {
                connectionDefault: 'wb_data',
                preferredDatabase: 'removed_db',
                ignoreRemembered: true,
            }),
        ).toBe('wb_data');
    });
});

describe('shouldPreferDefaultDataSourceOnMount', () => {
    it('returns false safely when legacy performance.navigation is absent', () => {
        expect(shouldPreferDefaultDataSourceOnMount()).toBe(false);
    });
});

describe('query draft sql storage', () => {
    it('saves, loads, isolates by user and group, clears on empty, and skips oversized drafts', () => {
        localStorage.clear();

        expect(getQueryDraftSqlStorageKey(1, 10)).toBe('wb-query-draft-sql:u1:g10');
        expect(getQueryDraftSqlStorageKey(undefined, undefined)).toBe('wb-query-draft-sql:uanon:gdefault');

        saveStoredQueryDraftSql('SELECT 1;', 1, 10);
        saveStoredQueryDraftSql('SELECT 2;', 1, 20);
        saveStoredQueryDraftSql('SELECT 3;', 2, 10);

        expect(getStoredQueryDraftSql(1, 10)).toBe('SELECT 1;');
        expect(getStoredQueryDraftSql(1, 20)).toBe('SELECT 2;');
        expect(getStoredQueryDraftSql(2, 10)).toBe('SELECT 3;');

        saveStoredQueryDraftSql('', 1, 10);
        expect(getStoredQueryDraftSql(1, 10)).toBe('');

        saveStoredQueryDraftSql('x'.repeat(QUERY_DRAFT_SQL_MAX_CHARS + 1), 1, 10);
        expect(getStoredQueryDraftSql(1, 10)).toBe('');
    });
});
