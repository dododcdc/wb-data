import * as React from "react"
import {
    Combobox,
    ComboboxInput,
    ComboboxTrigger,
    ComboboxContent,
    ComboboxItem,
    ComboboxEmpty,
} from './combobox';
import { Search, ChevronDown, Loader2 } from 'lucide-react';
import { useEffect, useState } from 'react';
import { cn } from '@/lib/utils';
import { useSearchAutocompleteState } from './useSearchAutocompleteState';

export interface SearchAutocompleteOption {
    label: string;
    value: string;
    secondaryLabel?: string;
    icon?: React.ReactNode;
    badge?: React.ReactNode;
    raw?: unknown;
}

export interface SearchAutocompleteProps<T extends SearchAutocompleteOption> {
    options: T[];
    value?: string;
    selectedOption?: T | null;
    placeholder?: string;
    disabled?: boolean;
    loading?: boolean;
    loadingMore?: boolean;
    hasMore?: boolean;
    emptyText?: string;
    loadingText?: string;
    loadingMoreText?: string;
    loadMoreText?: string;
    virtualize?: boolean;
    virtualItemSize?: number;
    theme?: 'light' | 'dark';
    className?: string;
    triggerClassName?: string;
    contentClassName?: string;
    size?: 'default' | 'compact';
    menuContainer?: HTMLElement | null;
    ariaLabel?: string;
    clearInputOnOpen?: boolean;
    disableClientFilter?: boolean;
    onChange?: (value: string, option: T | null) => void;
    onInputChange?: (value: string) => void;
    onLoadMore?: () => void;
    onOpenChange?: (open: boolean) => void;
    renderItem?: (option: T) => React.ReactNode;
    renderLeadingIcon?: (option: T | null, state: { open: boolean }) => React.ReactNode;
    hideChevron?: boolean;
}

export function SearchAutocomplete<T extends SearchAutocompleteOption>(props: SearchAutocompleteProps<T>) {
    const {
        options,
        value: propValue,
        selectedOption,
        placeholder = '搜索...',
        disabled,
        loading,
        loadingMore,
        hasMore,
        emptyText = '未找到匹配项',
        loadingText = '加载中...',
        loadingMoreText = '加载更多...',
        loadMoreText = '继续滚动加载更多',
        virtualize = false,
        virtualItemSize = 36,
        theme = 'light',
        className,
        triggerClassName,
        contentClassName,
        size = 'default',
        ariaLabel,
        clearInputOnOpen = false,
        onChange,
        onInputChange,
        onLoadMore,
        onOpenChange,
        renderItem,
        renderLeadingIcon,
        hideChevron,
        menuContainer,
        disableClientFilter,
    } = props;

    const [filterValue, setFilterValue] = useState('');

    const activeOption = selectedOption
        ?? options.find((option) => option.value === propValue)
        ?? null;
    const normalizedFilter = filterValue.trim().toLocaleLowerCase();
    const displayedOptions = disableClientFilter || !normalizedFilter
        ? options
        : options.filter((option) => option.label.toLocaleLowerCase().includes(normalizedFilter));

    const {
        isComposingRef,
        inputValue,
        setInputValue,
        open,
        setOpen,
        setScrollElement,
        handleScroll,
        virtualizer,
    } = useSearchAutocompleteState({
        itemCount: displayedOptions.length,
        virtualItemSize,
        loading,
        loadingMore,
        hasMore,
        onLoadMore,
    });

    // Keep the selected label visible whenever the menu is closed.
    useEffect(() => {
        if (!open) {
            const currentLabel = selectedOption?.label || options.find(o => o.value === propValue)?.label || '';
            setInputValue(currentLabel);
        }
    }, [open, options, propValue, selectedOption, setInputValue]);

    const handleValueChange = (option: T | null) => {
        if (!option) {
            onChange?.('', null);
            return;
        }
        setFilterValue('');
        setInputValue(option.label);
        onChange?.(option.value, option);
    };

    const handleInputChangeInternal = (nextValue: string, details?: { reason?: string }) => {
        if (isComposingRef.current) return;

        // Only trigger search when the user is actually typing
        if (details?.reason === 'input-change' || details?.reason === 'input-clear' || !details?.reason) {
            setFilterValue(nextValue);
            setInputValue(nextValue);
            onInputChange?.(nextValue);
        } else if (details?.reason === 'option-select') {
            // When an option is selected, the combobox will update the input value automatically
            setInputValue(nextValue);
        }
    };

    const handleOpenChangeInternal = (nextOpen: boolean) => {
        if (clearInputOnOpen) {
            setFilterValue('');
            if (nextOpen) setInputValue('');
        }
        setOpen(nextOpen);
        onOpenChange?.(nextOpen);
    };

    const leadingIcon = renderLeadingIcon?.(activeOption, { open }) ?? null;

    return (
        <Combobox<T>
            items={options}
            filteredItems={displayedOptions}
            value={activeOption}
            onValueChange={handleValueChange}
            onInputValueChange={handleInputChangeInternal}
            inputValue={inputValue}
            open={open}
            onOpenChange={handleOpenChangeInternal}
            disabled={disabled}
            itemToStringLabel={(option) => option.label}
            itemToStringValue={(option) => option.value}
            isItemEqualToValue={(option, selected) => option.value === selected.value}
        >
            <div className={cn(
                "relative flex items-center !bg-transparent border border-input rounded-md overflow-hidden focus-within:ring-1 focus-within:ring-ring transition-shadow",
                size === 'compact' ? "h-7" : "!h-[38px]",
                theme === 'dark' && "dark",
                className
            )}>
                {leadingIcon ? (
                    <span
                        className={cn(
                            "absolute top-1/2 -translate-y-1/2 inline-flex items-center justify-center pointer-events-none",
                            size === 'compact' ? "left-1.5" : "left-2"
                        )}
                    >
                        {leadingIcon}
                    </span>
                ) : (
                    <Search
                        className={cn(
                            "absolute top-1/2 -translate-y-1/2 text-muted-foreground pointer-events-none",
                            size === 'compact' ? "left-2" : "left-2.5"
                        )}
                        size={size === 'compact' ? 13 : 14}
                    />
                )}
                <ComboboxInput 
                    placeholder={placeholder}
                    aria-label={ariaLabel}
                    className={cn(
                        "!h-full w-full !m-0 !bg-transparent !border-0 focus-visible:ring-0 !shadow-none outline-none",
                        size === 'compact'
                            ? (leadingIcon ? "!pl-[30px] !pr-7 !py-0 text-xs" : "!pl-7 !pr-7 !py-0 text-xs")
                            : "!pl-9 !pr-8 text-sm",
                        triggerClassName
                    )}
                    onChange={(event) => {
                        if (isComposingRef.current) return;
                        const nextValue = event.currentTarget.value;
                        setFilterValue(nextValue);
                        setInputValue(nextValue);
                        onInputChange?.(nextValue);
                    }}
                    onCompositionStart={() => { isComposingRef.current = true }}
                    onCompositionEnd={(e) => {
                        isComposingRef.current = false;
                        const val = e.currentTarget.value;
                        setInputValue(val);
                        onInputChange?.(val);
                    }}
                />
                {!hideChevron && (
                    <ComboboxTrigger
                        className={cn(
                            "absolute right-0 top-0 bottom-0 border-l border-transparent flex items-center justify-center hover:bg-muted/50 transition-colors",
                            size === 'compact' ? "w-7" : "w-8"
                        )}
                        onClick={() => {
                            if (!open) setFilterValue('');
                        }}
                    >
                        <ChevronDown size={size === 'compact' ? 13 : 14} className="text-muted-foreground" />
                    </ComboboxTrigger>
                )}
            </div>
            
            <ComboboxContent
                sideOffset={4}
                align="start"
                className={cn("w-[var(--anchor-width)] max-h-[300px]", contentClassName)}
                onScroll={handleScroll}
                ref={setScrollElement}
                container={menuContainer}
            >
                {loading ? (
                    <div className="p-4 text-sm text-muted-foreground text-center flex items-center justify-center gap-2">
                        <Loader2 className="animate-spin size-4" />
                        <span>{loadingText}</span>
                    </div>
                ) : displayedOptions.length === 0 ? (
                    <ComboboxEmpty>{emptyText}</ComboboxEmpty>
                ) : (
                    <div className="p-1">
                        {virtualize ? (
                            <div className="relative w-full" style={{ height: virtualizer.getTotalSize() }}>
                                {virtualizer.getVirtualItems().map((virtualRow) => {
                                    const item = displayedOptions[virtualRow.index];
                                    return (
                                        <div
                                            key={item.value}
                                            className="absolute left-0 top-0 w-full"
                                            style={{ transform: `translateY(${virtualRow.start}px)` }}
                                        >
                                            <ComboboxItem value={item}>
                                                {renderItem ? renderItem(item) : (
                                                    <div className="flex items-center gap-2 overflow-hidden">
                                                        {item.icon}
                                                        {item.badge}
                                                        <span className="truncate">{item.label}</span>
                                                        {item.secondaryLabel && (
                                                            <span className="text-muted-foreground text-xs truncate">
                                                                {item.secondaryLabel}
                                                            </span>
                                                        )}
                                                    </div>
                                                )}
                                            </ComboboxItem>
                                        </div>
                                    );
                                })}
                            </div>
                        ) : (
                            displayedOptions.map((item) => (
                                <ComboboxItem key={item.value} value={item}>
                                    {renderItem ? renderItem(item) : (
                                        <div className="flex items-center gap-2 overflow-hidden">
                                            {item.icon}
                                            {item.badge}
                                            <span className="truncate">{item.label}</span>
                                            {item.secondaryLabel && (
                                                <span className="text-muted-foreground text-xs truncate">
                                                    {item.secondaryLabel}
                                                </span>
                                            )}
                                        </div>
                                    )}
                                </ComboboxItem>
                            ))
                        )}
                        {loadingMore && (
                            <div className="flex items-center justify-center gap-2 px-3 py-2 text-xs text-muted-foreground border-t border-border/50 mt-1">
                                <Loader2 className="animate-spin" size={12} />
                                <span>{loadingMoreText}</span>
                            </div>
                        )}
                        {!loadingMore && hasMore && (
                            <div className="px-3 py-2 text-xs text-muted-foreground text-center opacity-70">
                                {loadMoreText}
                            </div>
                        )}
                    </div>
                )}
            </ComboboxContent>
        </Combobox>
    );
}
