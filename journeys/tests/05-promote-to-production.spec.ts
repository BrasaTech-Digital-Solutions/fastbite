import { expect, test } from '@playwright/test';
import { getConfig, type TargetName } from '../src/config.js';
import { loadShowcaseFixture } from '../src/fixtures.js';
import { ensureWorkspaceAndFiscalReady, ownerLogin } from '../src/helpers.js';
import { JourneyRecorder } from '../src/journey.js';
import { updateShowcaseState } from '../src/state.js';

const baseCfg = getConfig();

test.describe('Chapter 05: Promote sandbox to production', () => {
  for (const showcaseId of baseCfg.showcases) {
    test(`[${showcaseId}] promotes sandbox setup to production in one click and verifies menu`, async ({
      page,
    }, testInfo) => {
      const target = (testInfo.project.name === 'rehearsal' ? 'rehearsal' : 'local') as TargetName;
      const cfg = getConfig(target);
      const fixture = loadShowcaseFixture(showcaseId);
      const st = await ensureWorkspaceAndFiscalReady(page, cfg, showcaseId);
      const j = new JourneyRecorder(
        page,
        cfg,
        5,
        'promote-to-production',
        `Promoción de Sandbox a Producción (${fixture.tradeName})`,
        showcaseId,
      );

      await j.step('Abre «Datos y copias» en producción y comprueba el enlace con el Sandbox', async () => {
        await ownerLogin(page, cfg, st.username, cfg.ownerPassword);
        await page.goto(
          `${cfg.prodUrl}/owner/console?view=data&section=backup&location=${encodeURIComponent(st.tenantId)}`,
          { waitUntil: 'domcontentloaded' },
        );
        await expect(page.locator('#promote-preview-btn')).toBeVisible({ timeout: 20_000 });
      });

      await j.step('Pulsa «Traer mi configuración del sandbox» para previsualizar los cambios', async () => {
        await Promise.all([
          page.waitForResponse((r) => r.url().includes('/promote/preview') && r.ok()),
          page.locator('#promote-preview-btn').click(),
        ]);
        await expect(page.locator('#promote-confirm-btn')).toBeVisible({ timeout: 15_000 });
      });

      await j.step('Confirma la importación del Sandbox a Producción', async () => {
        await Promise.all([
          page.waitForResponse((r) => r.url().includes('/promote/confirm') && r.ok()),
          page.locator('#promote-confirm-btn').click(),
        ]);
        // Dismiss fbNotice modal if shown
        const okBtn = page
          .locator('dialog[open] button.primary, dialog[open] button[data-confirm], dialog[open] button')
          .first();
        if ((await okBtn.count()) > 0 && (await okBtn.isVisible().catch(() => false))) {
          await okBtn.click().catch(() => undefined);
        }
        await page.waitForLoadState('domcontentloaded');
      });

      await j.step('Comprueba en el BackOffice de producción que la carta promocionada está disponible', async () => {
        await page.goto(`${cfg.prodUrl}/${st.tenantId}/backoffice`, { waitUntil: 'domcontentloaded' });
        await page.locator('#nav-products').click();
        const firstProduct = fixture.categories[0].products[0].name;
        await expect(page.locator('#products-section')).toContainText(firstProduct, { timeout: 15_000 });
      });

      updateShowcaseState(cfg, showcaseId, { promoted: true });
      await j.endChapter(testInfo);
    });
  }
});
