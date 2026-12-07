import { expect, test } from '@playwright/test';
import { getConfig, type TargetName } from '../src/config.js';
import { ensurePlatformAdminSignedIn, ensureWorkspaceAndFiscalReady } from '../src/helpers.js';
import { JourneyRecorder } from '../src/journey.js';

const baseCfg = getConfig();

test.describe('Chapter 09: Platform admin console (/owner/platform)', () => {
  test('tours platform admin: plans (J76/J78), directory, delete on behalf + undo, exceptions, trials, invoices, audit', async ({
    page,
  }, testInfo) => {
    const target = (testInfo.project.name === 'rehearsal' ? 'rehearsal' : 'local') as TargetName;
    const cfg = getConfig(target);
    const primaryShowcase = cfg.showcases[0];
    const st = await ensureWorkspaceAndFiscalReady(page, cfg, primaryShowcase);

    const j = new JourneyRecorder(
      page,
      cfg,
      9,
      'platform-admin',
      'Consola de administración de plataforma (Brasatech)',
      'shared',
    );

    await j.step('Inicia sesión como administrador de plataforma y abre /owner/platform', async () => {
      await ensurePlatformAdminSignedIn(page, cfg);
      await page.goto(`${cfg.prodUrl}/owner/platform`, { waitUntil: 'domcontentloaded' });
      await expect(page.locator('body')).toContainText(/Plataforma|Platform|Admin/i);
    });

    await j.step('Revisa el catálogo de planes y precios (J76/J78) en /owner/platform/plans', async () => {
      await page.goto(`${cfg.prodUrl}/owner/platform/plans`, { waitUntil: 'domcontentloaded' });
      await expect(page.locator('body')).toContainText(/RESTAURANT|Plan/i);
      const firstPlanLink = page.locator('a[href*="/owner/platform/plans/"]').first();
      if ((await firstPlanLink.count()) > 0) {
        await firstPlanLink.click();
        await page.waitForLoadState('domcontentloaded');
      }
    });

    await j.step('Busca los restaurantes «demo-» en el directorio de propietarios y locales', async () => {
      await page.goto(`${cfg.prodUrl}/owner/platform/directory?q=demo`, { waitUntil: 'domcontentloaded' });
      await expect(page.locator('body')).toContainText(st.tenantId);
    });

    await j.step(`Abre la ficha del local secundario (${st.extraLocationId}), borra en nombre del propietario y deshace el borrado`, async () => {
      await page.goto(
        `${cfg.prodUrl}/owner/platform/locations/${encodeURIComponent(st.extraLocationId)}`,
        { waitUntil: 'domcontentloaded' },
      );
      const deleteTrigger = page.locator('[data-open-location-delete]').first();
      if ((await deleteTrigger.count()) > 0 && (await deleteTrigger.isVisible().catch(() => false))) {
        await deleteTrigger.click();
        const dialog = page.locator('#admin-location-delete-dialog');
        await expect(dialog).toBeVisible({ timeout: 10_000 });
        await page.fill('#admin-loc-delete-reason', 'Prueba guiada de borrado en nombre del propietario');
        await Promise.all([
          page.waitForLoadState('domcontentloaded'),
          dialog.locator('button:not([type="button"])').first().click(),
        ]);

        // Undo delete
        const undoForm = page.locator(`form[action*="/owner/platform/locations/${st.extraLocationId}/undo-delete"]`);
        if ((await undoForm.count()) > 0) {
          await Promise.all([
            page.waitForLoadState('domcontentloaded'),
            undoForm.locator('button:not([type="button"])').first().click(),
          ]);
        }
      }
    });

    await j.step('Crea y elimina una excepción administrativa en /owner/platform/exceptions', async () => {
      await page.goto(`${cfg.prodUrl}/owner/platform/exceptions`, { waitUntil: 'domcontentloaded' });
      const createForm = page.locator('form[action*="/owner/platform/exceptions/create"]').first();
      if ((await createForm.count()) > 0) {
        await createForm.locator('[name="type"]').selectOption('PRUNING_EXEMPT');
        await createForm.locator('[name="targetType"]').selectOption('LOCATION');
        await createForm.locator('[name="targetId"]').fill(st.extraLocationId);
        await createForm.locator('[name="reason"]').fill('Excepción de demostración J81');
        await Promise.all([
          page.waitForLoadState('domcontentloaded'),
          createForm.locator('button:not([type="button"])').first().click(),
        ]);
        const removeForm = page.locator('form[action*="/owner/platform/exceptions/"][action*="/remove"]').first();
        if ((await removeForm.count()) > 0) {
          await Promise.all([
            page.waitForLoadState('domcontentloaded'),
            removeForm.locator('button:not([type="button"])').first().click(),
          ]);
        }
      }
    });

    await j.step('Revisa las pestañas de pruebas gratuitas, facturas Brasatech, trabajos y auditoría', async () => {
      for (const sub of ['trials', 'invoices', 'jobs', 'audit']) {
        await page.goto(`${cfg.prodUrl}/owner/platform/${sub}`, { waitUntil: 'domcontentloaded' });
        await expect(page.locator('body')).toBeVisible();
      }
    });

    await j.endChapter(testInfo);
  });
});
