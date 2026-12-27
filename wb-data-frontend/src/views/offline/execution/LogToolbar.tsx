// wb-data-frontend/src/views/offline/execution/LogToolbar.tsx
import { useState, useCallback, useEffect } from 'react';
import { ArrowDownToLine, X, ChevronUp, ChevronDown } from 'lucide-react';
import { Tooltip, TooltipContent, TooltipProvider, TooltipTrigger } from '../../../components/ui/tooltip';

interface LogToolbarProps {
    levelCounts: { ERROR: number; WARN: number; INFO: number };
    activeLevels: Set<string>;
    onToggleLevel: (level: string) => void;
    onSearch: (query: string) => void;
    searchQuery?: string;
    onScrollToBottom: () => void;
    isAtBottom: boolean;
    matchCount: number;
    currentMatchIndex: number;
    onNextMatch: () => void;
    onPrevMatch: () => void;
}

const LEVELS = [
    { key: 'ERROR', label: 'ERROR', cls: 'border-[var(--color-error)] text-[var(--color-error)]' },
    { key: 'WARN', label: 'WARN', cls: 'border-[#b45309] text-[#b45309]' },
    { key: 'INFO', label: 'INFO', cls: 'border-[var(--color-border)] text-[var(--color-text-muted)]' },
] as const;

const SEARCH_BTN_CLASS =
    'grid h-full w-6 place-items-center border-none bg-transparent text-[var(--color-text-muted)] enabled:cursor-pointer disabled:cursor-default disabled:opacity-30';

export default function LogToolbar({
    levelCounts,
    activeLevels,
    onToggleLevel,
    onSearch,
    searchQuery,
    onScrollToBottom,
    isAtBottom,
    matchCount,
    currentMatchIndex,
    onNextMatch,
    onPrevMatch,
}: LogToolbarProps) {
    const [searchValue, setSearchValue] = useState('');

    useEffect(() => {
        if (searchQuery !== undefined && searchQuery === '') {
            setSearchValue('');
        }
    }, [searchQuery]);

    const handleSearchKeyDown = useCallback(
        (e: React.KeyboardEvent<HTMLInputElement>) => {
            if (e.key === 'Enter') {
                if (e.shiftKey) {
                    onPrevMatch();
                } else {
                    if (searchValue.trim()) {
                        onSearch(searchValue.trim());
                    }
                }
            }
        },
        [searchValue, onSearch, onPrevMatch],
    );

    const handleClearSearch = useCallback(() => {
        setSearchValue('');
        onSearch('');
    }, [onSearch]);

    const anyFilterActive = activeLevels.size > 0;
    const hasMatches = matchCount > 0;

    return (
        <TooltipProvider delayDuration={150}>
            <div className="flex h-8 shrink-0 items-center justify-between gap-3 border-b border-[var(--color-border-subtle)] bg-white/64 px-3">
            <div className="flex gap-1">
                {LEVELS.map(({ key, label, cls }) => {
                    const dimmed = anyFilterActive && !activeLevels.has(key);
                    return (
                        <button
                            key={key}
                            type="button"
                            className={`cursor-pointer rounded-[10px] border bg-transparent px-2 py-[1px] font-mono text-[0.68rem] transition-[background,opacity] duration-150 ${cls}${dimmed ? ' opacity-30' : ''}`}
                            onClick={() => onToggleLevel(key)}
                        >
                            {label} {levelCounts[key] ?? 0}
                        </button>
                    );
                })}
            </div>

            <div className="flex items-center gap-1.5">
                <div className="flex h-6 items-center overflow-hidden rounded-[6px] border border-[var(--color-border)] bg-white">
                    <input
                        type="text"
                        className="h-full w-[140px] border-none bg-transparent px-2 text-[0.72rem] outline-none"
                        placeholder="搜索日志..."
                        value={searchValue}
                        onChange={(e) => setSearchValue(e.target.value)}
                        onKeyDown={handleSearchKeyDown}
                    />
                    {searchValue && (
                        <button type="button" className={SEARCH_BTN_CLASS} onClick={handleClearSearch}>
                            <X size={12} />
                        </button>
                    )}
                    {hasMatches && (
                        <span className="whitespace-nowrap px-0.5 font-mono text-[0.65rem] text-[var(--color-text-muted)]">
                            {currentMatchIndex + 1}/{matchCount}
                        </span>
                    )}
                    <Tooltip>
                        <TooltipTrigger asChild>
                            <span className="inline-flex h-full">
                                <button
                                    type="button"
                                    className={SEARCH_BTN_CLASS}
                                    disabled={!hasMatches}
                                    onClick={onPrevMatch}
                                    aria-label="上一个匹配"
                                >
                                    <ChevronUp size={12} />
                                </button>
                            </span>
                        </TooltipTrigger>
                        <TooltipContent className="tooltip-content z-[2400]" side="bottom">
                            上一个匹配 <kbd>Shift+Enter</kbd>
                        </TooltipContent>
                    </Tooltip>
                    <Tooltip>
                        <TooltipTrigger asChild>
                            <span className="inline-flex h-full">
                                <button
                                    type="button"
                                    className={SEARCH_BTN_CLASS}
                                    disabled={!hasMatches}
                                    onClick={onNextMatch}
                                    aria-label="下一个匹配"
                                >
                                    <ChevronDown size={12} />
                                </button>
                            </span>
                        </TooltipTrigger>
                        <TooltipContent className="tooltip-content z-[2400]" side="bottom">
                            下一个匹配 <kbd>Enter</kbd>
                        </TooltipContent>
                    </Tooltip>
                </div>
                {!isAtBottom && (
                    <button
                        type="button"
                        className="grid size-6 cursor-pointer place-items-center rounded-[6px] border border-[var(--color-border)] bg-white text-[var(--color-text-muted)]"
                        onClick={onScrollToBottom}
                    >
                        <ArrowDownToLine size={12} />
                    </button>
                )}
            </div>
        </div>
        </TooltipProvider>
    );
}
