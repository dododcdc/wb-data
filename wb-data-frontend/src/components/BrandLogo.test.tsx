import { cleanup, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it } from 'vitest';

import { BrandLogo } from './BrandLogo';

describe('BrandLogo', () => {
    afterEach(() => {
        cleanup();
    });

    it('renders lockup with stamp mark and WB Data wordmark by default', () => {
        const { container } = render(<BrandLogo />);

        const svg = container.querySelector('svg.brand-mark');
        expect(svg).toBeTruthy();
        expect(svg?.getAttribute('aria-hidden')).toBe('true');
        expect(svg?.getAttribute('width')).toBe('26');
        expect(svg?.getAttribute('height')).toBe('26');

        expect(screen.getByText('WB')).toBeTruthy();
        expect(screen.getByText('Data')).toBeTruthy();
    });

    it('renders mark-only variant without wordmark text', () => {
        const { container } = render(<BrandLogo variant="mark" />);

        expect(container.querySelector('svg.brand-mark')).toBeTruthy();
        expect(screen.queryByText('WB')).toBeNull();
        expect(screen.queryByText('Data')).toBeNull();
    });

    it.each([
        ['sm', '22'],
        ['md', '26'],
        ['lg', '34'],
    ] as const)('applies expected dimensions for size %s', (size, expectedDimension) => {
        const { container } = render(<BrandLogo size={size} />);

        const svg = container.querySelector('svg.brand-mark');
        expect(svg?.getAttribute('width')).toBe(expectedDimension);
        expect(svg?.getAttribute('height')).toBe(expectedDimension);
    });
});
