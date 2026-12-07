# FastBite Playwright Journeys (J81)

Guided, replayable end-to-end journeys covering the full FastBite restaurant lifecycle — from public pages and owner signup through sandbox setup, promotion to production, VERI\*FACTU authorisation, daily operations, billing, platform administration, backups, extra tools, and location/account teardown.

Designed both as an automated regression suite against the local Docker Compose stack and as a live training / tutorial generator (`--teach` and `--record`) against local or J79 rehearsal servers.

---

## 1. Setup

```bash
cd journeys
npm install
npx playwright install chromium
cp .env.example .env   # optional for local; required for rehearsal credentials
```

> **Never commit `journeys/.env`**, and never put live Stripe keys or live AEAT/Digital Sign credentials in it.

---

## 2. Hard Safety Rules (Enforced in Code — No Override Flag)

1. **Non-local rehearsal guard (`src/safety.ts` -> `assertRehearsalSafe`)**:
   - Before **any** step on a non-local target (`rehearsal` or any non-`localhost` URL) that creates a ticket, sends a VERI\*FACTU record, or takes payment, the suite inspects the current page for the server's **J79 rehearsal mode signal**:
     - `.fb-rehearsal-banner` displaying `MODO PRUEBAS` / `TEST MODE` / `MODO DE TESTES`, or
     - `.workspace-environment--rehearsal` displaying `Modo pruebas` / `Test mode`, or
     - `.rehearsal-mark` displaying `SIN VALIDEZ FISCAL` / `NO FISCAL VALIDITY`.
   - If the signal is missing or hidden, the suite throws `RehearsalSafetyError` and stops immediately. **There is intentionally no flag or environment variable to override this check.**
   - After go-live, only sandbox and read-only tours may run against real servers.
2. **Stripe test mode guard (`src/safety.ts` -> `assertStripeTestMode`)**:
   - Refuses to continue if any live publishable key (`pk_live_*`) is detected or if a Stripe Checkout / Portal page lacks a `TEST MODE` / `cs_test_` / `pk_test_` marker.
   - Test card numbers come only from `journeys/.env` / environment variables and are never printed or committed.
3. **No built-in passwords on non-local targets (`src/config.ts` -> `getConfig`)**:
   - Built-in demo passwords (`FastBiteDemo2026!`, `StaffDemo2026!`, `AdminDemo2026!`) and default `demo-admin` apply to `local` targets (localhost URLs) **only**.
   - On any non-local target (`rehearsal` or any non-localhost URL), if any of `FASTBITE_OWNER_PASSWORD`, `FASTBITE_STAFF_PASSWORD`, `FASTBITE_ADMIN_USERNAME`, or `FASTBITE_ADMIN_PASSWORD` is missing or blank, the suite throws `MissingCredentialsError` and stops **before the first request**, naming only the missing variable(s) (never any secret value).
4. **No passwords in `state.json` or gallery; do not share raw `out/` from rehearsal runs**:
   - `out/<run>/state.json` never writes owner, staff, or admin passwords — credentials are read from `config` at runtime.
   - All password inputs are masked (`type="password"`) and step captions never interpolate passwords (and redact them defensively), so the gallery (`index.html` + `chapters/**/*.png` screenshots) does not expose clear-text passwords.
   - **Important:** Playwright traces (`trace.zip`) and videos (`video.webm`) capture typed keystrokes and DOM snapshots. **Never share `out/<run>/` as-is from a `rehearsal` run** — only the gallery (`index.html` + PNGs, excluding `trace.zip` and `video.webm`) is the shareable part.
5. **Clear demo naming & automatic cleanup**:
   - Showcases are created as **Demo Kebab** (`demokebab*`), **Demo Café** (`democafe*`), and **Demo Restaurante** (`demorest*`) under `demo-*` owner usernames.
   - Chapter 12 closes/deletes what the run created unless `--keep` (`FASTBITE_KEEP=1`) is passed.

Run the safety unit tests anytime:

```bash
npm run test:safety
```

---

## 3. Commands

### Direct Playwright commands

```bash
# Run the full 12-chapter lifecycle for all 3 showcases against local compose
npx playwright test --project local

# Run a single chapter on its own (auto-bootstraps prerequisites if needed)
npx playwright test --project local tests/07-operate-production.spec.ts

# Run the safety guard unit tests
npx playwright test --project unit
```

### Friendly CLI wrapper (`npm run journey`)

```bash
# Full local run (all 3 showcases, headless, auto-cleanup)
npm run journey -- --target local

# Single showcase on local
npm run journey -- --target local --showcase demo-kebab

# Record videos, Playwright traces, step screenshots, and build index.html tutorial gallery
npm run journey -- --target local --record

# Live training mode (headed, slowMo, floating Spanish caption overlay, pause between chapters)
npm run journey -- --target local --showcase demo-restaurante --teach

# Keep created showcase restaurants at the end (skip Chapter 12 cleanup)
npm run journey -- --target local --keep

# Rehearsal server run (ALWAYS headed; pauses for human email verification & Digital Sign)
npm run journey -- --target rehearsal --showcase demo-kebab --teach --record

# Rebuild gallery from an existing output folder
npm run build-gallery -- out/local-20261207-160000
```

---

## 4. Targets & Modes

| Target / Mode | Description |
| --- | --- |
| `--target local` / `--project local` | Runs against local Docker Compose (`production` + `sandbox` + `mailpit` + `digital-sign-mock`). Email verification and Digital Sign signing are fully automatic. |
| `--target rehearsal` / `--project rehearsal` | Runs **headed** against `https://fastbite.brasatech.es` and `https://sandbox.fastbite.brasatech.es`. Human steps (checking real email, signing Digital Sign) show a prominent Spanish prompt and pause via `page.pause()`. |
| `--teach` (`FASTBITE_TEACH=1`) | Headed browser, `slowMo` (default 450 ms), floating Spanish caption overlay at the bottom of each page, and pause at the end of every chapter for live demos/training. |
| `--record` (`FASTBITE_RECORD=1`) | Captures one `.webm` video per chapter, Playwright traces, and a PNG screenshot per step into `journeys/out/<target>-<timestamp>/`, then builds a self-contained `index.html` tutorial gallery (relative links, opens directly from disk). |
| `--keep` (`FASTBITE_KEEP=1`) | Skips Chapter 12 teardown so the showcase restaurants remain available for live demos. |

---

## 5. Environment Variables

See `.env.example` for the full template:

| Variable | Purpose |
| --- | --- |
| `FASTBITE_PROD_URL` | Production base URL (default: `http://fastbite.localhost:<FASTBITE_PROXY_PORT\|8088>` on `local`, `https://fastbite.brasatech.es` on `rehearsal`) |
| `FASTBITE_SANDBOX_URL` | Sandbox base URL (default: `http://sandbox.fastbite.localhost:<FASTBITE_PROXY_PORT\|8088>` on `local`, `https://sandbox.fastbite.brasatech.es` on `rehearsal`) |
| `FASTBITE_PROXY_PORT` | Local compose nginx proxy port (default: `8088`) |
| `FASTBITE_MAIL_UI_PORT` | Local Mailpit HTTP UI/API port (default: `8027`) |
| `FASTBITE_MAILPIT_URL` | Explicit Mailpit URL override |
| `FASTBITE_DIGITALSIGN_MOCK_PORT` | Local Digital Sign mock port (default: `8099`) |
| `FASTBITE_SHOWCASE` | `all` (default) or comma-separated subset of `demo-kebab`, `demo-cafe`, `demo-restaurante` |
| `FASTBITE_RUN_ID` | Alphanumeric suffix appended to slugs/usernames (auto-generated per run for idempotency) |
| `FASTBITE_OWNER_PASSWORD` | Password used for demo owner accounts (min 10 chars; **required on non-local targets**) |
| `FASTBITE_OWNER_EMAIL` | Real email address on `rehearsal` (supports `+tag` aliases) |
| `FASTBITE_STAFF_PASSWORD` | Password used for demo staff accounts (min 10 chars; **required on non-local targets**) |
| `FASTBITE_ADMIN_USERNAME` | Platform admin username (must be in server's `FASTBITE_PLATFORM_ADMINS`; **required on non-local targets**) |
| `FASTBITE_ADMIN_PASSWORD` | Platform admin password (**required on non-local targets**) |
| `FASTBITE_ADMIN_EMAIL` | Platform admin email (for auto-signup on fresh local compose stack) |
| `FASTBITE_STRIPE_TEST_CARD` | Optional Stripe test card number (test mode only) |
| `FASTBITE_STRIPE_TEST_EXPIRY` | Optional Stripe test card expiry |
| `FASTBITE_STRIPE_TEST_CVC` | Optional Stripe test card CVC |
| `FASTBITE_TEACH` | `1` to enable `--teach` mode |
| `FASTBITE_RECORD` | `1` to enable `--record` mode |
| `FASTBITE_KEEP` | `1` to enable `--keep` mode |
| `FASTBITE_SLOW_MO` | Slow-motion delay in ms (default `450` in `--teach`, `0` otherwise) |

---

## 6. Chapters (in Lifecycle Order)

1. `01-public-legal.spec.ts` — Home, Terms, Privacy, Notice, Cookies, VERI\*FACTU Software Declaration, Signup page.
2. `02-owner-signup.spec.ts` — Owner signup, terms checkbox, marketing opt-in, email verification (Mailpit / human pause).
3. `03-owner-workspace.spec.ts` — Global theme, extra location, per-location service/cash-float/theme, fiscal profile.
4. `04-sandbox-setup.spec.ts` — Sandbox SSO, build menu from JSON fixture (customizations, VAT prices, allergens, 86 unavailable toggle, categories, tables), staff (without & with email), end-to-end practice order.
5. `05-promote-to-production.spec.ts` — Production–sandbox link, one-click promote preview + confirm, verify promoted menu.
6. `06-verifactu-authorization.spec.ts` — VERI\*FACTU Anexo I authorisation (Digital Sign mock / human pause), location open, trial start.
7. `07-operate-production.spec.ts` — Guest Table QR order, Kitchen Display/Dashboard, Counter quick sales, pay-at-pickup takeaway, cancel unpaid order, domestic & foreign EU VAT full invoices, cancel ticket, refund (+ 2nd refund refused), "Corregir cliente" (+ 2nd on original refused), Tickets & VERI\*FACTU panel.
8. `08-billing.spec.ts` — Billing overview, trial status, plan switch preview, Stripe test checkout guard (when configured).
9. `09-platform-admin.spec.ts` — `/owner/platform`: plans (J76/J78), directory search, delete on behalf + undo, exceptions create + remove, trials, invoices, jobs, audit.
10. `10-backup-export.spec.ts` — Download full backup ZIP, verify ZIP structure, backup-preview upload, export sandbox production bundle ZIP.
11. `11-extra-features.spec.ts` — Printable Table QR codes, public Allergen Chart, End-of-Day Report, Cash Check modal, Catalog Translations editor, Guest Privacy Notice.
12. `12-close-delete-undo.spec.ts` — Delete & undo non-fiscal location, close fiscal location, delete & undo demo owner account via Platform Admin (skipped with `--keep`).
