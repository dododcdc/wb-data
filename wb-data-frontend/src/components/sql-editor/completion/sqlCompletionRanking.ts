/**
 * SQL 补全候选项排序权重与去重收集器
 */

import type * as Monaco from 'monaco-editor';

export const COMPLETION_RANK = {
    EXACT_MEMBER: '00',
    SOURCE_COLUMN: '01',
    CONTEXT_PRIMARY: '02',
    CONTEXT_CTE: '04',
    CONTEXT_DATABASE: '05',
    CONTEXT_TABLE: '08',
    QUALIFIED_DB_TABLE: '10',
    FALLBACK_CTE: '18',
    FALLBACK_DATABASE: '20',
    FALLBACK_TABLE: '30',
    GRAMMAR_FUNCTION: '35',
    FALLBACK_COLUMN: '40',
    GRAMMAR_KEYWORD: '45',
    FALLBACK_FUNCTION: '50',
    PARAMETER: '55',
    DATA_TYPE: '60',
    FALLBACK_KEYWORD: '70',
} as const;

export function buildPrefixRank(candidate: string, normalizedWord: string): string {
    const normalizedCandidate = candidate.toLowerCase();
    if (!normalizedWord) return '2';
    if (normalizedCandidate === normalizedWord) return '0';
    if (normalizedCandidate.startsWith(normalizedWord)) return '1';
    if (normalizedCandidate.includes(normalizedWord)) return '2';
    return '3';
}

export interface CompletionCollector {
    suggestions: Monaco.languages.CompletionItem[];
    push: (
        item: Monaco.languages.CompletionItem,
        categoryRank: string,
        dedupeKey?: string,
    ) => void;
}

export function createCompletionCollector(normalizedWord: string): CompletionCollector {
    const suggestions: Monaco.languages.CompletionItem[] = [];
    const suggestionKeys = new Set<string>();

    const push = (
        item: Monaco.languages.CompletionItem,
        categoryRank: string,
        dedupeKey?: string,
    ) => {
        const labelText = typeof item.label === 'string' ? item.label : item.label.label;
        const key = dedupeKey ?? `${item.kind}:${labelText.toLowerCase()}:${item.detail ?? ''}`;
        if (suggestionKeys.has(key)) return;

        suggestionKeys.add(key);
        suggestions.push({
            ...item,
            sortText: `${categoryRank}${buildPrefixRank(labelText, normalizedWord)}-${labelText.toLowerCase()}`,
        });
    };

    return { suggestions, push };
}
