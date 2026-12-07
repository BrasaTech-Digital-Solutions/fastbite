import { expect, test } from '@playwright/test';
import { getConfig, type TargetName } from '../src/config.js';
import { loadShowcaseFixture } from '../src/fixtures.js';
import { ensureOwnerSignedUpAndVerified, ownerLogin } from '../src/helpers.js';
import { JourneyRecorder } from '../src/journey.js';

const baseCfg = getConfig();

test.describe('Chapter 02: Owner signup and email verification', () => {
  for (const showcaseId of baseCfg.showcases) {
    test(`[${showcaseId}] registers owner with terms + marketing opt-in and verifies email`, async ({
      page,
    }, testInfo) => {
      const target = (testInfo.project.name === 'rehearsal' ? 'rehearsal' : 'local') as TargetName;
      const cfg = getConfig(target);
      const fixture = loadShowcaseFixture(showcaseId);
      const j = new JourneyRecorder(
        page,
        cfg,
        2,
        'owner-signup',
        `Registro y verificación (${fixture.tradeName})`,
        showcaseId,
      );

      const st = await ensureOwnerSignedUpAndVerified(page, cfg, showcaseId, j);

      await j.step(`Inicia sesión como propietario de «${fixture.tradeName}» y entra al panel`, async () => {
        await ownerLogin(page, cfg, st.username, cfg.ownerPassword);
        await expect(page).toHaveURL(/\/owner\/console/, { timeout: 20_000 });
      });

      await j.endChapter(testInfo);
    });
  }
});
