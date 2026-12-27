import { describe, expect, it } from 'vitest';
import css from '../styles.css?raw';

describe('AdminLayout', () => {
  // Auto side margins stop a grid item from stretching to its column, so a wide table pushed the page past a phone's edge.
  it('mainFillsItsColumnSoWideTablesScrollInside', () => {
    document.head.innerHTML = '<style></style>';
    document.querySelector('style')!.textContent = css;
    document.body.innerHTML = '<div class="admin"><nav class="admin-nav"></nav><main class="admin-main"></main></div>';
    const s = getComputedStyle(document.querySelector('main')!);
    expect([s.marginLeft, s.marginRight]).toEqual(['0px', '0px']);
  });
});
