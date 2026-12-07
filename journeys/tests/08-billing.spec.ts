import { expect, test } from '@playwright/test';
import { getConfig, type TargetName } from '../src/config.js';
import { loadShowcaseFixture } from '../src/fixtures.js';
import { ensureVerifactuAuthorized, ownerLogin } from '../src/helpers.js';
import { JourneyRecorder } from '../src/journey.js';
import { assertStripeTestMode } from '../src/safety.js';

const baseCfg = getConfig();

test.describe('Chapter 08: Billing, trial, plan change, and Stripe test subscription', () => {
  for (const showcaseId of baseCfg.showcases) {
    test(`[${showcaseId}] inspects trial, billing page, plan change, and Stripe checkout (when configured)`, async ({
      page,
    }, testInfo) => {
      const target = (testInfo.project.name === 'rehearsal' ? 'rehearsal' : 'local') as TargetName;
      const cfg = getConfig(target);
      const fixture = loadShowcaseFixture(showcaseId);
      const st = await ensureVerifactuAuthorized(page, cfg, showcaseId);
      const j = new JourneyRecorder(
        page,
        cfg,
        8,
        'billing',
        `Facturación, prueba gratuita y planes (${fixture.tradeName})`,
        showcaseId,
      );

      await j.step('Abre la vista general de «Facturación» en el espacio del propietario', async () => {
        await ownerLogin(page, cfg, st.username, cfg.ownerPassword);
        await page.goto(`${cfg.prodUrl}/owner/console?view=billing`, { waitUntil: 'domcontentloaded' });
        await expect(page.locator(`a[href*="/owner/billing/${st.tenantId}"]`).first()).toBeVisible({
          timeout: 15_000,
        });
      });

      await j.step(`Abre la facturación del local «${fixture.tradeName}» y revisa el periodo de prueba`, async () => {
        await page.goto(`${cfg.prodUrl}/owner/billing/${encodeURIComponent(st.tenantId)}`, {
          waitUntil: 'domcontentloaded',
        });
        await expect(page.locator('body')).toContainText(/Facturación|Billing|prueba|trial/i);
      });

      await j.step('Comprueba el cambio de plan antes de suscribirse y el bloque de facturas de Brasatech', async () => {
        const changePlanSummary = page.locator('details summary', { hasText: /Cambiar plan|Change plan/i }).first();
        if ((await changePlanSummary.count()) > 0 && (await changePlanSummary.isVisible().catch(() => false))) {
          await changePlanSummary.click();
          const planSelect = page.locator('#select-plan');
          if ((await planSelect.count()) > 0) {
            const options = await planSelect.locator('option').allInnerTexts();
            expect(options.length).toBeGreaterThan(0);
          }
        }

        // If Stripe Checkout button is enabled AND test card is provided, verify Stripe TEST MODE guard
        const checkoutBtn = page.locator(`form[action*="/owner/billing/${st.tenantId}/checkout"] button[type="submit"]:not([disabled])`).first();
        if ((await checkoutBtn.count()) > 0 && cfg.stripeTestCard) {
          await Promise.all([
            page.waitForURL(/checkout\.stripe\.com|\/owner\/billing/, { timeout: 25_000 }),
            checkoutBtn.click(),
          ]);
          if (page.url().includes('stripe.com')) {
            await assertStripeTestMode(page);
          }
        }
      });

      await j.endChapter(testInfo);
    });
  }
});
