import { spawnSync } from 'node:child_process';
import path from 'node:path';
import { getConfig, JOURNEYS_ROOT } from './config.js';
import { buildTutorialGallery } from './gallery.js';

/**
 * Friendly CLI wrapper around `npx playwright test`:
 *   npm run journey -- --target local|rehearsal [--showcase all|demo-kebab|demo-cafe|demo-restaurante]
 *                      [--teach] [--record] [--keep] [--chapter 07] [--run-id abc1]
 */
function parseCliArgs(argv: string[]) {
  const env: Record<string, string> = {};
  let target: 'local' | 'rehearsal' = 'local';
  let chapterFilter = '';
  const extraPlaywrightArgs: string[] = [];

  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === '--target' && argv[i + 1]) {
      target = argv[++i] === 'rehearsal' ? 'rehearsal' : 'local';
    } else if (arg.startsWith('--target=')) {
      target = arg.slice(9) === 'rehearsal' ? 'rehearsal' : 'local';
    } else if (arg === '--showcase' && argv[i + 1]) {
      env.FASTBITE_SHOWCASE = argv[++i];
    } else if (arg.startsWith('--showcase=')) {
      env.FASTBITE_SHOWCASE = arg.slice(11);
    } else if (arg === '--teach') {
      env.FASTBITE_TEACH = '1';
    } else if (arg === '--record') {
      env.FASTBITE_RECORD = '1';
    } else if (arg === '--keep') {
      env.FASTBITE_KEEP = '1';
    } else if (arg === '--run-id' && argv[i + 1]) {
      env.FASTBITE_RUN_ID = argv[++i];
    } else if (arg.startsWith('--run-id=')) {
      env.FASTBITE_RUN_ID = arg.slice(9);
    } else if (arg === '--chapter' && argv[i + 1]) {
      chapterFilter = argv[++i];
    } else if (arg.startsWith('--chapter=')) {
      chapterFilter = arg.slice(10);
    } else {
      extraPlaywrightArgs.push(arg);
    }
  }

  return { target, env, chapterFilter, extraPlaywrightArgs };
}

function makeTimestamp(): string {
  const d = new Date();
  const pad = (n: number) => String(n).padStart(2, '0');
  return (
    `${d.getFullYear()}${pad(d.getMonth() + 1)}${pad(d.getDate())}-` +
    `${pad(d.getHours())}${pad(d.getMinutes())}${pad(d.getSeconds())}`
  );
}

const { target, env, chapterFilter, extraPlaywrightArgs } = parseCliArgs(process.argv.slice(2));
const stamp = `${target}-${makeTimestamp()}`;
const runId = env.FASTBITE_RUN_ID || process.env.FASTBITE_RUN_ID || Math.random().toString(36).slice(2, 6);
const outDir = process.env.FASTBITE_OUT_DIR || path.join(JOURNEYS_ROOT, 'out', stamp);

const childEnv: NodeJS.ProcessEnv = {
  ...process.env,
  ...env,
  FASTBITE_TARGET: target,
  FASTBITE_RUN_ID: runId,
  FASTBITE_RUN_STAMP: stamp,
  FASTBITE_OUT_DIR: outDir,
};

// Validate target credentials before launching Playwright (stops before any request on non-local targets).
getConfig(target);

const pwArgs = ['playwright', 'test', `--project=${target}`];
if (chapterFilter) {
  pwArgs.push(`tests/${chapterFilter}`);
}
pwArgs.push(...extraPlaywrightArgs);

const npxCmd = process.platform === 'win32' ? 'npx.cmd' : 'npx';
const res = spawnSync(npxCmd, pwArgs, {
  cwd: JOURNEYS_ROOT,
  env: childEnv,
  stdio: 'inherit',
  shell: process.platform === 'win32',
});

if (childEnv.FASTBITE_RECORD === '1') {
  const indexHtml = buildTutorialGallery(outDir);
  console.log(`\nTutorial gallery generated: ${indexHtml}`);
}

process.exit(res.status ?? 1);
