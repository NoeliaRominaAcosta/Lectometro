import { describe, it, expect } from 'vitest';
import { computeFileSha256 } from '../utils/fileHash';

describe('computeFileSha256', () => {
  it('calcula el SHA-256 correcto para contenido vacío', async () => {
    const emptyFile = new File([], 'empty.csv', { type: 'text/csv' });
    const hash = await computeFileSha256(emptyFile);
    expect(hash).toBe(
      'e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855'
    );
  });

  it('calcula el SHA-256 correcto para "hello"', async () => {
    const file = new File(['hello'], 'hello.csv', { type: 'text/csv' });
    const hash = await computeFileSha256(file);
    expect(hash).toBe(
      '2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824'
    );
  });
});
