import { expect, test } from '@playwright/test';
import {
  RehearsalSafetyError,
  StripeLiveModeError,
  assertRehearsalSafe,
  assertStripeTestMode,
  isLocalUrl,
} from '../src/safety.js';

test.describe('Hard safety guards (J81 — non-local rehearsal & Stripe test mode)', () => {
  test('isLocalUrl identifies localhost and *.localhost only', () => {
    expect(isLocalUrl('http://fastbite.localhost:8588/owner/console')).toBe(true);
    expect(isLocalUrl('http://sandbox.fastbite.localhost:8088/')).toBe(true);
    expect(isLocalUrl('http://127.0.0.1:8090/')).toBe(true);
    expect(isLocalUrl('https://fastbite.brasatech.es/owner/console')).toBe(false);
    expect(isLocalUrl('https://sandbox.fastbite.brasatech.es/')).toBe(false);
    expect(isLocalUrl('about:blank')).toBe(false);
  });

  test('REFUSES fiscal/payment step on a non-local page WITHOUT J79 rehearsal banner', async ({ page }) => {
    await page.setContent(`
      <!doctype html>
      <html lang="es">
        <body>
          <header><span class="workspace-environment">Producción · AEAT</span></header>
          <main><h1>Mostrador — Producción REAL</h1></main>
        </body>
      </html>
    `);

    await expect(
      assertRehearsalSafe(page, 'rehearsal', 'Emitir ticket en producción'),
    ).rejects.toThrow(RehearsalSafetyError);
  });

  test('REFUSES fiscal/payment step even if banner element exists with wrong text or hidden', async ({ page }) => {
    await page.setContent(`
      <!doctype html>
      <html lang="es">
        <body>
          <div class="fb-rehearsal-banner" style="display:none">MODO PRUEBAS – los tickets no tienen validez fiscal</div>
          <main><h1>Hidden banner must not pass</h1></main>
        </body>
      </html>
    `);

    await expect(
      assertRehearsalSafe(page, 'rehearsal', 'Enviar registro VERI*FACTU'),
    ).rejects.toThrow(RehearsalSafetyError);
  });

  test('ALLOWS fiscal/payment step on non-local page WITH J79 .fb-rehearsal-banner', async ({ page }) => {
    await page.setContent(`
      <!doctype html>
      <html lang="es">
        <body>
          <div class="fb-rehearsal-banner" role="status">
            <span class="fb-rehearsal-banner__text">MODO PRUEBAS – los tickets no tienen validez fiscal</span>
          </div>
          <main><h1>Mostrador</h1></main>
        </body>
      </html>
    `);

    await expect(
      assertRehearsalSafe(page, 'rehearsal', 'Emitir ticket en ensayo'),
    ).resolves.toBeUndefined();
  });

  test('ALLOWS fiscal/payment step on non-local page WITH J79 .rehearsal-mark (SIN VALIDEZ FISCAL)', async ({ page }) => {
    await page.setContent(`
      <!doctype html>
      <html lang="es">
        <body>
          <div class="rehearsal-mark">SIN VALIDEZ FISCAL – PRUEBAS</div>
          <main><h1>Ticket #1</h1></main>
        </body>
      </html>
    `);

    await expect(
      assertRehearsalSafe(page, 'rehearsal', 'Verificar ticket de ensayo'),
    ).resolves.toBeUndefined();
  });

  test('REFUSES Stripe page containing live publishable key pk_live_*', async ({ page }) => {
    await page.setContent(`
      <!doctype html>
      <html>
        <body>
          <script>window.STRIPE_KEY = "pk_live_1234567890abcdef";</script>
          <h1>Checkout</h1>
        </body>
      </html>
    `);

    await expect(assertStripeTestMode(page)).rejects.toThrow(StripeLiveModeError);
  });

  test('ALLOWS Stripe page with TEST MODE badge and pk_test_*', async ({ page }) => {
    await page.setContent(`
      <!doctype html>
      <html>
        <body>
          <span class="badge">TEST MODE</span>
          <script>window.STRIPE_KEY = "pk_test_1234567890abcdef";</script>
        </body>
      </html>
    `);

    await expect(assertStripeTestMode(page)).resolves.toBeUndefined();
  });
});
