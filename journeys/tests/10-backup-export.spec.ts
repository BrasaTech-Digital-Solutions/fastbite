import fs from 'node:fs';
import path from 'node:path';
import { expect, test } from '@playwright/test';
import { getConfig, type TargetName } from '../src/config.js';
import { loadShowcaseFixture } from '../src/fixtures.js';
import { ensureWorkspaceAndFiscalReady, openSandboxViaSso, ownerLogin } from '../src/helpers.js';
import { JourneyRecorder } from '../src/journey.js';

const baseCfg = getConfig();

function inspectZipBuffer(buf: Buffer): { validZip: boolean; entryNames: string[] } {
  if (buf.length < 4 || buf[0] !== 0x50 || buf[1] !== 0x4b) {
    return { validZip: false, entryNames: [] };
  }
  const names: string[] = [];
  let offset = 0;
  while (offset + 30 < buf.length) {
    if (
      buf[offset] === 0x50 &&
      buf[offset + 1] === 0x4b &&
      buf[offset + 2] === 0x03 &&
      buf[offset + 3] === 0x04
    ) {
      const nameLen = buf.readUInt16LE(offset + 26);
      const name = buf.subarray(offset + 30, offset + 30 + nameLen).toString('utf8');
      if (name) names.push(name);
      offset += 30 + nameLen;
    } else {
      offset += 1;
    }
  }
  return { validZip: true, entryNames: names };
}

test.describe('Chapter 10: Backup preview, backup ZIP download, and production bundle export', () => {
  for (const showcaseId of baseCfg.showcases) {
    test(`[${showcaseId}] downloads backup ZIP, runs backup preview, and exports sandbox production bundle`, async ({
      page,
    }, testInfo) => {
      const target = (testInfo.project.name === 'rehearsal' ? 'rehearsal' : 'local') as TargetName;
      const cfg = getConfig(target);
      const fixture = loadShowcaseFixture(showcaseId);
      const st = await ensureWorkspaceAndFiscalReady(page, cfg, showcaseId);
      const j = new JourneyRecorder(
        page,
        cfg,
        10,
        'backup-export',
        `Copias de seguridad y exportación (${fixture.tradeName})`,
        showcaseId,
      );

      const downloadsDir = path.join(cfg.outDir, 'downloads', showcaseId);
      fs.mkdirSync(downloadsDir, { recursive: true });
      const backupZipPath = path.join(downloadsDir, `${st.tenantId}-backup.zip`);
      const bundleZipPath = path.join(downloadsDir, `${st.tenantId}-production-bundle.zip`);

      await j.step('Abre «Datos y copias» en producción y descarga la copia completa en ZIP', async () => {
        await ownerLogin(page, cfg, st.username, cfg.ownerPassword);
        await page.goto(
          `${cfg.prodUrl}/owner/console?view=data&section=backup&location=${encodeURIComponent(st.tenantId)}`,
          { waitUntil: 'domcontentloaded' },
        );
        const backupLink = page.locator(`a[href*="/api/backoffice/maintenance/backup"]`).first();
        await expect(backupLink).toBeVisible({ timeout: 15_000 });
        const [download] = await Promise.all([
          page.waitForEvent('download', { timeout: 30_000 }),
          backupLink.click(),
        ]);
        await download.saveAs(backupZipPath);
        const buf = fs.readFileSync(backupZipPath);
        expect(buf.length).toBeGreaterThan(100);
        const info = inspectZipBuffer(buf);
        expect(info.validZip).toBe(true);
        expect(info.entryNames.length).toBeGreaterThan(0);
      });

      await j.step('Sube la copia descargada a «Revisar copia» (backup-preview) y comprueba el resumen', async () => {
        const fileInput = page.locator('#backup-file');
        await expect(fileInput).toBeVisible({ timeout: 15_000 });
        await fileInput.setInputFiles(backupZipPath);
        await Promise.all([
          page.waitForResponse((r) => r.url().includes('/backup-preview') && r.ok()),
          page.locator('#backup-preview button:not([type="button"])').first().click(),
        ]);
        await expect(page.locator('#backup-result')).toBeVisible({ timeout: 15_000 });
      });

      await j.step('Abre Sandbox y exporta el paquete para producción (export-production-bundle)', async () => {
        await openSandboxViaSso(page, cfg, st.tenantId);
        await page.goto(
          `${cfg.sandboxUrl}/owner/console?view=data&section=backup&location=${encodeURIComponent(st.tenantId)}`,
          { waitUntil: 'domcontentloaded' },
        );
        const exportLink = page
          .locator(`a[href*="/api/backoffice/maintenance/export-production-bundle"]`)
          .first();
        await expect(exportLink).toBeVisible({ timeout: 15_000 });
        const [download] = await Promise.all([
          page.waitForEvent('download', { timeout: 30_000 }),
          exportLink.click(),
        ]);
        await download.saveAs(bundleZipPath);
        const buf = fs.readFileSync(bundleZipPath);
        expect(buf.length).toBeGreaterThan(100);
        const info = inspectZipBuffer(buf);
        expect(info.validZip).toBe(true);
        expect(info.entryNames.length).toBeGreaterThan(0);
      });

      await j.endChapter(testInfo);
    });
  }
});
