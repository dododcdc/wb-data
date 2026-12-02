/**
 * Query 页面键盘快捷键 hook
 * 统一的键盘事件处理
 */

import { useEffect } from 'react';

export interface UseKeyboardShortcutsOptions {
  /** 切换侧边栏 */
  onToggleSidebar?: () => void;
  /** 切换结果面板 */
  onToggleResultPanel?: () => void;
}

export function useKeyboardShortcuts(options: UseKeyboardShortcutsOptions) {
  const { onToggleSidebar, onToggleResultPanel } = options;

  useEffect(() => {
    const handleKeyDown = (e: KeyboardEvent) => {
      // Cmd/Ctrl + B: toggle sidebar (avoid intercepting Shift/Alt combos like DevTools or Bookmarks)
      if ((e.metaKey || e.ctrlKey) && !e.shiftKey && !e.altKey && e.key.toLowerCase() === 'b') {
        e.preventDefault();
        onToggleSidebar?.();
        return;
      }

      // Cmd/Ctrl + J: toggle result panel (avoid hijacking Cmd+Opt+J / Ctrl+Shift+J DevTools Console)
      if ((e.metaKey || e.ctrlKey) && !e.shiftKey && !e.altKey && e.key.toLowerCase() === 'j') {
        e.preventDefault();
        onToggleResultPanel?.();
        return;
      }
    };

    document.addEventListener('keydown', handleKeyDown);
    return () => document.removeEventListener('keydown', handleKeyDown);
  }, [onToggleSidebar, onToggleResultPanel]);
}
