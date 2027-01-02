import { defineConfig, type Plugin } from 'vitest/config'
import react from '@vitejs/plugin-react'
import tailwindcss from '@tailwindcss/vite'
import path from 'path'

const SLIM_SHIKI_LANGS_ID = '\0wb-shiki-langs-slim'
const SLIM_HIGHLIGHTS_THEMES_ID = '\0wb-pierre-highlights-themes-slim'
const SLIM_SHIKI_THEMES_ID = '\0wb-pierre-shiki-themes-slim'

/**
 * Prunes @pierre/diffs' transitive full Shiki language catalog (230+ grammars),
 * unused 60+ Shiki TextMate themes, and unused Zed/WASM theme catalog down to
 * the languages and Pierre themes WB-Data actually renders.
 */
function slimPierreHighlighterPlugin(): Plugin {
  return {
    name: 'wb-slim-pierre-highlighter',
    enforce: 'pre',
    resolveId(source, importer) {
      if (source === 'shiki/langs') return SLIM_SHIKI_LANGS_ID
      if (source === '@pierre/highlights/themes/loader') return SLIM_HIGHLIGHTS_THEMES_ID
      if (source === './collections/shiki.js' && importer?.includes('@pierre/theming')) {
        return SLIM_SHIKI_THEMES_ID
      }
      return null
    },
    load(id) {
      if (id === SLIM_HIGHLIGHTS_THEMES_ID) {
        return 'export const themes = {};'
      }
      if (id === SLIM_SHIKI_THEMES_ID) {
        return "import { createThemeCollection } from '@pierre/theming'; export const shikiThemes = createThemeCollection({ themes: [] });"
      }
      if (id === SLIM_SHIKI_LANGS_ID) {
        return `
export const bundledLanguagesInfo = [
  { id: 'sql', name: 'SQL', import: () => import('@shikijs/langs/sql') },
  { id: 'plsql', name: 'PL/SQL', import: () => import('@shikijs/langs/plsql') },
  { id: 'shellscript', name: 'Shell', aliases: ['bash', 'sh', 'shell', 'zsh'], import: () => import('@shikijs/langs/shellscript') },
  { id: 'json', name: 'JSON', import: () => import('@shikijs/langs/json') },
  { id: 'jsonc', name: 'JSON with Comments', import: () => import('@shikijs/langs/jsonc') },
  { id: 'yaml', name: 'YAML', aliases: ['yml'], import: () => import('@shikijs/langs/yaml') },
  { id: 'python', name: 'Python', aliases: ['py'], import: () => import('@shikijs/langs/python') },
  { id: 'xml', name: 'XML', import: () => import('@shikijs/langs/xml') },
  { id: 'ini', name: 'INI', aliases: ['properties'], import: () => import('@shikijs/langs/ini') },
  { id: 'diff', name: 'Diff', import: () => import('@shikijs/langs/diff') },
];
export const bundledLanguagesBase = Object.fromEntries(bundledLanguagesInfo.map((i) => [i.id, i.import]));
export const bundledLanguagesAlias = Object.fromEntries(
  bundledLanguagesInfo.flatMap((i) => i.aliases?.map((a) => [a, i.import]) || []),
);
export const bundledLanguages = { ...bundledLanguagesBase, ...bundledLanguagesAlias };
`
      }
      return null
    },
  }
}

const devAllowedHosts = process.env.VITE_DEV_ALLOWED_HOSTS
  ?.split(',')
  .map((host) => host.trim())
  .filter(Boolean)

// https://vite.dev/config/
export default defineConfig({
  plugins: [slimPierreHighlighterPlugin(), react(), tailwindcss()],
  worker: {
    format: 'es',
  },
  test: {
    environment: 'jsdom',
    setupFiles: ['./src/test-setup.ts'],
  },
  server: {
    host: true,
    ...(devAllowedHosts?.length ? { allowedHosts: devAllowedHosts } : {}),
    proxy: {
      '/api': {
        target: 'http://localhost:8080',
        changeOrigin: true,
      },
    },
  },
  resolve: {
    alias: {
      '@': path.resolve(__dirname, './src'),
    },
  },
})
