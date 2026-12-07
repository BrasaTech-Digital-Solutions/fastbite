import fs from 'node:fs';
import path from 'node:path';
import { buildTutorialGallery } from './gallery.js';

export default async function globalTeardown(): Promise<void> {
  const isRecord = ['1', 'true', 'yes'].includes((process.env.FASTBITE_RECORD || '').toLowerCase());
  const outDir = process.env.FASTBITE_OUT_DIR;
  if (!isRecord || !outDir) return;
  const stepsFile = path.join(outDir, 'steps.jsonl');
  if (fs.existsSync(stepsFile)) {
    const indexPath = buildTutorialGallery(outDir);
    console.log(`[journeys] Tutorial gallery built: ${indexPath}`);
  }
}
