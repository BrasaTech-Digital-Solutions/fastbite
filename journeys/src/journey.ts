import fs from 'node:fs';
import path from 'node:path';
import type { Page, TestInfo } from '@playwright/test';
import type { JourneyConfig, ShowcaseId } from './config.js';
import { assertRehearsalSafe } from './safety.js';

export interface RecordedStep {
  chapterNum: number;
  chapterSlug: string;
  chapterTitleEs: string;
  showcase: ShowcaseId | 'shared';
  stepNum: number;
  captionEs: string;
  screenshotRel?: string;
  videoRel?: string;
  url: string;
  timestamp: string;
}

export class JourneyRecorder {
  private stepCounter = 0;
  private readonly stepsLogPath: string;
  private readonly chapterDir: string;

  constructor(
    private readonly page: Page,
    private readonly cfg: JourneyConfig,
    private readonly chapterNum: number,
    private readonly chapterSlug: string,
    private readonly chapterTitleEs: string,
    private readonly showcase: ShowcaseId | 'shared',
  ) {
    this.stepsLogPath = path.join(cfg.outDir, 'steps.jsonl');
    const folderName = `${String(chapterNum).padStart(2, '0')}-${chapterSlug}-${showcase}`;
    this.chapterDir = path.join(cfg.outDir, 'chapters', folderName);
  }

  private redactSecrets(text: string): string {
    let result = text;
    for (const secret of [this.cfg.ownerPassword, this.cfg.staffPassword, this.cfg.adminPassword]) {
      if (secret && secret.length > 0 && result.includes(secret)) {
        result = result.split(secret).join('[REDACTED]');
      }
    }
    return result;
  }

  /**
   * Executes one tutorial step with a Spanish caption.
   * - In `--teach` mode, renders a floating Spanish caption banner on the page.
   * - If `requireRehearsalSafe` is true, runs the hard J79 rehearsal safety guard BEFORE the action.
   * - In `--record` mode, saves a step screenshot and records metadata for the HTML gallery.
   */
  async step<T>(
    captionEs: string,
    action: () => Promise<T>,
    opts: { requireRehearsalSafe?: boolean; skipScreenshot?: boolean } = {},
  ): Promise<T> {
    this.stepCounter += 1;
    const stepIdx = this.stepCounter;
    const safeCaption = this.redactSecrets(captionEs);

    if (opts.requireRehearsalSafe) {
      await assertRehearsalSafe(this.page, this.cfg.target, safeCaption);
    }

    if (this.cfg.teach) {
      await this.showCaptionOverlay(stepIdx, safeCaption).catch(() => undefined);
    }

    const result = await action();

    if (this.cfg.teach) {
      await this.showCaptionOverlay(stepIdx, safeCaption).catch(() => undefined);
    }

    let screenshotRel: string | undefined;
    if (this.cfg.record && !opts.skipScreenshot) {
      fs.mkdirSync(this.chapterDir, { recursive: true });
      const fileName = `${String(stepIdx).padStart(2, '0')}.png`;
      const absShot = path.join(this.chapterDir, fileName);
      try {
        await this.page.screenshot({ path: absShot, fullPage: false, timeout: 15_000 });
        screenshotRel = path.relative(this.cfg.outDir, absShot).replace(/\\/g, '/');
      } catch {
        // Page may be mid-navigation or closed; continue without failing the journey.
      }
    }

    if (this.cfg.record) {
      const entry: RecordedStep = {
        chapterNum: this.chapterNum,
        chapterSlug: this.chapterSlug,
        chapterTitleEs: this.chapterTitleEs,
        showcase: this.showcase,
        stepNum: stepIdx,
        captionEs: safeCaption,
        screenshotRel,
        url: this.page.url(),
        timestamp: new Date().toISOString(),
      };
      fs.mkdirSync(path.dirname(this.stepsLogPath), { recursive: true });
      fs.appendFileSync(this.stepsLogPath, `${JSON.stringify(entry)}\n`, 'utf8');
    }

    return result;
  }

  /**
   * Pauses for a human operator on `rehearsal` (e.g. clicking an email verification link
   * or signing the Digital Sign VERI*FACTU document) with a clear on-screen Spanish prompt.
   */
  async humanPause(captionEs: string, instructionsEs: string): Promise<void> {
    await this.showCaptionOverlay(
      this.stepCounter + 1,
      `⏸️ ESPERANDO AL OPERADOR: ${captionEs} — ${instructionsEs}`,
      true,
    ).catch(() => undefined);
    await this.page.pause();
  }

  /**
   * In `--teach` mode, pauses briefly at the end of a chapter so the trainer can talk
   * before moving on to the next chapter.
   */
  async endChapter(testInfo?: TestInfo): Promise<void> {
    if (this.cfg.teach) {
      await this.showCaptionOverlay(
        this.stepCounter,
        `Fin del capítulo ${this.chapterNum}: ${this.chapterTitleEs}. Pulsa Resume para continuar.`,
        true,
      ).catch(() => undefined);
      await this.page.pause();
    }

    if (this.cfg.record) {
      await this.saveVideoReference(testInfo);
    }
  }

  private async saveVideoReference(testInfo?: TestInfo): Promise<void> {
    try {
      const video = this.page.video();
      if (!video) return;
      const srcPath = await video.path().catch(() => '');
      if (!srcPath) return;
      // Record the source video path so gallery.ts can copy it once the context closes and flushes.
      const metaPath = path.join(this.cfg.outDir, 'videos.jsonl');
      const folderName = `${String(this.chapterNum).padStart(2, '0')}-${this.chapterSlug}-${this.showcase}`;
      const record = {
        chapterNum: this.chapterNum,
        chapterSlug: this.chapterSlug,
        chapterTitleEs: this.chapterTitleEs,
        showcase: this.showcase,
        folderName,
        srcPath,
        outputDir: testInfo?.outputDir ?? '',
        testTitle: testInfo?.title ?? '',
      };
      fs.mkdirSync(path.dirname(metaPath), { recursive: true });
      fs.appendFileSync(metaPath, `${JSON.stringify(record)}\n`, 'utf8');
    } catch {
      // Ignore if video recording is disabled
    }
  }

  private async showCaptionOverlay(stepNum: number, text: string, urgent = false): Promise<void> {
    const chapterLabel = `Cap. ${this.chapterNum} · ${this.chapterTitleEs} · Paso ${stepNum}`;
    await this.page.evaluate(
      ({ label, caption, isUrgent }) => {
        const id = 'fb-journey-caption';
        let el = document.getElementById(id);
        if (!el) {
          el = document.createElement('div');
          el.id = id;
          Object.assign(el.style, {
            position: 'fixed',
            left: '16px',
            right: '16px',
            bottom: '16px',
            zIndex: '2147483647',
            padding: '12px 18px',
            borderRadius: '12px',
            fontFamily: 'system-ui, -apple-system, Segoe UI, Roboto, sans-serif',
            fontSize: '15px',
            lineHeight: '1.35',
            boxShadow: '0 10px 30px rgba(0,0,0,0.35)',
            pointerEvents: 'none',
            transition: 'opacity 150ms ease',
          });
          document.body?.appendChild(el);
        }
        el.style.background = isUrgent ? '#7c2d12' : 'rgba(15, 23, 42, 0.92)';
        el.style.color = '#f8fafc';
        el.style.border = isUrgent ? '2px solid #f59e0b' : '1px solid rgba(148,163,184,0.35)';
        el.textContent = '';
        const small = document.createElement('div');
        small.textContent = label;
        Object.assign(small.style, {
          fontSize: '11px',
          textTransform: 'uppercase',
          letterSpacing: '0.06em',
          opacity: '0.78',
          marginBottom: '4px',
        });
        const main = document.createElement('div');
        main.textContent = caption;
        main.style.fontWeight = '600';
        el.appendChild(small);
        el.appendChild(main);
      },
      { label: chapterLabel, caption: text, isUrgent: urgent },
    );
  }
}
