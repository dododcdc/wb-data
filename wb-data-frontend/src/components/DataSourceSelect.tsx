import { DataSourceTypeBadge } from '@/components/DataSourceTypeIcon';
import { SearchAutocomplete, type SearchAutocompleteOption } from '@/components/ui/search-autocomplete';

export interface DataSourceOption extends SearchAutocompleteOption {
    type?: string;
}

type DataSourceSelectProps = {
    options: DataSourceOption[];
    placeholder?: string;
    disabled?: boolean;
    ariaLabel?: string;
    menuContainer?: HTMLElement | null;
    disableClientFilter?: boolean;
    onChange?: (value: string, option: DataSourceOption | null) => void;
    onInputChange?: (value: string) => void;
    loading?: boolean;
    loadingMore?: boolean;
    emptyText?: string;
    value?: string;
    selectedOption?: DataSourceOption | null;
    hasMore?: boolean;
    onLoadMore?: () => void;
    onOpenChange?: (open: boolean) => void;
    virtualize?: boolean;
    virtualItemSize?: number;
    theme?: 'light' | 'dark';
    size?: 'default' | 'compact';
    className?: string;
    triggerClassName?: string;
    contentClassName?: string;
};

export function DataSourceSelect(props: DataSourceSelectProps) {
    const triggerBadgeSize = props.size === 'compact' ? 'xs' : 'sm';

    return (
        <SearchAutocomplete<DataSourceOption>
            {...props}
            menuContainer={props.menuContainer}
            renderLeadingIcon={(option, { open }) => (
                !open && option?.type
                    ? <DataSourceTypeBadge type={option.type} size={triggerBadgeSize} decorative />
                    : null
            )}
            renderItem={(item) => (
                <div className="flex items-center gap-2 overflow-hidden">
                    {item.type && (
                        <DataSourceTypeBadge type={item.type} size="sm" />
                    )}
                    <span className="truncate">{item.label}</span>
                </div>
            )}
        />
    );
}
