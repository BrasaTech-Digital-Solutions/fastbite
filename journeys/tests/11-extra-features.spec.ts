import { expect, test } from '@playwright/test';
import { getConfig, type TargetName } from '../src/config.js';
import { loadShowcaseFixture } from '../src/fixtures.js';
import { ensureVerifactuAuthorized, ownerLogin } from '../src/helpers.js';
import { JourneyRecorder } from '../src/journey.js';

const baseCfg = getConfig();

test.describe('Chapter 11: Extra features (QR printable sheet, allergens, day report, cash check, translations, privacy)', () => {
  for (const showcaseId of baseCfg.showcases) {
    test(`[${showcaseId}] tours printable QRs, allergen chart, day report, cash check, translations, and guest privacy`, async ({
      page,
    }, testInfo) => {
      const target = (testInfo.project.name === 'rehearsal' ? 'rehearsal' : 'local') as TargetName;
      const cfg = getConfig(target);
      const fixture = loadShowcaseFixture(showcaseId);
      const st = await ensureVerifactuAuthorized(page, cfg, showcaseId);
      const j = new JourneyRecorder(
        page,
        cfg,
        11,
        'extra-features',
        `Otras funciones: QR imprimibles, alérgenos, cierre, arqueo y traducciones (${fixture.tradeName})`,
        showcaseId,
      );

      await j.step('Abre la hoja imprimible de códigos QR de mesa', async () => {
        await ownerLogin(page, cfg, st.username, cfg.ownerPassword);
        await page.goto(`${cfg.prodUrl}/${st.tenantId}/backoffice/tables/qr-codes`, {
          waitUntil: 'domcontentloaded',
        });
        await expect(page.locator('.qr-card').first()).toBeVisible({ timeout: 15_000 });
      });

      await j.step('Consulta la carta pública de alérgenos (/allergens)', async () => {
        await page.goto(`${cfg.prodUrl}/${st.tenantId}/allergens`, { waitUntil: 'domcontentloaded' });
        await expect(page.locator('body')).toContainText(/alérgenos|allergen/i);
      });

      await j.step('Consulta el cierre diario de caja (/counter/day-report)', async () => {
        await page.goto(`${cfg.prodUrl}/${st.tenantId}/counter/day-report`, {
          waitUntil: 'domcontentloaded',
        });
        await expect(page.locator('body')).toContainText(/caja|report|IVA|VAT/i);
      });

      await j.step('Abre el Arqueo de caja (Cash Check) desde el mostrador y cuenta el efectivo', async () => {
        await page.goto(`${cfg.prodUrl}/${st.tenantId}/counter`, { waitUntil: 'domcontentloaded' });
        const cashBtn = page.locator('button[data-dialog-open="cashCheckModal"]').first();
        if ((await cashBtn.count()) > 0 && (await cashBtn.isVisible().catch(() => false))) {
          await cashBtn.click();
          const modal = page.locator('#cashCheckModal');
          await expect(modal).toBeVisible({ timeout: 10_000 });
          await page.fill('#cash-counted', '150.00');
        }
      });

      await j.step('Abre el editor de traducciones de la carta desde el BackOffice', async () => {
        await page.goto(`${cfg.prodUrl}/${st.tenantId}/backoffice`, { waitUntil: 'domcontentloaded' });
        await page.locator('#nav-groups').click();
        const transBtn = page.locator('button[onclick*="manageGroupTranslations"]').first();
        if ((await transBtn.count()) > 0 && (await transBtn.isVisible().catch(() => false))) {
          await transBtn.click();
          await page.waitForLoadState('domcontentloaded');
          await expect(page).toHaveURL(/\/backoffice\/translations\//);
        }
      });

      await j.step('Consulta el aviso de privacidad para comensales del local (/privacy)', async () => {
        await page.goto(`${cfg.prodUrl}/${st.tenantId}/privacy`, { waitUntil: 'domcontentloaded' });
        await expect(page.locator('body')).toContainText(/privacidad|privacy/i);
      });

      await j.endChapter(testInfo);
    });
  }
});
