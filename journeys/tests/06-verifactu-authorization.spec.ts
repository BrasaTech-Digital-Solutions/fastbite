import { expect, test } from '@playwright/test';
import { getConfig, type TargetName } from '../src/config.js';
import { loadShowcaseFixture } from '../src/fixtures.js';
import { ensureWorkspaceAndFiscalReady, fillFiscalProfile, ownerLogin } from '../src/helpers.js';
import { JourneyRecorder } from '../src/journey.js';
import { updateShowcaseState } from '../src/state.js';

const baseCfg = getConfig();

test.describe('Chapter 06: VERI*FACTU authorisation (Digital Sign) and trial start', () => {
  for (const showcaseId of baseCfg.showcases) {
    test(`[${showcaseId}] signs VERI*FACTU authorisation and verifies location opens with trial`, async ({
      page,
    }, testInfo) => {
      const target = (testInfo.project.name === 'rehearsal' ? 'rehearsal' : 'local') as TargetName;
      const cfg = getConfig(target);
      const fixture = loadShowcaseFixture(showcaseId);
      const st = await ensureWorkspaceAndFiscalReady(page, cfg, showcaseId);
      const j = new JourneyRecorder(
        page,
        cfg,
        6,
        'verifactu-authorization',
        `Autorización VERI*FACTU y apertura del local (${fixture.tradeName})`,
        showcaseId,
      );

      await j.step('Abre «Tickets y VERI*FACTU» del local en producción y verifica los datos fiscales', async () => {
        await ownerLogin(page, cfg, st.username, cfg.ownerPassword);
        await page.goto(
          `${cfg.prodUrl}/owner/console?view=tickets&location=${encodeURIComponent(st.tenantId)}`,
          { waitUntil: 'domcontentloaded' },
        );
        const taxVal = await page.locator('#legal-form [name="taxId"]').inputValue().catch(() => '');
        if (!taxVal.trim()) {
          // Promotion from Sandbox may reset fiscal fields; ensure they are saved in production before signing.
          await fillFiscalProfile(page, cfg, st.tenantId, fixture, st.nif);
        }
        await expect(page.locator('#tickets-verifactu-auth')).toBeVisible({ timeout: 20_000 });
      });

      await j.step(
        'Inicia la firma del Anexo I VERI*FACTU con Digital Sign',
        async () => {
          const signForm = page.locator('[data-verifactu-sign-form]').first();
          await expect(signForm).toBeVisible({ timeout: 15_000 });
          await Promise.all([
            page.waitForLoadState('domcontentloaded'),
            signForm.locator('button:not([type="button"])').first().click(),
          ]);

          if (cfg.target === 'local') {
            // When running an isolated compose stack on a custom mock port (e.g. 8599 instead of 8099),
            // rewrite the mock signing URL's origin to cfg.digitalSignMockUrl before clicking sign.
            const cur = new URL(page.url());
            const mockOrigin = new URL(cfg.digitalSignMockUrl);
            if (cur.pathname.startsWith('/_mock/sign/') && cur.origin !== mockOrigin.origin) {
              await page.goto(`${mockOrigin.origin}${cur.pathname}${cur.search}`, {
                waitUntil: 'domcontentloaded',
              });
            }
            const mockSignBtn = page.locator('#mock-sign-btn');
            await expect(mockSignBtn).toBeVisible({ timeout: 20_000 });
            await Promise.all([
              page.waitForURL((u) => u.origin === new URL(cfg.prodUrl).origin, { timeout: 25_000 }),
              mockSignBtn.click(),
            ]);
          } else {
            await j.humanPause(
              'Firma la autorización VERI*FACTU en Digital Sign',
              'Completa la firma en la pantalla de Digital Sign hasta volver a FastBite y pulsa Resume.',
            );
          }
        },
        { requireRehearsalSafe: true },
      );

      await j.step('Completa los últimos pasos de apertura y verifica que el local queda abierto con prueba activa', async () => {
        await page.goto(
          `${cfg.prodUrl}/owner/console?view=today&location=${encodeURIComponent(st.tenantId)}`,
          { waitUntil: 'domcontentloaded' },
        );
        // Complete team step (work_alone) and guest menu preview step if shown in the opening checklist
        const workAloneForm = page.locator('form[action*="/setup"]').filter({
          has: page.locator('input[name="action"][value="work_alone"]'),
        });
        if ((await workAloneForm.count()) > 0 && (await workAloneForm.isVisible().catch(() => false))) {
          await Promise.all([
            page.waitForResponse((r) => r.url().includes('/setup') && r.request().method() === 'POST'),
            workAloneForm.locator('button:not([type="button"])').first().click(),
          ]);
          await page.waitForLoadState('domcontentloaded');
        }
        const previewForm = page.locator('form[action*="/setup"]').filter({
          has: page.locator('input[name="action"][value="preview"]'),
        });
        if ((await previewForm.count()) > 0 && (await previewForm.isVisible().catch(() => false))) {
          await Promise.all([
            page.waitForResponse((r) => r.url().includes('/setup') && r.request().method() === 'POST'),
            previewForm.locator('button:not([type="button"])').first().click(),
          ]);
          await page.waitForLoadState('domcontentloaded');
        }
        // Re-save service settings. Note: online takeaway requires Stripe Connect to complete the
        // opening checklist; when Stripe is not configured locally, open with dineIn first so the
        // trial starts, then restore takeaway for Counter pay-at-pickup demos.
        await page.goto(
          `${cfg.prodUrl}/owner/console?view=location-config&section=general&location=${encodeURIComponent(st.tenantId)}`,
          { waitUntil: 'domcontentloaded' },
        );
        const serviceForm = page.locator(`form[action*="/owner/workspace/${st.tenantId}/service"]`);
        if ((await serviceForm.count()) > 0) {
          await serviceForm.locator('input[name="dineIn"]').setChecked(true);
          await serviceForm.locator('input[name="takeaway"]').setChecked(false);
          await serviceForm.locator('input[name="tableQrTrusted"]').setChecked(fixture.service.tableQrTrusted);
          await Promise.all([
            page.waitForResponse((r) => r.url().includes('/service') && r.request().method() === 'POST'),
            serviceForm.locator('button:not([type="button"])').first().click(),
          ]);
        }

        await page.goto(
          `${cfg.prodUrl}/owner/console?view=today&location=${encodeURIComponent(st.tenantId)}`,
          { waitUntil: 'domcontentloaded' },
        );
        await expect(page.locator('.daily-tools')).toBeVisible({ timeout: 20_000 });

        // Restore takeaway setting if enabled in fixture (for Counter pay-at-pickup)
        if (fixture.service.takeaway) {
          await page.goto(
            `${cfg.prodUrl}/owner/console?view=location-config&section=general&location=${encodeURIComponent(st.tenantId)}`,
            { waitUntil: 'domcontentloaded' },
          );
          const sf2 = page.locator(`form[action*="/owner/workspace/${st.tenantId}/service"]`);
          await sf2.locator('input[name="takeaway"]').setChecked(true);
          await Promise.all([
            page.waitForResponse((r) => r.url().includes('/service') && r.request().method() === 'POST'),
            sf2.locator('button:not([type="button"])').first().click(),
          ]);
        }

        await page.goto(`${cfg.prodUrl}/owner/billing/${encodeURIComponent(st.tenantId)}`, {
          waitUntil: 'domcontentloaded',
        });
        await expect(page.locator('body')).toContainText(/prueba|trial|Restaurante|Restaurant/i);
      });

      updateShowcaseState(cfg, showcaseId, { verifactuAuthorized: true });
      await j.endChapter(testInfo);
    });
  }
});
