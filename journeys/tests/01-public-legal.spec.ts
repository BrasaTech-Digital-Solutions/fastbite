import { expect, test } from '@playwright/test';
import { getConfig, type TargetName } from '../src/config.js';
import { JourneyRecorder } from '../src/journey.js';

test.describe('Chapter 01: Public pages and legal', () => {
  test('tours home, legal pages, VERI*FACTU declaration, and signup page', async ({ page }, testInfo) => {
    const target = (testInfo.project.name === 'rehearsal' ? 'rehearsal' : 'local') as TargetName;
    const cfg = getConfig(target);
    const j = new JourneyRecorder(page, cfg, 1, 'public-legal', 'Páginas públicas y textos legales', 'shared');

    await j.step('Abre la página de inicio de FastBite', async () => {
      await page.goto(`${cfg.prodUrl}/`, { waitUntil: 'domcontentloaded' });
      await expect(page.locator('body')).toBeVisible();
      await expect(page.locator('a[href*="/signup"]').first()).toBeVisible();
    });

    await j.step('Consulta las Condiciones del servicio (/legal/terms)', async () => {
      await page.goto(`${cfg.prodUrl}/legal/terms`, { waitUntil: 'domcontentloaded' });
      await expect(page.locator('main, article, body').first()).toContainText(/Condiciones|Terms/i);
    });

    await j.step('Consulta la Política de privacidad (/legal/privacy)', async () => {
      await page.goto(`${cfg.prodUrl}/legal/privacy`, { waitUntil: 'domcontentloaded' });
      await expect(page.locator('main, article, body').first()).toContainText(/privacidad|Privacy/i);
    });

    await j.step('Consulta el Aviso legal (/legal/notice) y Política de cookies (/legal/cookies)', async () => {
      await page.goto(`${cfg.prodUrl}/legal/notice`, { waitUntil: 'domcontentloaded' });
      await expect(page.locator('body')).toContainText(/Aviso legal|Legal notice/i);
      await page.goto(`${cfg.prodUrl}/legal/cookies`, { waitUntil: 'domcontentloaded' });
      await expect(page.locator('body')).toContainText(/cookies/i);
    });

    await j.step('Consulta la Declaración responsable VERI*FACTU (/verifactu/declaracion-responsable)', async () => {
      await page.goto(`${cfg.prodUrl}/verifactu/declaracion-responsable`, { waitUntil: 'domcontentloaded' });
      await expect(page.locator('body')).toContainText(/VERI\*?FACTU|Declaración|Declaration/i);
    });

    await j.step('Abre la página de alta de restaurante (/signup) y revisa los planes', async () => {
      await page.goto(`${cfg.prodUrl}/signup`, { waitUntil: 'domcontentloaded' });
      await expect(page.locator('#tenantId')).toBeVisible();
      await expect(page.locator('input[name="acceptTerms"]')).toBeVisible();
      await expect(page.locator('input[name="marketing"]')).toBeVisible();
    });

    await j.endChapter(testInfo);
  });
});
