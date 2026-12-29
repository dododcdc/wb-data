import { beforeEach, describe, expect, it, vi } from 'vitest';

const mockConfig = vi.fn();
const mockInit = vi.fn(() => Promise.resolve(mockLocalMonaco));
const mockEditorComponent = () => null;
const mockLocalMonaco = { editor: {}, languages: {} };
const mockGetLocalMonaco = vi.fn(() => mockLocalMonaco);

vi.mock('@monaco-editor/react', () => ({
    default: mockEditorComponent,
    loader: {
        config: mockConfig,
        init: mockInit,
    },
}));

vi.mock('./monacoLocalRuntime', () => ({
    getLocalMonaco: mockGetLocalMonaco,
}));

describe('sqlEditorModule local Monaco binding', () => {
    beforeEach(() => {
        vi.resetModules();
        mockConfig.mockClear();
        mockInit.mockClear();
        mockGetLocalMonaco.mockClear();
    });

    it('binds locally bundled Monaco instance into loader before returning the editor', async () => {
        const { loadSqlEditorModule } = await import('./sqlEditorModule');
        const mod = await loadSqlEditorModule();

        expect(mod.default).toBe(mockEditorComponent);
        expect(mockGetLocalMonaco).toHaveBeenCalledTimes(1);
        expect(mockConfig).toHaveBeenCalledTimes(1);
        expect(mockConfig).toHaveBeenCalledWith({ monaco: mockLocalMonaco });
    });

    it('configures local Monaco before loader.init() during preload', async () => {
        const callOrder: string[] = [];
        mockConfig.mockImplementation(() => callOrder.push('config'));
        mockInit.mockImplementation(() => {
            callOrder.push('init');
            return Promise.resolve(mockLocalMonaco);
        });

        const { preloadSqlEditorModule } = await import('./sqlEditorModule');
        await preloadSqlEditorModule();

        expect(callOrder).toEqual(['config', 'init']);
    });
});
