import { expect, type Page } from '@playwright/test';
import type { JourneyConfig, ShowcaseId } from './config.js';
import { loadShowcaseFixture, type ShowcaseFixture } from './fixtures.js';
import type { JourneyRecorder } from './journey.js';
import { MailpitClient } from './mailpit.js';
import {
  getShowcaseState,
  loadOrInitState,
  markAdminReady,
  updateShowcaseState,
  type ShowcaseRuntimeState,
} from './state.js';

export async function ownerLogout(page: Page, cfg: JourneyConfig): Promise<void> {
  await page.context().clearCookies();
  await page.goto(`${cfg.prodUrl}/login`, { waitUntil: 'domcontentloaded' });
}

export async function ownerLogin(
  page: Page,
  cfg: JourneyConfig,
  username: string,
  password: string,
): Promise<void> {
  await page.context().clearCookies();
  await page.goto(`${cfg.prodUrl}/login`, { waitUntil: 'domcontentloaded' });
  await page.fill('#username', username);
  await page.fill('#password', password);
  await Promise.all([
    page.waitForURL((u) => !u.pathname.endsWith('/login'), { timeout: 25_000 }),
    page.locator('form button[type="submit"]').click(),
  ]);
}

export async function staffLogin(
  page: Page,
  baseUrl: string,
  tenantId: string,
  username: string,
  password: string,
): Promise<void> {
  await page.context().clearCookies();
  await page.goto(`${baseUrl}/${tenantId}/login`, { waitUntil: 'domcontentloaded' });
  await page.fill('#username', username);
  await page.fill('#password', password);
  await Promise.all([
    page.waitForURL((u) => !u.pathname.endsWith('/login'), { timeout: 25_000 }),
    page.locator('form button[type="submit"]').click(),
  ]);
}

export async function openSandboxViaSso(
  page: Page,
  cfg: JourneyConfig,
  tenantId: string,
): Promise<void> {
  await page.goto(`${cfg.prodUrl}/owner/sandbox?location=${encodeURIComponent(tenantId)}`, {
    waitUntil: 'domcontentloaded',
    timeout: 30_000,
  });
  await page.waitForURL((u) => u.origin === new URL(cfg.sandboxUrl).origin, { timeout: 30_000 });
}

export async function dismissFbModalIfPresent(page: Page): Promise<void> {
  // FastBite uses custom fbNotice / fbConfirm dialogs occasionally
  const okBtn = page.locator('dialog[open] button.primary, dialog[open] button[data-confirm], dialog[open] button:has-text("Aceptar"), dialog[open] button:has-text("OK"), dialog[open] button:has-text("Confirmar")').first();
  if ((await okBtn.count()) > 0 && (await okBtn.isVisible().catch(() => false))) {
    await okBtn.click().catch(() => undefined);
  }
}

export async function ensureOwnerSignedUpAndVerified(
  page: Page,
  cfg: JourneyConfig,
  showcaseId: ShowcaseId,
  recorder?: JourneyRecorder,
): Promise<ShowcaseRuntimeState> {
  let st = getShowcaseState(cfg, showcaseId);
  if (st.signedUp && st.verified) {
    return st;
  }

  const fixture = loadShowcaseFixture(showcaseId);
  const sinceIso = new Date().toISOString();

  const doSignup = async () => {
    await page.context().clearCookies();
    await page.goto(`${cfg.prodUrl}/signup`, { waitUntil: 'domcontentloaded' });
    const restaurantRadio = page.locator('input[name="plan"][value="RESTAURANT"]');
    if ((await restaurantRadio.count()) > 0) {
      await restaurantRadio.check();
    }
    await page.fill('#tenantId', st.tenantId);
    await page.fill('#fullName', `Propietario ${fixture.tradeName}`);
    await page.fill('#email', st.email);
    await page.fill('#username', st.username);
    await page.fill('#password', cfg.ownerPassword);
    await page.locator('input[name="acceptTerms"]').check();
    const marketingBox = page.locator('input[name="marketing"]');
    if ((await marketingBox.count()) > 0) {
      await marketingBox.check();
    }
    await Promise.all([
      page.waitForURL((u) => u.pathname.includes('/signup/check-email') || u.pathname.includes('/owner/console'), {
        timeout: 25_000,
      }),
      page.locator('form button[type="submit"]').click(),
    ]);
  };

  if (recorder) {
    await recorder.step(
      `Rellena el registro de «${fixture.tradeName}», acepta las condiciones y activa comunicaciones opcionales`,
      doSignup,
    );
  } else {
    await doSignup();
  }

  st = updateShowcaseState(cfg, showcaseId, { signedUp: true });

  const doVerify = async () => {
    if (cfg.target === 'local') {
      const mailpit = new MailpitClient(cfg.mailpitUrl);
      const msg = await mailpit.waitForEmail(st.email, { sinceIso, timeoutMs: 25_000 });
      const verifyUrl = mailpit.extractLink(msg, /https?:\/\/[^\s"'<>]+\/verify-email\?token=[^\s"'<>]+/i);
      await page.goto(verifyUrl, { waitUntil: 'domcontentloaded' });
      await expect(page).toHaveURL(/\/(login|owner\/console)/, { timeout: 20_000 });
    } else if (recorder) {
      await recorder.humanPause(
        `Verifica el correo de ${st.email}`,
        'Abre tu bandeja de entrada, haz clic en el enlace de verificación y pulsa Resume.',
      );
    }
  };

  if (recorder) {
    await recorder.step(`Verifica el correo electrónico del propietario (${st.email})`, doVerify);
  } else {
    await doVerify();
  }

  st = updateShowcaseState(cfg, showcaseId, { verified: true });
  return st;
}

export async function fillFiscalProfile(
  page: Page,
  cfg: JourneyConfig,
  tenantId: string,
  fixture: ShowcaseFixture,
  nif: string,
): Promise<void> {
  await page.goto(`${cfg.prodUrl}/owner/console?view=tickets&location=${encodeURIComponent(tenantId)}`, {
    waitUntil: 'domcontentloaded',
  });
  const form = page.locator('#legal-form');
  await expect(form).toBeVisible({ timeout: 20_000 });
  await form.locator('[name="taxId"]').fill(nif);
  await form.locator('[name="legalName"]').fill(fixture.legalName);
  const tradeNameInput = form.locator('[name="tradeName"]');
  if ((await tradeNameInput.count()) > 0) {
    await tradeNameInput.fill(fixture.tradeName);
  }
  await form.locator('[name="addressLine"]').fill(fixture.addressLine);
  await form.locator('[name="postalCode"]').fill(fixture.postalCode);
  await form.locator('[name="city"]').fill(fixture.city);
  const provinceSelect = form.locator('[name="province"]');
  if ((await provinceSelect.count()) > 0) {
    await provinceSelect.selectOption({ label: fixture.province }).catch(async () => {
      await provinceSelect.selectOption({ index: 1 });
    });
  }
  const phoneInput = form.locator('[name="phone"]');
  if ((await phoneInput.count()) > 0) {
    await phoneInput.fill(fixture.phone);
  }
  const seriesInput = form.locator('[name="seriesPrefix"]');
  if ((await seriesInput.count()) > 0) {
    await seriesInput.fill(fixture.seriesPrefix);
  }
  const vatRadio = form.locator(`input[name="defaultVatRate"][value="${fixture.defaultVatRate}"]`);
  if ((await vatRadio.count()) > 0) {
    await vatRadio.check();
  }
  await Promise.all([
    page.waitForResponse((r) => r.url().includes(`/owner/workspace/${tenantId}/legal`) && r.request().method() === 'POST'),
    form.locator('button:not([type="button"])').first().click(),
  ]);
  await page.waitForLoadState('networkidle').catch(() => undefined);
}

export async function ensurePlatformAdminSignedIn(page: Page, cfg: JourneyConfig): Promise<void> {
  const state = loadOrInitState(cfg);

  // First try logging in directly (works on Run 2+, and on rehearsal where admin already exists)
  await page.context().clearCookies();
  await page.goto(`${cfg.prodUrl}/login`, { waitUntil: 'domcontentloaded' });
  await page.fill('#username', cfg.adminUsername);
  await page.fill('#password', cfg.adminPassword);
  await page.locator('form button[type="submit"]').click();
  await page.waitForLoadState('domcontentloaded');

  if (!page.url().includes('/login')) {
    markAdminReady(cfg, true);
    return;
  }

  if (cfg.target !== 'local') {
    throw new Error(
      `Platform admin "${cfg.adminUsername}" could not sign in on ${cfg.prodUrl}. ` +
        `Check FASTBITE_ADMIN_USERNAME / FASTBITE_ADMIN_PASSWORD in journeys/.env.`,
    );
  }

  // On fresh local compose stack, sign up the platform admin owner account and verify via Mailpit
  const sinceIso = new Date().toISOString();
  const adminTenant = `adminhq${cfg.runId}`;
  await page.goto(`${cfg.prodUrl}/signup`, { waitUntil: 'domcontentloaded' });
  const freeRadio = page.locator('input[name="plan"][value="FREE"]');
  if ((await freeRadio.count()) > 0) {
    await freeRadio.check();
  }
  await page.fill('#tenantId', adminTenant);
  await page.fill('#fullName', 'Administrador Plataforma');
  await page.fill('#email', cfg.adminEmail);
  await page.fill('#username', cfg.adminUsername);
  await page.fill('#password', cfg.adminPassword);
  await page.locator('input[name="acceptTerms"]').check();
  await Promise.all([
    page.waitForURL((u) => u.pathname.includes('/signup/check-email') || u.pathname.includes('/owner/console'), {
      timeout: 25_000,
    }),
    page.locator('form button[type="submit"]').click(),
  ]);

  const mailpit = new MailpitClient(cfg.mailpitUrl);
  const msg = await mailpit.waitForEmail(cfg.adminEmail, { sinceIso, timeoutMs: 25_000 });
  const verifyUrl = mailpit.extractLink(msg, /https?:\/\/[^\s"'<>]+\/verify-email\?token=[^\s"'<>]+/i);
  await page.goto(verifyUrl, { waitUntil: 'domcontentloaded' });

  await ownerLogin(page, cfg, cfg.adminUsername, cfg.adminPassword);
  if (!state.adminReady) {
    markAdminReady(cfg, true);
  }
}

export async function ensureWorkspaceAndFiscalReady(
  page: Page,
  cfg: JourneyConfig,
  showcaseId: ShowcaseId,
): Promise<ShowcaseRuntimeState> {
  const st = await ensureOwnerSignedUpAndVerified(page, cfg, showcaseId);
  if (st.workspaceConfigured) return st;
  const fixture = loadShowcaseFixture(showcaseId);
  await ownerLogin(page, cfg, st.username, cfg.ownerPassword);
  await fillFiscalProfile(page, cfg, st.tenantId, fixture, st.nif);
  return updateShowcaseState(cfg, showcaseId, { workspaceConfigured: true });
}

export async function ensureCounterPaymentModesEnabled(
  page: Page,
  baseUrl: string,
  tenantId: string,
): Promise<void> {
  await page.goto(`${baseUrl}/${tenantId}/backoffice`, { waitUntil: 'domcontentloaded' });
  await page.locator('#nav-payment').click();
  await expect(page.locator('#payment-section')).toBeVisible({ timeout: 10_000 });
  // Wait for payment-config-container to finish loading
  await expect(page.locator('#payment-config-container')).not.toBeEmpty({ timeout: 10_000 });

  const existingCard = page.locator('#payment-config-container .bo-payment-card').first();
  if ((await existingCard.count()) > 0) {
    await existingCard.click();
  } else {
    const newBtn = page.locator('#payment-config-container button').first();
    await expect(newBtn).toBeVisible({ timeout: 10_000 });
    await newBtn.click();
  }

  const cashBox = page.locator('#mode-cash');
  await expect(cashBox).toBeVisible({ timeout: 10_000 });
  const idInput = page.locator('#payment-config-id');
  if ((await idInput.count()) > 0 && !(await idInput.isEditable().catch(() => false)) === false) {
    const curVal = await idInput.inputValue().catch(() => '');
    if (!curVal || curVal === 'new') {
      await idInput.fill('default');
    }
  }
  await cashBox.check();
  await page.locator('#mode-card').check();
  await Promise.all([
    page.waitForResponse((r) => r.url().includes('/api/backoffice/payment') && r.ok()),
    page.locator('#paymentConfigForm button[type="submit"], #payment-config-container button[type="submit"]').first().click(),
  ]);

  // Wait for payment design cards to re-render, then activate the design if it isn't active yet
  await expect(page.locator('#payment-config-container .bo-payment-card').first()).toBeVisible({
    timeout: 15_000,
  });
  const activeCard = page.locator('#payment-config-container .bo-payment-card.is-active');
  if ((await activeCard.count()) === 0) {
    const setDefaultBtn = page
      .locator('#payment-config-container button[onclick*="setPaymentConfigDefault"]')
      .first();
    await expect(setDefaultBtn).toBeVisible({ timeout: 10_000 });
    await Promise.all([
      page.waitForResponse((r) => r.url().includes('/api/backoffice/payment') && r.ok()),
      setDefaultBtn.click(),
    ]);
    await expect(activeCard.first()).toBeVisible({ timeout: 10_000 });
  }
}

export async function ensureVerifactuAuthorized(
  page: Page,
  cfg: JourneyConfig,
  showcaseId: ShowcaseId,
): Promise<ShowcaseRuntimeState> {
  const st = await ensureWorkspaceAndFiscalReady(page, cfg, showcaseId);
  if (st.verifactuAuthorized) return st;
  await ownerLogin(page, cfg, st.username, cfg.ownerPassword);
  await page.goto(`${cfg.prodUrl}/owner/console?view=tickets&location=${encodeURIComponent(st.tenantId)}`, {
    waitUntil: 'domcontentloaded',
  });
  const signForm = page.locator('[data-verifactu-sign-form]').first();
  if ((await signForm.count()) > 0) {
    await Promise.all([
      page.waitForLoadState('domcontentloaded'),
      signForm.locator('button[type="submit"]').click(),
    ]);
    if (cfg.target === 'local') {
      const cur = new URL(page.url());
      const mockOrigin = new URL(cfg.digitalSignMockUrl);
      if (cur.pathname.startsWith('/_mock/sign/') && cur.origin !== mockOrigin.origin) {
        await page.goto(`${mockOrigin.origin}${cur.pathname}${cur.search}`, {
          waitUntil: 'domcontentloaded',
        });
      }
      const mockBtn = page.locator('#mock-sign-btn');
      await expect(mockBtn).toBeVisible({ timeout: 20_000 });
      await Promise.all([
        page.waitForURL((u) => u.origin === new URL(cfg.prodUrl).origin, { timeout: 25_000 }),
        mockBtn.click(),
      ]);
    }
  }
  return updateShowcaseState(cfg, showcaseId, { verifactuAuthorized: true });
}
