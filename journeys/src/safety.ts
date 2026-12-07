import type { Page } from '@playwright/test';
import type { TargetName } from './config.js';

/**
 * HARD SAFETY GUARDS (J81) — NO OVERRIDE FLAG.
 *
 * After go-live, running demo sales or VERI*FACTU steps against production would
 * emit real fiscal records to AEAT under a real NIF and create real Stripe charges.
 *
 * Before ANY non-local step that creates a ticket, sends a VERI*FACTU record, or pays,
 * call `assertRehearsalSafe(page, target)`. It checks the server's J79 rehearsal signals:
 *   1. `.fb-rehearsal-banner` containing "MODO PRUEBAS" / "TEST MODE" / "MODO DE TESTES"
 *   2. `.workspace-environment--rehearsal` containing "Modo pruebas" / "Test mode" / "Modo de testes"
 *   3. `.rehearsal-mark` containing "SIN VALIDEZ FISCAL" / "NO FISCAL VALIDITY" / "SEM VALIDADE FISCAL"
 *
 * If NONE of these J79 rehearsal signals is visible on the page, this function THROWS
 * immediately and stops the suite. There is intentionally NO env var or CLI flag to bypass it.
 */

export class RehearsalSafetyError extends Error {
  constructor(message: string) {
    super(message);
    this.name = 'RehearsalSafetyError';
  }
}

export class StripeLiveModeError extends Error {
  constructor(message: string) {
    super(message);
    this.name = 'StripeLiveModeError';
  }
}

const REHEARSAL_BANNER_TEXT = /MODO PRUEBAS|TEST MODE|MODO DE TESTES/i;
const REHEARSAL_PILL_TEXT = /Modo pruebas|Test mode|Modo de testes/i;
const REHEARSAL_MARK_TEXT = /SIN VALIDEZ FISCAL|NO FISCAL VALIDITY|SEM VALIDADE FISCAL/i;

export function isLocalUrl(url: string): boolean {
  try {
    const parsed = new URL(url);
    const host = parsed.hostname.toLowerCase();
    return (
      host === 'localhost' ||
      host === '127.0.0.1' ||
      host === '::1' ||
      host.endsWith('.localhost')
    );
  } catch {
    return false;
  }
}

export async function detectRehearsalSignal(page: Page): Promise<{ found: boolean; signal?: string }> {
  const banner = page.locator('.fb-rehearsal-banner').first();
  if ((await banner.count()) > 0 && (await banner.isVisible().catch(() => false))) {
    const text = (await banner.innerText().catch(() => '')).trim();
    if (REHEARSAL_BANNER_TEXT.test(text)) {
      return { found: true, signal: `.fb-rehearsal-banner (${text})` };
    }
  }

  const pill = page.locator('.workspace-environment--rehearsal').first();
  if ((await pill.count()) > 0 && (await pill.isVisible().catch(() => false))) {
    const text = (await pill.innerText().catch(() => '')).trim();
    if (REHEARSAL_PILL_TEXT.test(text)) {
      return { found: true, signal: `.workspace-environment--rehearsal (${text})` };
    }
  }

  const mark = page.locator('.rehearsal-mark').first();
  if ((await mark.count()) > 0 && (await mark.isVisible().catch(() => false))) {
    const text = (await mark.innerText().catch(() => '')).trim();
    if (REHEARSAL_MARK_TEXT.test(text)) {
      return { found: true, signal: `.rehearsal-mark (${text})` };
    }
  }

  return { found: false };
}

/**
 * Verifies that a non-local target is running in J79 rehearsal mode.
 * On `target === 'local'` AND a localhost URL, passes immediately.
 * On any non-local target (or any non-localhost URL, even if target was misconfigured),
 * requires a visible J79 rehearsal signal on the current page.
 */
export async function assertRehearsalSafe(
  page: Page,
  target: TargetName,
  actionDescription = 'fiscal/payment operation',
): Promise<void> {
  const currentUrl = page.url();
  if (target === 'local' && isLocalUrl(currentUrl)) {
    return;
  }

  const result = await detectRehearsalSignal(page);
  if (!result.found) {
    throw new RehearsalSafetyError(
      `SAFETY STOP: Refusing to run "${actionDescription}" on non-local target (${currentUrl || target}). ` +
        `The server's J79 rehearsal mode signal (.fb-rehearsal-banner "MODO PRUEBAS", ` +
        `.workspace-environment--rehearsal, or .rehearsal-mark "SIN VALIDEZ FISCAL") was NOT found on the page. ` +
        `This server may be in LIVE production mode. Stopping immediately — there is no override flag.`,
    );
  }
}

/**
 * Verifies that a Stripe Checkout page is in TEST MODE before entering any card details.
 * Refuses to continue if the page looks like live Stripe Checkout (no TEST MODE badge,
 * or live publishable key detected).
 */
export async function assertStripeTestMode(page: Page): Promise<void> {
  const currentUrl = page.url();
  const isStripeHost = /checkout\.stripe\.com|billing\.stripe\.com/i.test(currentUrl);
  const bodyText = await page.locator('body').innerText().catch(() => '');
  const html = await page.content().catch(() => '');

  // Live publishable key anywhere in page source is an immediate hard stop.
  if (/\bpk_live_[A-Za-z0-9]+/.test(html)) {
    throw new StripeLiveModeError(
      `SAFETY STOP: Live Stripe publishable key (pk_live_*) detected on ${currentUrl}. Refusing to continue.`,
    );
  }

  // Stripe Checkout / Billing Portal renders a "TEST MODE" / "MODO DE PRUEBA" badge in test mode.
  const hasTestBadge =
    /\bTEST MODE\b|\bMODO DE PRUEBA\b|\bMODO PRUEBAS\b|\bTEST\b/i.test(bodyText) ||
    /\/c\/pay\/cs_test_/i.test(currentUrl) ||
    /pk_test_/i.test(html);

  if (isStripeHost && !hasTestBadge) {
    throw new StripeLiveModeError(
      `SAFETY STOP: Stripe page (${currentUrl}) does not display a TEST MODE indicator or cs_test_/pk_test_ marker. ` +
        `Refusing to enter payment details on a potentially LIVE Stripe page.`,
    );
  }
}
