import { readFileSync } from 'node:fs';
import { describe, expect, it } from 'vitest';

type OpenUrlPermission = { identifier: string; allow?: Array<{ url: string }> };

const capabilities = JSON.parse(readFileSync(new URL('../src-tauri/capabilities/default.json', import.meta.url), 'utf8')) as {
  permissions: Array<string | OpenUrlPermission>;
};

describe('Tauri external link permissions', () => {
  it('allows exact official and onboarding link destinations, without wildcard network access', () => {
    const permission = capabilities.permissions.find((entry): entry is OpenUrlPermission =>
      typeof entry !== 'string' && entry.identifier === 'opener:allow-open-url');
    expect(permission).toBeDefined();

    const allowed = permission?.allow?.map(({ url }) => url) ?? [];
    // The opener scope uses glob patterns, where bare '?' means any single
    // character. `[?]` is the literal '?' in the Ely.by skins query string.
    for (const url of ['https://ely.by/', 'https://ely.by/skins[?]lang=ru', 'https://example.com/']) {
      expect(allowed).toContain(url);
    }
    expect(allowed.every(url => url.startsWith('https://'))).toBe(true);
    expect(allowed.every(url => !url.includes('*'))).toBe(true);
  });
});
