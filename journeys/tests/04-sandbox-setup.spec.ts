import { expect, test, type Page } from '@playwright/test';
import { getConfig, type TargetName } from '../src/config.js';
import { loadShowcaseFixture } from '../src/fixtures.js';
import {
  ensureCounterPaymentModesEnabled,
  ensureWorkspaceAndFiscalReady,
  openSandboxViaSso,
  ownerLogin,
} from '../src/helpers.js';
import { JourneyRecorder } from '../src/journey.js';
import { MailpitClient } from '../src/mailpit.js';
import { updateShowcaseState } from '../src/state.js';

const baseCfg = getConfig();

async function ensureBackofficeReady(page: Page, sandboxUrl: string, tenantId: string): Promise<void> {
  // Handle first-time sandbox concept picker if present on /owner/console
  const emptyRadio = page.locator('input[name="template"][value="empty"]');
  if ((await emptyRadio.count()) > 0 && (await emptyRadio.isVisible().catch(() => false))) {
    await emptyRadio.check();
    await Promise.all([
      page.waitForLoadState('domcontentloaded'),
      page.locator('form[action*="/setup"] button[type="submit"]').click(),
    ]);
  }
  await page.goto(`${sandboxUrl}/${tenantId}/backoffice`, { waitUntil: 'domcontentloaded' });
  await expect(page.locator('#nav-groups')).toBeVisible({ timeout: 20_000 });
}

test.describe('Chapter 04: Sandbox menu, staff accounts, and practice orders', () => {
  for (const showcaseId of baseCfg.showcases) {
    test(`[${showcaseId}] builds menu from fixture, creates staff (with & without email), and runs a practice order`, async ({
      page,
    }, testInfo) => {
      const target = (testInfo.project.name === 'rehearsal' ? 'rehearsal' : 'local') as TargetName;
      const cfg = getConfig(target);
      const fixture = loadShowcaseFixture(showcaseId);
      const st = await ensureWorkspaceAndFiscalReady(page, cfg, showcaseId);
      const j = new JourneyRecorder(
        page,
        cfg,
        4,
        'sandbox-setup',
        `Configuración en Sandbox: carta, equipo y pedido de prueba (${fixture.tradeName})`,
        showcaseId,
      );

      await j.step('Accede al entorno Sandbox mediante enlace directo desde el panel de producción', async () => {
        await ownerLogin(page, cfg, st.username, cfg.ownerPassword);
        await openSandboxViaSso(page, cfg, st.tenantId);
        await ensureBackofficeReady(page, cfg.sandboxUrl, st.tenantId);
      });

      // 1. Customizations
      await j.step('Abre «Personalizaciones» y crea las opciones y extras de la carta', async () => {
        await page.locator('#nav-customizations').click();
        for (const cust of fixture.customizations) {
          await page.locator('#btn-new-customization').click();
          await expect(page.locator('#customization-name')).toBeVisible({ timeout: 10_000 });
          await page.fill('#customization-name', cust.name);
          await page.selectOption('#customization-type', cust.type);

          const cards = page.locator('#customizationFormElement .bo-option-card');
          const initialCards = await cards.count();
          for (let k = initialCards; k < cust.options.length; k++) {
            await page.locator('#btn-add-customization-option').click();
          }
          await expect(cards).toHaveCount(cust.options.length, { timeout: 10_000 });
          for (let i = 0; i < cust.options.length; i++) {
            const opt = cust.options[i];
            const card = cards.nth(i);
            await card.locator('input.opt-name').fill(opt.name);
            await card.locator('input.opt-price').fill(opt.price);
            if (opt.isDefault && (await card.locator('input.opt-isSelectedByDefault').count()) > 0) {
              await card.locator('input.opt-isSelectedByDefault').check();
            }
            for (const allergen of opt.allergens) {
              const box = card.locator(`input[data-option-allergen="${allergen}"]`);
              if ((await box.count()) > 0) {
                await box.check();
              }
            }
          }

          await Promise.all([
            page.waitForResponse((r) => r.url().includes('/api/backoffice/customizations') && r.ok()),
            page.locator('#customizationFormElement button[type="submit"]').click(),
          ]);
          await expect(page.locator('#customizationFormElement')).not.toBeVisible({ timeout: 10_000 });
        }
      });

      // 2. Products
      await j.step('Abre «Productos» y añade los platos con precios con IVA, alérgenos y personalizaciones', async () => {
        await page.locator('#nav-products').click();
        for (const cat of fixture.categories) {
          for (const prod of cat.products) {
            await page.locator('#btn-new-product').click();
            await expect(page.locator('#product-name')).toBeVisible({ timeout: 10_000 });
            await page.fill('#product-name', prod.name);
            await page.fill('#product-price', prod.price);
            if (prod.vat) {
              const vatSelect = page.locator('#product-vat');
              const options = await vatSelect.locator('option').allTextContents();
              const matchIdx = options.findIndex((o) => o.includes(prod.vat));
              if (matchIdx >= 0) {
                await vatSelect.selectOption({ index: matchIdx });
              }
            }
            await page.fill('#product-description', prod.description);

            if (prod.allergens.length === 0) {
              const noneBox = page.locator('#product-allergens-none');
              if ((await noneBox.count()) > 0) await noneBox.check();
            } else {
              for (const allergen of prod.allergens) {
                const box = page.locator(`#product-allergen-${allergen}`);
                if ((await box.count()) > 0) await box.check();
              }
            }

            if (prod.customizations.length > 0) {
              const custBtn = page.locator('button[onclick*="openCustomizationSelector"]').first();
              if ((await custBtn.count()) > 0) {
                await custBtn.click();
                const dialog = page.locator('#customizationSelectorModal');
                await expect(dialog).toBeVisible({ timeout: 10_000 });
                for (const cName of prod.customizations) {
                  const label = dialog.locator('label', { hasText: cName }).first();
                  if ((await label.count()) > 0) {
                    await label.click();
                  }
                }
                const confirmBtn = dialog.locator('button.primary, button[onclick*="confirm"]').first();
                await confirmBtn.click();
              }
            }

            await Promise.all([
              page.waitForResponse((r) => r.url().includes('/api/backoffice/products') && r.ok()),
              page.locator('#productFormElement button[type="submit"]').click(),
            ]);
            await expect(page.locator('#productFormElement')).not.toBeVisible({ timeout: 10_000 });
          }
        }
      });

      // Mark unavailable (86) items where specified in fixture (e.g. Demo Café croissant)
      const unavailableProducts = fixture.categories.flatMap((c) =>
        c.products.filter((p) => p.markUnavailable),
      );
      if (unavailableProducts.length > 0) {
        await j.step('Marca como agotado (86) un producto del desayuno para probar la disponibilidad', async () => {
          for (const prod of unavailableProducts) {
            const btn86 = page
              .locator('#products-section .bo-list-item, #products-section .bo-product-card, #products-section [class*="card"], #products-section tr, #products-section li')
              .filter({ hasText: prod.name })
              .locator('button.bo-btn-86')
              .first();
            await expect(btn86).toBeVisible({ timeout: 10_000 });
            await Promise.all([
              page.waitForResponse((r) => r.url().includes('/toggle-86') && r.ok()),
              btn86.click(),
            ]);
          }
        });
      }

      // 3. Categories (Groups) and attach products
      await j.step('Abre «Categorías» y agrupa los productos en las secciones de la carta', async () => {
        await page.locator('#nav-groups').click();
        for (const cat of fixture.categories) {
          await page.locator('#btn-new-group').click();
          await expect(page.locator('#group-name')).toBeVisible({ timeout: 10_000 });
          await page.fill('#group-name', cat.name);
          if ((await page.locator('#group-description').count()) > 0) {
            await page.fill('#group-description', cat.description);
          }
          if ((await page.locator('#group-icon').count()) > 0) {
            await page.fill('#group-icon', cat.icon);
          }

          await page.locator('#btn-group-add-products').click();
          const modal = page.locator('#productSelectorModal');
          await expect(modal).toBeVisible({ timeout: 10_000 });
          for (const prod of cat.products) {
            const label = modal.locator('label', { hasText: prod.name }).first();
            if ((await label.count()) > 0) {
              await label.click();
            }
          }
          await modal.locator('button[onclick*="confirmProductSelection"], button.primary').first().click();

          await Promise.all([
            page.waitForResponse((r) => r.url().includes('/api/backoffice/groups') && r.ok()),
            page.locator('#groupFormElement button[type="submit"]').click(),
          ]);
          await expect(page.locator('#groupFormElement')).not.toBeVisible({ timeout: 10_000 });
        }
      });

      // 4. Tables
      await j.step('Abre «Mesas» y crea las mesas del salón para pedidos con QR', async () => {
        await page.locator('#nav-tables').click();
        for (const tbl of fixture.tables) {
          await page.locator('#btn-new-table').click();
          await expect(page.locator('#table-name')).toBeVisible({ timeout: 10_000 });
          await page.fill('#table-name', tbl.name);
          if ((await page.locator('#table-seats').count()) > 0) {
            await page.fill('#table-seats', String(tbl.seats));
          }
          await Promise.all([
            page.waitForResponse((r) => r.url().includes('/api/backoffice/tables') && r.ok()),
            page.locator('#tableFormElement button[type="submit"]').click(),
          ]);
          await expect(page.locator('#tableFormElement')).not.toBeVisible({ timeout: 10_000 });
        }
      });

      // 4b. Payment methods (CASH + CARD) for Counter POS
      await j.step('Abre «Pagos» y activa los métodos de cobro en mostrador (Efectivo y Tarjeta)', async () => {
        await ensureCounterPaymentModesEnabled(page, cfg.sandboxUrl, st.tenantId);
      });

      // 5. Staff accounts (without email and with email)
      const staffNoEmail = `${fixture.staff.withoutEmail.usernamePrefix}-${cfg.runId}`;
      const staffWithEmail = `${fixture.staff.withEmail.usernamePrefix}-${cfg.runId}`;
      const staffEmailAddr = `${staffWithEmail}@demo.fastbite.local`;

      await j.step('Crea cuentas de equipo en Sandbox: un empleado sin correo y otro con correo verificado', async () => {
        await page.goto(
          `${cfg.sandboxUrl}/owner/console?view=team&location=${encodeURIComponent(st.tenantId)}`,
          { waitUntil: 'domcontentloaded' },
        );

        // Staff 1: without email
        await page.fill('#staff-name', fixture.staff.withoutEmail.fullName);
        await page.fill('#staff-username', staffNoEmail);
        await page.fill('#staff-password', cfg.staffPassword);
        await page.selectOption('#staff-role', fixture.staff.withoutEmail.role);
        await Promise.all([
          page.waitForLoadState('domcontentloaded'),
          page.locator('#add-staff button:not([type="button"])').first().click(),
        ]);

        // Staff 2: create then assign email
        await page.fill('#staff-name', fixture.staff.withEmail.fullName);
        await page.fill('#staff-username', staffWithEmail);
        await page.fill('#staff-password', cfg.staffPassword);
        await page.selectOption('#staff-role', fixture.staff.withEmail.role);
        await Promise.all([
          page.waitForLoadState('domcontentloaded'),
          page.locator('#add-staff button:not([type="button"])').first().click(),
        ]);

        // Open staff 2 account page and set email
        const staffRow = page.locator('tr', { hasText: staffWithEmail }).first();
        const accountLink = staffRow.locator('a[href*="/account"]').first();
        if ((await accountLink.count()) > 0) {
          const sinceIso = new Date().toISOString();
          await accountLink.click();
          await page.waitForLoadState('domcontentloaded');
          await page.fill('#email', staffEmailAddr);
          await Promise.all([
            page.waitForLoadState('domcontentloaded'),
            page.locator('form[action*="/email"] button:not([type="button"])').first().click(),
          ]);
          if (cfg.target === 'local') {
            const mailpit = new MailpitClient(cfg.mailpitUrl);
            const msg = await mailpit.waitForEmail(staffEmailAddr, { sinceIso, timeoutMs: 20_000 }).catch(() => null);
            if (msg) {
              const link = mailpit.extractLink(msg, /https?:\/\/[^\s"'<>]+\/verify[^\s"'<>]+/i);
              await page.goto(link, { waitUntil: 'domcontentloaded' });
            }
          }
        }
      });

      // 6. Practice order end-to-end in Sandbox
      let sandboxQrUrl = '';
      await j.step('Obtiene el enlace QR de la primera mesa en Sandbox y realiza un pedido de prueba como comensal', async () => {
        await page.goto(`${cfg.sandboxUrl}/${st.tenantId}/backoffice/tables/qr-codes`, {
          waitUntil: 'domcontentloaded',
        });
        const qrEl = page.locator('.qr-code[data-url]').first();
        await expect(qrEl).toBeVisible({ timeout: 15_000 });
        sandboxQrUrl = (await qrEl.getAttribute('data-url')) || '';
        expect(sandboxQrUrl).toContain(`/${st.tenantId}/menu`);

        await page.goto(sandboxQrUrl, { waitUntil: 'domcontentloaded' });
        const addBtn = page.locator('button[id^="add-"][id$="-to-cart"]:not([disabled])').first();
        await expect(addBtn).toBeVisible({ timeout: 15_000 });
        await addBtn.click();

        // If customization modal opens, submit it
        const custDialog = page.locator('#customizationsModal');
        if (await custDialog.isVisible().catch(() => false)) {
          await page.locator('#customizationSubmitBtn').click();
        }

        await page.locator('#navBarCheckoutBtn').click();
        await page.locator('#cartCheckoutBtn').click();
        await page.fill('#customerName', 'Cliente Práctica');
        const payAtTable = page.locator('#payAtTable');
        if ((await payAtTable.count()) > 0 && (await payAtTable.isVisible().catch(() => false))) {
          await payAtTable.check();
        }
        await Promise.all([
          page.waitForURL((u) => u.pathname.includes('order-confirmation') || u.pathname.includes('select-payment'), {
            timeout: 20_000,
          }),
          page.locator('#submitOrderBtn').click(),
        ]);
        if (page.url().includes('select-payment')) {
          const localRadio = page.locator('#local');
          if ((await localRadio.count()) > 0) await localRadio.check();
          await Promise.all([
            page.waitForURL((u) => u.pathname.includes('order-confirmation'), { timeout: 20_000 }),
            page.locator('#paymentForm button[type="submit"]').click(),
          ]);
        }
        await expect(page.locator('#orderNumber')).toBeVisible({ timeout: 15_000 });
      });

      await j.step('Avanza el pedido de prueba en la pantalla de cocina y panel de pedidos de Sandbox', async () => {
        await page.goto(`${cfg.sandboxUrl}/${st.tenantId}/dashboard`, { waitUntil: 'domcontentloaded' });
        for (let step = 0; step < 4; step++) {
          const nextBtn = page.locator('button[data-action="next"]').first();
          if ((await nextBtn.count()) > 0 && (await nextBtn.isVisible().catch(() => false))) {
            await nextBtn.click();
            await page.waitForTimeout(400);
          }
        }
      });

      updateShowcaseState(cfg, showcaseId, {
        sandboxConfigured: true,
        staffWithoutEmail: staffNoEmail,
        staffWithEmail,
        staffWithEmailAddress: staffEmailAddr,
      });

      await j.endChapter(testInfo);
    });
  }
});
