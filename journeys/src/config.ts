import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { isLocalUrl } from './safety.js';

export type TargetName = 'local' | 'rehearsal';
export type ShowcaseId = 'demo-kebab' | 'demo-cafe' | 'demo-restaurante';

export const REQUIRED_NON_LOCAL_CREDENTIAL_VARS = [
  'FASTBITE_OWNER_PASSWORD',
  'FASTBITE_STAFF_PASSWORD',
  'FASTBITE_ADMIN_USERNAME',
  'FASTBITE_ADMIN_PASSWORD',
] as const;

export class MissingCredentialsError extends Error {
  readonly missingVars: readonly string[];

  constructor(missingVars: string[], targetLabel: string) {
    super(
      `SAFETY STOP: Missing required credentials for non-local target (${targetLabel}): ${missingVars.join(', ')}. ` +
        `Built-in default passwords are only allowed on local targets. ` +
        `Set ${missingVars.join(', ')} in journeys/.env or the environment before running.`,
    );
    this.name = 'MissingCredentialsError';
    this.missingVars = missingVars;
  }
}

export const ALL_SHOWCASES: readonly ShowcaseId[] = [
  'demo-kebab',
  'demo-cafe',
  'demo-restaurante',
] as const;

export interface JourneyConfig {
  target: TargetName;
  prodUrl: string;
  sandboxUrl: string;
  mailpitUrl: string;
  digitalSignMockUrl: string;
  showcases: ShowcaseId[];
  runId: string;
  outDir: string;
  teach: boolean;
  record: boolean;
  keep: boolean;
  slowMo: number;
  ownerPassword: string;
  ownerEmailTemplate: string;
  staffPassword: string;
  adminUsername: string;
  adminPassword: string;
  adminEmail: string;
  stripeTestCard: string;
  stripeTestExpiry: string;
  stripeTestCvc: string;
}

const __dirname = path.dirname(fileURLToPath(import.meta.url));
export const JOURNEYS_ROOT = path.resolve(__dirname, '..');

let envLoaded = false;

/**
 * Loads journeys/.env if present without overriding already-set process.env values.
 * Never logs any loaded values.
 */
export function loadDotEnv(): void {
  if (envLoaded) return;
  envLoaded = true;
  const envPath = path.join(JOURNEYS_ROOT, '.env');
  if (!fs.existsSync(envPath)) return;
  const lines = fs.readFileSync(envPath, 'utf8').split(/\r?\n/);
  for (const raw of lines) {
    const line = raw.trim();
    if (!line || line.startsWith('#')) continue;
    const eq = line.indexOf('=');
    if (eq <= 0) continue;
    const key = line.slice(0, eq).trim();
    let val = line.slice(eq + 1).trim();
    if ((val.startsWith('"') && val.endsWith('"')) || (val.startsWith("'") && val.endsWith("'"))) {
      val = val.slice(1, -1);
    }
    if (process.env[key] === undefined || process.env[key] === '') {
      process.env[key] = val;
    }
  }
}

function isTruthy(val: string | undefined): boolean {
  if (!val) return false;
  return ['1', 'true', 'yes', 'on'].includes(val.trim().toLowerCase());
}

function stripTrailingSlash(url: string): string {
  return url.replace(/\/+$/, '');
}

export function resolveShowcases(raw?: string): ShowcaseId[] {
  const val = (raw ?? process.env.FASTBITE_SHOWCASE ?? 'all').trim().toLowerCase();
  if (!val || val === 'all') return [...ALL_SHOWCASES];
  const parts = val.split(',').map((s) => s.trim()).filter(Boolean);
  const valid: ShowcaseId[] = [];
  for (const p of parts) {
    if ((ALL_SHOWCASES as readonly string[]).includes(p)) {
      valid.push(p as ShowcaseId);
    } else {
      throw new Error(`Unknown showcase "${p}". Valid values: ${ALL_SHOWCASES.join(', ')}, all`);
    }
  }
  return valid;
}

export function getConfig(targetOverride?: TargetName): JourneyConfig {
  loadDotEnv();
  const rawTarget = (targetOverride ?? process.env.FASTBITE_TARGET ?? 'local').trim().toLowerCase();
  const target: TargetName = rawTarget === 'local' ? 'local' : 'rehearsal';

  const defaultProd =
    target === 'rehearsal'
      ? 'https://fastbite.brasatech.es'
      : `http://fastbite.localhost:${process.env.FASTBITE_PROXY_PORT || '8088'}`;
  const defaultSandbox =
    target === 'rehearsal'
      ? 'https://sandbox.fastbite.brasatech.es'
      : `http://sandbox.fastbite.localhost:${process.env.FASTBITE_PROXY_PORT || '8088'}`;
  const defaultMailpit = `http://127.0.0.1:${process.env.FASTBITE_MAIL_UI_PORT || '8027'}`;
  const defaultDsMock = `http://127.0.0.1:${process.env.FASTBITE_DIGITALSIGN_MOCK_PORT || '8099'}`;

  const prodUrl = stripTrailingSlash(process.env.FASTBITE_PROD_URL || defaultProd);
  const sandboxUrl = stripTrailingSlash(process.env.FASTBITE_SANDBOX_URL || defaultSandbox);

  const isStrictlyLocal = rawTarget === 'local' && isLocalUrl(prodUrl) && isLocalUrl(sandboxUrl);

  const envVal = (name: string): string => (process.env[name] ?? '').trim();
  const rawOwnerPassword = envVal('FASTBITE_OWNER_PASSWORD');
  const rawStaffPassword = envVal('FASTBITE_STAFF_PASSWORD');
  const rawAdminUsername = envVal('FASTBITE_ADMIN_USERNAME');
  const rawAdminPassword = envVal('FASTBITE_ADMIN_PASSWORD');

  if (!isStrictlyLocal) {
    const missing: string[] = [];
    if (!rawOwnerPassword) missing.push('FASTBITE_OWNER_PASSWORD');
    if (!rawStaffPassword) missing.push('FASTBITE_STAFF_PASSWORD');
    if (!rawAdminUsername) missing.push('FASTBITE_ADMIN_USERNAME');
    if (!rawAdminPassword) missing.push('FASTBITE_ADMIN_PASSWORD');
    if (missing.length > 0) {
      throw new MissingCredentialsError(missing, rawTarget === 'local' ? prodUrl : rawTarget);
    }
  }

  const runId = (process.env.FASTBITE_RUN_ID || 'local1').replace(/[^a-zA-Z0-9]/g, '').toLowerCase();
  const timestamp = process.env.FASTBITE_RUN_STAMP || `${target}-${runId}`;
  const outDir = process.env.FASTBITE_OUT_DIR
    ? path.resolve(process.env.FASTBITE_OUT_DIR)
    : path.join(JOURNEYS_ROOT, 'out', timestamp);

  const teach = isTruthy(process.env.FASTBITE_TEACH);
  const record = isTruthy(process.env.FASTBITE_RECORD);
  const keep = isTruthy(process.env.FASTBITE_KEEP);
  const slowMo = Number(process.env.FASTBITE_SLOW_MO || (teach ? '450' : '0')) || 0;

  return {
    target,
    prodUrl,
    sandboxUrl,
    mailpitUrl: stripTrailingSlash(process.env.FASTBITE_MAILPIT_URL || defaultMailpit),
    digitalSignMockUrl: stripTrailingSlash(process.env.FASTBITE_DIGITALSIGN_MOCK_URL || defaultDsMock),
    showcases: resolveShowcases(),
    runId,
    outDir,
    teach,
    record,
    keep,
    slowMo,
    ownerPassword: isStrictlyLocal ? rawOwnerPassword || 'FastBiteDemo2026!' : rawOwnerPassword,
    ownerEmailTemplate: process.env.FASTBITE_OWNER_EMAIL || '',
    staffPassword: isStrictlyLocal ? rawStaffPassword || 'StaffDemo2026!' : rawStaffPassword,
    adminUsername: isStrictlyLocal ? rawAdminUsername || 'demo-admin' : rawAdminUsername,
    adminPassword: isStrictlyLocal ? rawAdminPassword || 'AdminDemo2026!' : rawAdminPassword,
    adminEmail: process.env.FASTBITE_ADMIN_EMAIL || 'demo-admin@demo.fastbite.local',
    stripeTestCard: process.env.FASTBITE_STRIPE_TEST_CARD || '',
    stripeTestExpiry: process.env.FASTBITE_STRIPE_TEST_EXPIRY || '',
    stripeTestCvc: process.env.FASTBITE_STRIPE_TEST_CVC || '',
  };
}

/**
 * Derives deterministic demo owner email for a showcase.
 * On rehearsal, if FASTBITE_OWNER_EMAIL is set (e.g. "ricardo@example.com"),
 * inserts a +tag ("ricardo+demo-kebab-abc@example.com") so all showcases land in one inbox.
 */
export function showcaseEmail(cfg: JourneyConfig, username: string): string {
  if (cfg.ownerEmailTemplate && cfg.ownerEmailTemplate.includes('@')) {
    const [localPart, domain] = cfg.ownerEmailTemplate.split('@');
    const cleanTag = username.replace(/[^a-zA-Z0-9-]/g, '');
    return `${localPart}+${cleanTag}@${domain}`;
  }
  return `${username}@demo.fastbite.local`;
}
