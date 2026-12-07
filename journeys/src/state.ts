import fs from 'node:fs';
import path from 'node:path';
import type { JourneyConfig, ShowcaseId } from './config.js';
import { showcaseEmail } from './config.js';
import { generateValidSpanishNif } from './nif.js';

export interface ShowcaseRuntimeState {
  showcaseId: ShowcaseId;
  tradeName: string;
  username: string;
  email: string;
  tenantId: string;
  extraLocationId: string;
  nif: string;
  signedUp: boolean;
  verified: boolean;
  workspaceConfigured: boolean;
  sandboxConfigured: boolean;
  promoted: boolean;
  verifactuAuthorized: boolean;
  operatedProduction: boolean;
  tableQrUrl?: string;
  firstOrderId?: string;
  staffWithoutEmail?: string;
  staffWithEmail?: string;
  staffWithEmailAddress?: string;
}

export interface RunState {
  runId: string;
  target: string;
  startedAt: string;
  adminReady: boolean;
  showcases: Record<string, ShowcaseRuntimeState>;
}

const SHOWCASE_DEFAULTS: Record<ShowcaseId, { slugPrefix: string; tradeName: string }> = {
  'demo-kebab': { slugPrefix: 'demokebab', tradeName: 'Demo Kebab' },
  'demo-cafe': { slugPrefix: 'democafe', tradeName: 'Demo Café' },
  'demo-restaurante': { slugPrefix: 'demorest', tradeName: 'Demo Restaurante' },
};

export function stateFilePath(cfg: JourneyConfig): string {
  return path.join(cfg.outDir, 'state.json');
}

export function loadOrInitState(cfg: JourneyConfig): RunState {
  const file = stateFilePath(cfg);
  if (fs.existsSync(file)) {
    return JSON.parse(fs.readFileSync(file, 'utf8')) as RunState;
  }

  const showcases: Record<string, ShowcaseRuntimeState> = {};
  for (const id of ['demo-kebab', 'demo-cafe', 'demo-restaurante'] as ShowcaseId[]) {
    const def = SHOWCASE_DEFAULTS[id];
    const username = `${id}-${cfg.runId}`;
    const tenantId = `${def.slugPrefix}${cfg.runId}`;
    const extraLocationId = `${def.slugPrefix}x${cfg.runId}`;
    showcases[id] = {
      showcaseId: id,
      tradeName: def.tradeName,
      username,
      email: showcaseEmail(cfg, username),
      tenantId,
      extraLocationId,
      nif: generateValidSpanishNif(`${id}-${cfg.runId}`),
      signedUp: false,
      verified: false,
      workspaceConfigured: false,
      sandboxConfigured: false,
      promoted: false,
      verifactuAuthorized: false,
      operatedProduction: false,
    };
  }

  const state: RunState = {
    runId: cfg.runId,
    target: cfg.target,
    startedAt: new Date().toISOString(),
    adminReady: false,
    showcases,
  };
  saveState(cfg, state);
  return state;
}

export function saveState(cfg: JourneyConfig, state: RunState): void {
  const file = stateFilePath(cfg);
  fs.mkdirSync(path.dirname(file), { recursive: true });
  const sanitizedShowcases: Record<string, ShowcaseRuntimeState> = {};
  for (const [key, entry] of Object.entries(state.showcases)) {
    const copy = { ...entry } as ShowcaseRuntimeState & { password?: unknown };
    delete copy.password;
    sanitizedShowcases[key] = copy;
  }
  const sanitized: RunState = {
    ...state,
    showcases: sanitizedShowcases,
  };
  fs.writeFileSync(file, JSON.stringify(sanitized, null, 2), 'utf8');
}

export function getShowcaseState(cfg: JourneyConfig, showcaseId: ShowcaseId): ShowcaseRuntimeState {
  const state = loadOrInitState(cfg);
  return state.showcases[showcaseId];
}

export function updateShowcaseState(
  cfg: JourneyConfig,
  showcaseId: ShowcaseId,
  patch: Partial<ShowcaseRuntimeState>,
): ShowcaseRuntimeState {
  const state = loadOrInitState(cfg);
  state.showcases[showcaseId] = {
    ...state.showcases[showcaseId],
    ...patch,
  };
  saveState(cfg, state);
  return state.showcases[showcaseId];
}

export function markAdminReady(cfg: JourneyConfig, ready = true): void {
  const state = loadOrInitState(cfg);
  state.adminReady = ready;
  saveState(cfg, state);
}
