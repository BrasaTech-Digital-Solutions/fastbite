import { expect, test } from '@playwright/test';
import { getConfig, type TargetName } from '../src/config.js';
import { loadShowcaseFixture } from '../src/fixtures.js';
import {
  ensurePlatformAdminSignedIn,
  ensureWorkspaceAndFiscalReady,
  ownerLogin,
} from '../src/helpers.js';
import { JourneyRecorder } from '../src/journey.js';

const baseCfg = getConfig();

test.describe('Chapter 12: Close location, delete & undo location, delete & undo owner account', () => {
  for (const showcaseId of baseCfg.showcases) {
    test(`[${showcaseId}] deletes & undoes non-fiscal location, closes fiscal location, and deletes demo owner (unless --keep)`, async ({
      page,
    }, testInfo) => {
      const target = (testInfo.project.name === 'rehearsal' ? 'rehearsal' : 'local') as TargetName;
      const cfg = getConfig(target);
      const fixture = loadShowcaseFixture(showcaseId);
      const st = await ensureWorkspaceAndFiscalReady(page, cfg, showcaseId);
      const j = new JourneyRecorder(
        page,
        cfg,
        12,
        'close-delete-undo',
        `Cierre, borrado, deshacer y baja de cuenta (${fixture.tradeName})`,
        showcaseId,
      );

      if (cfg.keep) {
        await j.step(
          `Modo --keep activo: se conservan «${fixture.tradeName}» (${st.tenantId}) y el propietario ${st.username} para futuras demos`,
          async () => {
            await ownerLogin(page, cfg, st.username, cfg.ownerPassword);
            await page.goto(`${cfg.prodUrl}/owner/console?view=restaurants`, {
              waitUntil: 'domcontentloaded',
            });
            await expect(page.locator('body')).toContainText(st.tenantId);
          },
        );
        await j.endChapter(testInfo);
        return;
      }

      await j.step(
        `Elimina el local secundario sin actividad fiscal (${st.extraLocationId}), deshace el borrado y vuelve a eliminarlo`,
        async () => {
          await ownerLogin(page, cfg, st.username, cfg.ownerPassword);
          await page.goto(
            `${cfg.prodUrl}/owner/console?view=location-config&section=general&location=${encodeURIComponent(st.extraLocationId)}`,
            { waitUntil: 'domcontentloaded' },
          );
          const removalBtn = page.locator('[data-location-removal]').first();
          if ((await removalBtn.count()) > 0 && (await removalBtn.isVisible().catch(() => false))) {
            await removalBtn.click();
            const dialog = page.locator('#location-removal-dialog');
            await expect(dialog).toBeVisible({ timeout: 10_000 });
            await page.fill('#location-removal-name-input', st.extraLocationId);
            await Promise.all([
              page.waitForLoadState('domcontentloaded'),
              page.locator('#location-removal-confirm').click(),
            ]);

            // Undo deletion from Restaurants view
            await page.goto(`${cfg.prodUrl}/owner/console?view=restaurants`, {
              waitUntil: 'domcontentloaded',
            });
            const pendingDetails = page.locator('#pending-delete-locations');
            if ((await pendingDetails.count()) > 0) {
              const isOpen = await pendingDetails.evaluate((el) => (el as HTMLDetailsElement).open);
              if (!isOpen) await pendingDetails.locator('summary').click();
              const undoForm = page.locator(
                `form[action*="/owner/workspace/${st.extraLocationId}/undo-delete"]`,
              );
              if ((await undoForm.count()) > 0) {
                await Promise.all([
                  page.waitForLoadState('domcontentloaded'),
                  undoForm.locator('button:not([type="button"])').first().click(),
                ]);
              }
            }

            // Delete again
            await page.goto(
              `${cfg.prodUrl}/owner/console?view=location-config&section=general&location=${encodeURIComponent(st.extraLocationId)}`,
              { waitUntil: 'domcontentloaded' },
            );
            const removalBtn2 = page.locator('[data-location-removal]').first();
            if ((await removalBtn2.count()) > 0 && (await removalBtn2.isVisible().catch(() => false))) {
              await removalBtn2.click();
              await expect(page.locator('#location-removal-dialog')).toBeVisible({ timeout: 10_000 });
              await page.fill('#location-removal-name-input', st.extraLocationId);
              await Promise.all([
                page.waitForLoadState('domcontentloaded'),
                page.locator('#location-removal-confirm').click(),
              ]);
            }
          }
        },
      );

      await j.step(
        `Cierra el local principal «${fixture.tradeName}» (${st.tenantId}, conservando el archivo fiscal VERI*FACTU)`,
        async () => {
          await page.goto(
            `${cfg.prodUrl}/owner/console?view=location-config&section=general&location=${encodeURIComponent(st.tenantId)}`,
            { waitUntil: 'domcontentloaded' },
          );
          const removalBtn = page.locator('[data-location-removal]').first();
          await expect(removalBtn).toBeVisible({ timeout: 15_000 });
          await removalBtn.click();
          await expect(page.locator('#location-removal-dialog')).toBeVisible({ timeout: 10_000 });
          await page.fill('#location-removal-name-input', st.tenantId);
          await Promise.all([
            page.waitForLoadState('domcontentloaded'),
            page.locator('#location-removal-confirm').click(),
          ]);
        },
      );

      await j.step(
        `Desde la consola de plataforma, elimina la cuenta del propietario (${st.username}), prueba «Deshacer borrado» y confirma la baja`,
        async () => {
          await ensurePlatformAdminSignedIn(page, cfg);
          await page.goto(
            `${cfg.prodUrl}/owner/platform/directory?q=${encodeURIComponent(st.username)}`,
            { waitUntil: 'domcontentloaded' },
          );
          const delTrigger = page.locator('[data-open-owner-delete]').first();
          if ((await delTrigger.count()) > 0 && (await delTrigger.isVisible().catch(() => false))) {
            await delTrigger.click();
            await expect(page.locator('#admin-owner-delete-dialog')).toBeVisible({ timeout: 10_000 });
            await page.fill('#admin-owner-delete-confirm', st.username);
            await page.fill('#admin-owner-delete-reason', 'Limpieza automática fin de recorrido J81');
            await Promise.all([
              page.waitForLoadState('domcontentloaded'),
              page.locator('#admin-owner-delete-submit').click(),
            ]);

            // Undo owner deletion
            const undoOwnerForm = page.locator(
              `form[action*="/owner/platform/owners/${st.username}/undo-delete"]`,
            );
            if ((await undoOwnerForm.count()) > 0) {
              await Promise.all([
                page.waitForLoadState('domcontentloaded'),
                undoOwnerForm.locator('button:not([type="button"])').first().click(),
              ]);
            }

            // Delete owner again so cleanup is complete
            const delTrigger2 = page.locator('[data-open-owner-delete]').first();
            if ((await delTrigger2.count()) > 0 && (await delTrigger2.isVisible().catch(() => false))) {
              await delTrigger2.click();
              await expect(page.locator('#admin-owner-delete-dialog')).toBeVisible({ timeout: 10_000 });
              await page.fill('#admin-owner-delete-confirm', st.username);
              await page.fill('#admin-owner-delete-reason', 'Limpieza definitiva fin de recorrido J81');
              await Promise.all([
                page.waitForLoadState('domcontentloaded'),
                page.locator('#admin-owner-delete-submit').click(),
              ]);
            }
          }
        },
      );

      await j.endChapter(testInfo);
    });
  }
});
