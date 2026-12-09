import { expect, test, type Page } from '@playwright/test';
import { getConfig, type TargetName } from '../src/config.js';
import { loadShowcaseFixture } from '../src/fixtures.js';
import {
  ensureVerifactuAuthorized,
  ownerLogin,
} from '../src/helpers.js';
import { JourneyRecorder } from '../src/journey.js';
import { updateShowcaseState } from '../src/state.js';

const baseCfg = getConfig();

async function addFirstCounterProduct(page: Page): Promise<void> {
  const card = page.locator('#products-grid .product-card').first();
  await expect(card).toBeVisible({ timeout: 15_000 });
  await card.click();
  const custModal = page.locator('#customizationModal');
  if (await custModal.isVisible().catch(() => false)) {
    await page.locator('#btn-add-with-customs').click();
  }
}

async function completeCounterPayment(
  page: Page,
  opts: {
    method: 'CASH' | 'CARD';
    invoice?: { name: string; taxId: string; country: string; idType?: string; address: string };
  },
): Promise<void> {
  await page.locator('#btn-proceed-payment').click();
  const modal = page.locator('#paymentModal');
  await expect(modal).toBeVisible({ timeout: 15_000 });

  const methodBtn = modal.locator(`button.payment-method-btn[data-method="${opts.method}"]`).first();
  if ((await methodBtn.count()) > 0 && (await methodBtn.isVisible().catch(() => false))) {
    await methodBtn.click();
  }
  const receivedInput = page.locator('#received-amount');
  if (await receivedInput.isVisible().catch(() => false)) {
    await receivedInput.fill('100');
  }
  const printReceipt = modal.locator('input[type="checkbox"]').first();
  if ((await printReceipt.count()) > 0 && (await printReceipt.isChecked().catch(() => false))) {
    await printReceipt.uncheck().catch(() => undefined);
  }

  if (opts.invoice) {
    await page.locator('#type-invoice').check();
    await expect(page.locator('#invoice-details')).toBeVisible({ timeout: 10_000 });
    await page.selectOption('#pay-country', opts.invoice.country);
    if (opts.invoice.idType && (await page.locator('#pay-idType').isVisible().catch(() => false))) {
      await page.selectOption('#pay-idType', opts.invoice.idType);
    }
    await page.fill('#pay-taxId', opts.invoice.taxId);
    await page.fill('#pay-name', opts.invoice.name);
    await page.fill('#pay-address', opts.invoice.address);
  } else {
    const simpleRadio = page.locator('#type-simple');
    if ((await simpleRadio.count()) > 0) {
      await simpleRadio.check();
    }
  }

  await Promise.all([
    page.waitForResponse((r) => r.url().includes('/counter/api/order') && r.ok()),
    page.locator('#btn-complete-order').click(),
  ]);
  await expect(modal).not.toBeVisible({ timeout: 15_000 });
}

test.describe('Chapter 07: Operate in production (guest, kitchen, counter, invoices, VERI*FACTU)', () => {
  for (const showcaseId of baseCfg.showcases) {
    test(`[${showcaseId}] runs full production operations: guest QR, kitchen, counter, refund, correction, foreign VAT, VERI*FACTU`, async ({
      page,
    }, testInfo) => {
      const target = (testInfo.project.name === 'rehearsal' ? 'rehearsal' : 'local') as TargetName;
      const cfg = getConfig(target);
      const fixture = loadShowcaseFixture(showcaseId);
      const st = await ensureVerifactuAuthorized(page, cfg, showcaseId);
      const j = new JourneyRecorder(
        page,
        cfg,
        7,
        'operate-production',
        `Operativa diaria en Producción (${fixture.tradeName})`,
        showcaseId,
      );

      let tableQrUrl = '';

      await j.step('Inicia sesión y obtiene el código QR de mesa en producción', async () => {
        await ownerLogin(page, cfg, st.username, cfg.ownerPassword);
        await page.goto(`${cfg.prodUrl}/${st.tenantId}/backoffice/tables/qr-codes`, {
          waitUntil: 'domcontentloaded',
        });
        const qrEl = page.locator('.qr-code[data-url]').first();
        await expect(qrEl).toBeVisible({ timeout: 15_000 });
        tableQrUrl = (await qrEl.getAttribute('data-url')) || '';
        expect(tableQrUrl).toContain(`/${st.tenantId}/menu`);
        updateShowcaseState(cfg, showcaseId, { tableQrUrl });
      });

      await j.step(
        'Comensal escanea el QR de mesa, revisa la carta y envía su pedido',
        async () => {
          // Ensure we verify rehearsal safety while on an owner/staff page first
          await page.goto(tableQrUrl, { waitUntil: 'domcontentloaded' });

          // If this showcase has an 86'd product (e.g. Demo Café croissant), verify it shows sold out
          const unavailable = fixture.categories.flatMap((c) => c.products.filter((p) => p.markUnavailable));
          if (unavailable.length > 0) {
            const tabs = page.locator('#menuTabs button.filter-btn[role="tab"]');
            const tabCount = await tabs.count();
            let foundSoldOut = false;
            for (let t = 0; t < Math.max(1, tabCount); t++) {
              if (tabCount > 0) await tabs.nth(t).click();
              const soldOutBtns = page.locator('button.btn-sold-out, button[id^="add-"][disabled]');
              if ((await soldOutBtns.count()) > 0 && (await soldOutBtns.first().isVisible().catch(() => false))) {
                foundSoldOut = true;
                break;
              }
            }
            expect(foundSoldOut).toBe(true);
            if (tabCount > 0) await tabs.first().click();
          }

          const addBtn = page.locator('button[id^="add-"][id$="-to-cart"]:not([disabled])').first();
          await expect(addBtn).toBeVisible({ timeout: 15_000 });
          await addBtn.click();
          const custDialog = page.locator('#customizationsModal');
          if (await custDialog.isVisible().catch(() => false)) {
            await page.locator('#customizationSubmitBtn').click();
          }
          await page.locator('#navBarCheckoutBtn').click();
          await page.locator('#cartCheckoutBtn').click();
          await page.fill('#customerName', `Cliente ${fixture.tradeName}`);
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
        },
        { requireRehearsalSafe: true },
      );

      await j.step(
        'Cocina y sala avanzan el pedido en el panel de pedidos (Recibido → Cocina → Listo → Entregado)',
        async () => {
          await page.goto(`${cfg.prodUrl}/${st.tenantId}/dashboard`, { waitUntil: 'domcontentloaded' });
          for (let step = 0; step < 4; step++) {
            const nextBtn = page.locator('button[data-action="next"]').first();
            if ((await nextBtn.count()) > 0 && (await nextBtn.isVisible().catch(() => false))) {
              await nextBtn.click();
              await page.waitForTimeout(450);
            }
          }
        },
        { requireRehearsalSafe: true },
      );

      await j.step(
        'Mostrador: realiza ventas rápidas (tickets simplificados)',
        async () => {
          await page.goto(`${cfg.prodUrl}/${st.tenantId}/counter`, { waitUntil: 'domcontentloaded' });
          // Sale 1: Cash simplified ticket (will be cancelled in Tickets)
          await addFirstCounterProduct(page);
          await completeCounterPayment(page, { method: 'CASH' });

          // Sale 2: Card simplified ticket (will be refunded in Tickets)
          await addFirstCounterProduct(page);
          await completeCounterPayment(page, { method: 'CARD' });
        },
        { requireRehearsalSafe: true },
      );

      await j.step(
        'Mostrador en móvil (427×952): permite desplazarse hasta el último producto y añadirlo',
        async () => {
          const prevViewport = page.viewportSize() ?? { width: 1280, height: 800 };
          try {
            await page.setViewportSize({ width: 427, height: 952 });
            const lastCard = page.locator('#products-grid .product-card').last();
            await expect(lastCard).toBeVisible({ timeout: 15_000 });
            await lastCard.scrollIntoViewIfNeeded();
            await expect(lastCard).toBeInViewport();
            const box = await lastCard.boundingBox();
            expect(box).not.toBeNull();
            expect(box!.y + box!.height).toBeLessThanOrEqual(956);
            // Verify search input is compact (not stretched to 170+ px)
            const searchBox = await page.locator('#productSearch').boundingBox();
            expect(searchBox).not.toBeNull();
            expect(searchBox!.height).toBeLessThanOrEqual(52);
          } finally {
            await page.setViewportSize(prevViewport);
          }
        },
        { requireRehearsalSafe: true },
      );

      await j.step(
        'Mostrador: emite factura completa para empresa nacional y factura con IVA intracomunitario extranjero',
        async () => {
          // Sale 3: Domestic business full invoice
          await addFirstCounterProduct(page);
          await completeCounterPayment(page, { method: 'CARD', invoice: fixture.businessCustomer });

          // Sale 4: Foreign EU VAT customer full invoice
          await addFirstCounterProduct(page);
          await completeCounterPayment(page, { method: 'CARD', invoice: fixture.foreignVatCustomer });
        },
        { requireRehearsalSafe: true },
      );

      if (fixture.service.takeaway) {
        await j.step(
          'Mostrador: crea pedido para llevar (pago al recoger) y lo cobra desde Recogidas',
          async () => {
            await page.locator('#btn-takeaway').click();
            await expect(page.locator('#takeaway-customer-name')).toBeVisible({ timeout: 10_000 });
            await page.fill('#takeaway-customer-name', 'Pedido Recoger');
            await addFirstCounterProduct(page);
            await Promise.all([
              page.waitForResponse((r) => r.url().includes('/counter/api/order') && r.ok()),
              page.locator('#btn-assign-table').click(),
            ]);

            // Open pickup orders and charge it
            await page.locator('#btn-pickup-orders').click();
            const heading = page.locator('.order-card .counter-order-heading').first();
            await expect(heading).toBeVisible({ timeout: 15_000 });
            await heading.click();
            const payBtn = page.locator('button.counter-order-pay').first();
            await expect(payBtn).toBeVisible({ timeout: 10_000 });
            await payBtn.click();
            const modal = page.locator('#paymentModal');
            await expect(modal).toBeVisible({ timeout: 15_000 });
            const cardBtn = modal.locator('button.payment-method-btn[data-method="CARD"]').first();
            if ((await cardBtn.count()) > 0 && (await cardBtn.isVisible().catch(() => false))) {
              await cardBtn.click();
            }
            const recInput = page.locator('#received-amount');
            if (await recInput.isVisible().catch(() => false)) {
              await recInput.fill('100');
            }
            const printBox = modal.locator('input[type="checkbox"]').first();
            if ((await printBox.count()) > 0 && (await printBox.isChecked().catch(() => false))) {
              await printBox.uncheck().catch(() => undefined);
            }
            await Promise.all([
              page.waitForResponse((r) => r.url().includes('/counter/api/settle') && r.ok()),
              page.locator('#btn-complete-order').click(),
            ]);
          },
          { requireRehearsalSafe: true },
        );
      }

      await j.step(
        'Mostrador: anula un pedido impagado antes de cobrarlo',
        async () => {
          await page.goto(`${cfg.prodUrl}/${st.tenantId}/counter`, { waitUntil: 'domcontentloaded' });
          await expect(page.locator('#products-grid .product-card').first()).toBeVisible({ timeout: 15_000 });
          // Pick an AVAILABLE table, assign an unpaid order, reload counter, then cancel it
          await page.locator('#btn-select-table').click();
          const tableModal = page.locator('#tableModal');
          await expect(tableModal).toBeVisible({ timeout: 10_000 });
          const availBtn = tableModal.locator('.table-btn[data-status="AVAILABLE"]').first();
          await expect(availBtn).toBeVisible({ timeout: 10_000 });
          const chosenTableName = (await availBtn.getAttribute('data-name')) || '';
          await availBtn.click();
          await addFirstCounterProduct(page);
          await Promise.all([
            page.waitForResponse((r) => r.url().includes('/counter/api/order') && r.ok()),
            page.locator('#btn-assign-table').click(),
          ]);
          await page.waitForTimeout(500);

          // Reload counter so table status badge is fresh, then open the occupied table and cancel
          await page.goto(`${cfg.prodUrl}/${st.tenantId}/counter`, { waitUntil: 'domcontentloaded' });
          await expect(page.locator('#products-grid .product-card').first()).toBeVisible({ timeout: 15_000 });
          await page.locator('#btn-select-table').click();
          await expect(tableModal).toBeVisible({ timeout: 10_000 });
          const occupiedBtn = chosenTableName
            ? tableModal.locator(`.table-btn[data-name="${chosenTableName}"]`).first()
            : tableModal.locator('.table-btn[data-status="OCCUPIED"]').first();
          await expect(occupiedBtn).toBeVisible({ timeout: 10_000 });
          await occupiedBtn.click();
          const loadBtn = page.locator('#btn-load-table');
          await expect(loadBtn).toBeVisible({ timeout: 10_000 });
          await loadBtn.click();
          const heading = page.locator('.order-card .counter-order-heading').first();
          await expect(heading).toBeVisible({ timeout: 15_000 });
          await heading.click();
          const cancelBtn = page.locator('button.counter-button-danger').first();
          await expect(cancelBtn).toBeVisible({ timeout: 10_000 });
          page.once('dialog', (d) => d.accept().catch(() => undefined));
          await cancelBtn.click();
          // Also handle custom fbConfirm dialog if rendered instead of window.confirm
          const fbConfirmBtn = page
            .locator('dialog[open] button.danger, dialog[open] button.primary, dialog[open] button[data-confirm]')
            .first();
          if ((await fbConfirmBtn.count()) > 0 && (await fbConfirmBtn.isVisible().catch(() => false))) {
            await fbConfirmBtn.click();
          }
          await page.waitForTimeout(600);
        },
        { requireRehearsalSafe: true },
      );

      // Counter Tickets: Cancel ticket (oldest simplified), Refund (next simplified + 2nd refused), Corregir cliente (full invoice + 2nd refused)
      await j.step(
        'Tickets de caja: anula un ticket del día con motivo',
        async () => {
          await page.goto(`${cfg.prodUrl}/${st.tenantId}/counter/tickets`, { waitUntil: 'domcontentloaded' });
          const cancelBtn = page.locator('button[data-action="cancel"]').last();
          await expect(cancelBtn).toBeVisible({ timeout: 15_000 });
          await cancelBtn.click();
          await expect(page.locator('#cancelModal')).toBeVisible({ timeout: 10_000 });
          await page.fill('#cancelReason', 'Error de marcaje en caja (prueba)');
          await Promise.all([
            page.waitForResponse((r) => r.url().includes('/cancel') && r.ok()),
            page.locator('#cancelForm button[type="submit"]').click(),
          ]);
          await page.waitForTimeout(800);
          await page.waitForLoadState('domcontentloaded');
        },
        { requireRehearsalSafe: true },
      );

      await j.step(
        'Tickets de caja: emite devolución (abono) y comprueba que una segunda devolución es rechazada',
        async () => {
          const refundBtn = page.locator('button[data-action="refund"]').last();
          await expect(refundBtn).toBeVisible({ timeout: 15_000 });
          const refundedTicketId = (await refundBtn.getAttribute('data-ticket')) || '';
          await refundBtn.click();
          await expect(page.locator('#refundModal')).toBeVisible({ timeout: 10_000 });
          await page.fill('#refundReason', 'Devolución solicitada por el cliente');
          await Promise.all([
            page.waitForResponse((r) => r.url().includes('/refund') && r.ok()),
            page.locator('#refundForm button[type="submit"]').click(),
          ]);
          await page.waitForTimeout(800);
          await page.waitForLoadState('domcontentloaded');

          // Verify 2nd refund is refused (button gone + API returns 400)
          if (refundedTicketId) {
            await expect(
              page.locator(`button[data-action="refund"][data-ticket="${refundedTicketId}"]`),
            ).toHaveCount(0);
            const secondStatus = await page.evaluate(
              async ({ id }) => {
                const csrf =
                  document.querySelector('meta[name="_csrf"]')?.getAttribute('content') || '';
                const csrfHeader =
                  document.querySelector('meta[name="_csrf_header"]')?.getAttribute('content') ||
                  'X-CSRF-TOKEN';
                const res = await fetch(`/counter/api/tickets/${encodeURIComponent(id)}/refund`, {
                  method: 'POST',
                  headers: { 'Content-Type': 'application/json', [csrfHeader]: csrf },
                  body: JSON.stringify({ reason: 'Intento duplicado' }),
                });
                return res.status;
              },
              { id: refundedTicketId },
            );
            expect(secondStatus).toBe(400);
          }
        },
        { requireRehearsalSafe: true },
      );

      await j.step(
        'Tickets de caja: corrige datos del cliente con motivo y verifica que la factura original ya no admite otra corrección',
        async () => {
          const correctBtn = page.locator('button[data-action="correct"]').first();
          await expect(correctBtn).toBeVisible({ timeout: 15_000 });
          const origTicketId = (await correctBtn.getAttribute('data-ticket')) || '';
          await correctBtn.click();
          await expect(page.locator('#correctModal')).toBeVisible({ timeout: 10_000 });
          await page.fill('#cor-name', `${fixture.businessCustomer.name} (Corregido)`);
          const reasonSelect = page.locator('#correctReason');
          await reasonSelect.selectOption({ index: 1 });
          await Promise.all([
            page.waitForResponse((r) => r.url().includes('/correct-recipient') && r.ok()),
            page.locator('#correctForm button[type="submit"]').click(),
          ]);
          await page.waitForTimeout(800);
          await page.waitForLoadState('domcontentloaded');

          if (origTicketId) {
            await expect(
              page.locator(`button[data-action="correct"][data-ticket="${origTicketId}"]`),
            ).toHaveCount(0);
            const secondStatus = await page.evaluate(
              async ({ id, cust }) => {
                const csrf =
                  document.querySelector('meta[name="_csrf"]')?.getAttribute('content') || '';
                const csrfHeader =
                  document.querySelector('meta[name="_csrf_header"]')?.getAttribute('content') ||
                  'X-CSRF-TOKEN';
                const res = await fetch(`/counter/api/tickets/${encodeURIComponent(id)}/correct-recipient`, {
                  method: 'POST',
                  headers: { 'Content-Type': 'application/json', [csrfHeader]: csrf },
                  body: JSON.stringify({
                    name: `${cust.name} (2º intento)`,
                    taxId: cust.taxId,
                    country: cust.country,
                    address: cust.address,
                    reasonCode: 'TYPO',
                  }),
                });
                return res.status;
              },
              { id: origTicketId, cust: fixture.businessCustomer },
            );
            expect(secondStatus).toBe(400);
          }
        },
        { requireRehearsalSafe: true },
      );

      await j.step(
        'Revisa el panel «Tickets y VERI*FACTU» con los registros encadenados y su estado',
        async () => {
          await page.goto(
            `${cfg.prodUrl}/owner/console?view=tickets&location=${encodeURIComponent(st.tenantId)}`,
            { waitUntil: 'domcontentloaded' },
          );
          await expect(page.locator('section.verifactu-panel[aria-labelledby="verifactu-title"]')).toBeVisible({
            timeout: 15_000,
          });
          await expect(page.locator('.verifactu-stats')).toBeVisible({ timeout: 15_000 });
        },
        { requireRehearsalSafe: true },
      );

      updateShowcaseState(cfg, showcaseId, { operatedProduction: true });
      await j.endChapter(testInfo);
    });
  }
});
