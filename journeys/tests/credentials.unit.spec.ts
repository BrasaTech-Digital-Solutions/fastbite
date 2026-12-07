import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { expect, test } from '@playwright/test';
import {
  MissingCredentialsError,
  REQUIRED_NON_LOCAL_CREDENTIAL_VARS,
  getConfig,
  loadDotEnv,
} from '../src/config.js';
import {
  loadOrInitState,
  saveState,
  stateFilePath,
  updateShowcaseState,
} from '../src/state.js';

const MANAGED_ENV_KEYS = [
  'FASTBITE_TARGET',
  'FASTBITE_PROD_URL',
  'FASTBITE_SANDBOX_URL',
  'FASTBITE_OUT_DIR',
  'FASTBITE_RUN_ID',
  'FASTBITE_OWNER_PASSWORD',
  'FASTBITE_STAFF_PASSWORD',
  'FASTBITE_ADMIN_USERNAME',
  'FASTBITE_ADMIN_PASSWORD',
] as const;

const SAMPLE_NON_LOCAL_CREDS: Record<(typeof REQUIRED_NON_LOCAL_CREDENTIAL_VARS)[number], string> = {
  FASTBITE_OWNER_PASSWORD: 'Owner-Secret-Canary-9876!',
  FASTBITE_STAFF_PASSWORD: 'Staff-Secret-Canary-6543!',
  FASTBITE_ADMIN_USERNAME: 'rehearsal-ops-admin',
  FASTBITE_ADMIN_PASSWORD: 'Admin-Secret-Canary-3210!',
};

test.describe('Credentials & state safety guards (Part A & Part B)', () => {
  const savedEnv: Record<string, string | undefined> = {};

  test.beforeAll(() => {
    // Ensure .env loading has already run once so test-level env mutations are never overwritten.
    loadDotEnv();
  });

  test.beforeEach(() => {
    for (const k of MANAGED_ENV_KEYS) {
      savedEnv[k] = process.env[k];
      delete process.env[k];
    }
  });

  test.afterEach(() => {
    for (const k of MANAGED_ENV_KEYS) {
      if (savedEnv[k] === undefined) {
        delete process.env[k];
      } else {
        process.env[k] = savedEnv[k];
      }
    }
  });

  test('non-local target throws naming all 4 missing credential env vars when none are set', () => {
    let caught: unknown;
    try {
      getConfig('rehearsal');
    } catch (err) {
      caught = err;
    }

    expect(caught).toBeInstanceOf(MissingCredentialsError);
    const err = caught as MissingCredentialsError;
    for (const varName of REQUIRED_NON_LOCAL_CREDENTIAL_VARS) {
      expect(err.missingVars).toContain(varName);
      expect(err.message).toContain(varName);
    }
  });

  for (const omittedVar of REQUIRED_NON_LOCAL_CREDENTIAL_VARS) {
    test(`non-local target throws naming ${omittedVar} when missing and never leaks other secret values`, () => {
      for (const [k, v] of Object.entries(SAMPLE_NON_LOCAL_CREDS)) {
        if (k !== omittedVar) {
          process.env[k] = v;
        }
      }

      let caught: unknown;
      try {
        getConfig('rehearsal');
      } catch (err) {
        caught = err;
      }

      expect(caught).toBeInstanceOf(MissingCredentialsError);
      const err = caught as MissingCredentialsError;
      expect(err.missingVars).toEqual([omittedVar]);
      expect(err.message).toContain(omittedVar);

      // Must NEVER print any secret value in the error message
      for (const secretVal of Object.values(SAMPLE_NON_LOCAL_CREDS)) {
        expect(err.message).not.toContain(secretVal);
      }
    });
  }

  test('non-local target treats whitespace-only credential env vars as missing', () => {
    for (const [k, v] of Object.entries(SAMPLE_NON_LOCAL_CREDS)) {
      process.env[k] = v;
    }
    process.env.FASTBITE_STAFF_PASSWORD = '   \t  ';

    expect(() => getConfig('rehearsal')).toThrow(MissingCredentialsError);
    try {
      getConfig('rehearsal');
    } catch (err) {
      const e = err as MissingCredentialsError;
      expect(e.missingVars).toEqual(['FASTBITE_STAFF_PASSWORD']);
      expect(e.message).toContain('FASTBITE_STAFF_PASSWORD');
    }
  });

  test('local target pointing at a non-local URL also rejects built-in default passwords', () => {
    process.env.FASTBITE_PROD_URL = 'https://fastbite.brasatech.es';
    expect(() => getConfig('local')).toThrow(MissingCredentialsError);
  });

  test('non-local target with all 4 credential env vars provided succeeds without using defaults', () => {
    for (const [k, v] of Object.entries(SAMPLE_NON_LOCAL_CREDS)) {
      process.env[k] = v;
    }

    const cfg = getConfig('rehearsal');
    expect(cfg.target).toBe('rehearsal');
    expect(cfg.ownerPassword).toBe(SAMPLE_NON_LOCAL_CREDS.FASTBITE_OWNER_PASSWORD);
    expect(cfg.staffPassword).toBe(SAMPLE_NON_LOCAL_CREDS.FASTBITE_STAFF_PASSWORD);
    expect(cfg.adminUsername).toBe(SAMPLE_NON_LOCAL_CREDS.FASTBITE_ADMIN_USERNAME);
    expect(cfg.adminPassword).toBe(SAMPLE_NON_LOCAL_CREDS.FASTBITE_ADMIN_PASSWORD);

    expect(cfg.ownerPassword).not.toBe('FastBiteDemo2026!');
    expect(cfg.staffPassword).not.toBe('StaffDemo2026!');
    expect(cfg.adminUsername).not.toBe('demo-admin');
    expect(cfg.adminPassword).not.toBe('AdminDemo2026!');
  });

  test('local target still works with built-in default credentials when env vars are unset', () => {
    const cfg = getConfig('local');
    expect(cfg.target).toBe('local');
    expect(cfg.ownerPassword).toBe('FastBiteDemo2026!');
    expect(cfg.staffPassword).toBe('StaffDemo2026!');
    expect(cfg.adminUsername).toBe('demo-admin');
    expect(cfg.adminPassword).toBe('AdminDemo2026!');
  });

  test('state.json on a non-local target contains zero password values or password keys', () => {
    const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'fastbite-state-test-'));
    try {
      for (const [k, v] of Object.entries(SAMPLE_NON_LOCAL_CREDS)) {
        process.env[k] = v;
      }
      process.env.FASTBITE_OUT_DIR = tmpDir;
      process.env.FASTBITE_RUN_ID = 'unit1';

      const cfg = getConfig('rehearsal');
      const state = loadOrInitState(cfg);
      updateShowcaseState(cfg, 'demo-kebab', { signedUp: true, verified: true });

      // Even if a caller forces a password property before saveState, it must be stripped
      const poisoned = JSON.parse(JSON.stringify(state));
      poisoned.showcases['demo-cafe'].password = cfg.ownerPassword;
      saveState(cfg, poisoned);

      const filePath = stateFilePath(cfg);
      expect(fs.existsSync(filePath)).toBe(true);
      const raw = fs.readFileSync(filePath, 'utf8');

      expect(raw).not.toContain(cfg.ownerPassword);
      expect(raw).not.toContain(cfg.staffPassword);
      expect(raw).not.toContain(cfg.adminPassword);

      const parsed = JSON.parse(raw) as { showcases: Record<string, Record<string, unknown>> };
      for (const entry of Object.values(parsed.showcases)) {
        expect(entry).not.toHaveProperty('password');
      }
    } finally {
      fs.rmSync(tmpDir, { recursive: true, force: true });
    }
  });
});
