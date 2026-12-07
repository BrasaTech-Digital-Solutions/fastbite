import { expect, test } from '@playwright/test';
import { getConfig, type TargetName } from '../src/config.js';
import { loadShowcaseFixture } from '../src/fixtures.js';
import { ensureOwnerSignedUpAndVerified, fillFiscalProfile, ownerLogin } from '../src/helpers.js';
import { JourneyRecorder } from '../src/journey.js';
import { updateShowcaseState } from '../src/state.js';

const baseCfg = getConfig();

test.describe('Chapter 03: Owner workspace, locations, fiscal details, and theme', () => {
  for (const showcaseId of baseCfg.showcases) {
    test(`[${showcaseId}] configures global settings, adds second location, sets fiscal details & theme`, async ({
      page,
    }, testInfo) => {
      const target = (testInfo.project.name === 'rehearsal' ? 'rehearsal' : 'local') as TargetName;
      const cfg = getConfig(target);
      const fixture = loadShowcaseFixture(showcaseId);
      const st = await ensureOwnerSignedUpAndVerified(page, cfg, showcaseId);
      const j = new JourneyRecorder(
        page,
        cfg,
        3,
        'owner-workspace',
        `Espacio del propietario y datos fiscales (${fixture.tradeName})`,
        showcaseId,
      );

      await j.step(`Inicia sesión en el espacio del propietario de «${fixture.tradeName}»`, async () => {
        await ownerLogin(page, cfg, st.username, cfg.ownerPassword);
        await expect(page).toHaveURL(/\/owner\/console/);
      });

      await j.step('Abre «Cuenta» y configura el aspecto predeterminado del propietario (ajuste global)', async () => {
        await page.goto(`${cfg.prodUrl}/owner/console?view=account`, { waitUntil: 'domcontentloaded' });
        const themeRadio = page.locator(`form[action*="/owner/appearance"] input[name="theme"][value="${fixture.theme}"]`);
        if ((await themeRadio.count()) > 0) {
          await themeRadio.check();
          await Promise.all([
            page.waitForResponse((r) => r.url().includes('/owner/appearance') && r.request().method() === 'POST'),
            page.locator('form[action*="/owner/appearance"] button:not([type="button"])').click(),
          ]);
        }
      });

      await j.step(`Añade un segundo local de prueba (${st.extraLocationId}) desde «Locales»`, async () => {
        await page.goto(`${cfg.prodUrl}/owner/console?view=restaurants`, { waitUntil: 'domcontentloaded' });
        const addDetails = page.locator('#add-location');
        if ((await addDetails.count()) > 0) {
          const isOpen = await addDetails.evaluate((el) => (el as HTMLDetailsElement).open);
          if (!isOpen) {
            await addDetails.locator('summary').click();
          }
          await page.fill('#new-location', st.extraLocationId);
          await Promise.all([
            page.waitForResponse((r) => r.url().includes('/owner/add-location') && r.request().method() === 'POST'),
            addDetails.locator('button:not([type="button"])').click(),
          ]);
        }
      });

      await j.step('Configura el servicio del local (mesa, para llevar, QR de mesa y fondo de caja)', async () => {
        await page.goto(
          `${cfg.prodUrl}/owner/console?view=location-config&section=general&location=${encodeURIComponent(st.tenantId)}`,
          { waitUntil: 'domcontentloaded' },
        );
        const serviceForm = page.locator(`form[action*="/owner/workspace/${st.tenantId}/service"]`);
        if ((await serviceForm.count()) > 0) {
          const dineIn = serviceForm.locator('input[name="dineIn"]');
          if ((await dineIn.count()) > 0) await dineIn.setChecked(fixture.service.dineIn);
          const takeaway = serviceForm.locator('input[name="takeaway"]');
          if ((await takeaway.count()) > 0) await takeaway.setChecked(fixture.service.takeaway);
          const qrTrusted = serviceForm.locator('input[name="tableQrTrusted"]');
          if ((await qrTrusted.count()) > 0) await qrTrusted.setChecked(fixture.service.tableQrTrusted);
          await Promise.all([
            page.waitForLoadState('domcontentloaded'),
            serviceForm.locator('button:not([type="button"])').click(),
          ]);
        }

        const cashFloat = page.locator('#cash-float');
        if ((await cashFloat.count()) > 0) {
          await cashFloat.fill('150.00');
          await Promise.all([
            page.waitForLoadState('domcontentloaded'),
            page.locator(`form[action*="/owner/workspace/${st.tenantId}/cash-float"] button:not([type="button"])`).click(),
          ]);
        }
      });

      await j.step(`Aplica el aspecto visual «${fixture.theme}» específico del local`, async () => {
        await page.goto(
          `${cfg.prodUrl}/owner/console?view=location-config&section=appearance&location=${encodeURIComponent(st.tenantId)}`,
          { waitUntil: 'domcontentloaded' },
        );
        const locTheme = page.locator(
          `form[action*="/owner/workspace/${st.tenantId}/appearance"] input[name="theme"][value="${fixture.theme}"]`,
        );
        if ((await locTheme.count()) > 0) {
          await locTheme.check();
          await Promise.all([
            page.waitForLoadState('domcontentloaded'),
            page
              .locator(`form[action*="/owner/workspace/${st.tenantId}/appearance"] button:not([type="button"])`)
              .click(),
          ]);
        }
      });

      await j.step(`Rellena los datos fiscales del local (NIF ${st.nif}, razón social, dirección e IVA)`, async () => {
        await fillFiscalProfile(page, cfg, st.tenantId, fixture, st.nif);
        await expect(page.locator('#legal-form [name="taxId"]')).toHaveValue(st.nif);
      });

      updateShowcaseState(cfg, showcaseId, { workspaceConfigured: true });
      await j.endChapter(testInfo);
    });
  }
});
