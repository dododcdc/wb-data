import { useVirtualizer } from '@tanstack/react-virtual';
import { useRef, useState, type UIEventHandler } from 'react';

interface UseSearchAutocompleteStateOptions {
    itemCount: number;
    virtualItemSize?: number;
    loading?: boolean;
    loadingMore?: boolean;
    hasMore?: boolean;
    onLoadMore?: () => void;
}

/**
 * 统一自动补全输入与虚拟滚动下拉框的输入法合成态、开关状态及触底加载逻辑。
 */
export function useSearchAutocompleteState({
    itemCount,
    virtualItemSize = 36,
    loading,
    loadingMore,
    hasMore,
    onLoadMore,
}: UseSearchAutocompleteStateOptions) {
    const isComposingRef = useRef(false);
    const [inputValue, setInputValue] = useState('');
    const [open, setOpen] = useState(false);
    const [scrollElement, setScrollElement] = useState<HTMLDivElement | null>(null);

    const handleScroll: UIEventHandler<HTMLDivElement> = (event) => {
        if (!onLoadMore || !hasMore || loading || loadingMore) return;
        const target = event.currentTarget;
        if (target.scrollTop + target.clientHeight >= target.scrollHeight - 24) {
            onLoadMore();
        }
    };

    const virtualizer = useVirtualizer({
        count: itemCount,
        getScrollElement: () => scrollElement,
        estimateSize: () => virtualItemSize,
        overscan: 6,
    });

    return {
        isComposingRef,
        inputValue,
        setInputValue,
        open,
        setOpen,
        setScrollElement,
        handleScroll,
        virtualizer,
    };
}
