/**
 * Deterministic valid Spanish NIF (DNI format: 8 digits + mod-23 check letter).
 * Generates distinct valid NIFs per showcase and runId so trial eligibility never collides.
 */
const DNI_LETTERS = 'TRWAGMYFPDXBNJZSQVHLCKE';

function hashString(input: string): number {
  let h = 2166136261;
  for (let i = 0; i < input.length; i++) {
    h ^= input.charCodeAt(i);
    h = Math.imul(h, 16777619);
  }
  return Math.abs(h >>> 0);
}

export function generateValidSpanishNif(seed: string): string {
  // 8-digit number in [10000000, 99999999]
  const num = 10_000_000 + (hashString(seed) % 89_999_999);
  const letter = DNI_LETTERS[num % 23];
  return `${num}${letter}`;
}
