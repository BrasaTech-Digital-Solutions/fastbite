import fs from 'node:fs';
import path from 'node:path';
import type { RecordedStep } from './journey.js';

interface VideoMeta {
  chapterNum: number;
  chapterSlug: string;
  chapterTitleEs: string;
  showcase: string;
  folderName: string;
  srcPath: string;
  outputDir?: string;
}

function findFallbackArtifact(
  testResultsRoot: string,
  chapterNum: number,
  chapterSlug: string,
  fileName: string,
  indexWithinChapter: number,
): string | null {
  if (!fs.existsSync(testResultsRoot)) return null;
  const prefix = `${String(chapterNum).padStart(2, '0')}-${chapterSlug}`;
  const dirs = fs
    .readdirSync(testResultsRoot, { withFileTypes: true })
    .filter((d) => d.isDirectory() && d.name.startsWith(prefix))
    .map((d) => {
      const full = path.join(testResultsRoot, d.name, fileName);
      const exists = fs.existsSync(full);
      const mtime = exists ? fs.statSync(full).mtimeMs : 0;
      return { full, exists, mtime };
    })
    .filter((x) => x.exists)
    .sort((a, b) => a.mtime - b.mtime);
  return dirs[indexWithinChapter]?.full ?? dirs[0]?.full ?? null;
}

function escapeHtml(str: string): string {
  return str
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

export function buildTutorialGallery(outDir: string): string {
  const stepsFile = path.join(outDir, 'steps.jsonl');
  const videosFile = path.join(outDir, 'videos.jsonl');

  const steps: RecordedStep[] = fs.existsSync(stepsFile)
    ? fs
        .readFileSync(stepsFile, 'utf8')
        .split(/\r?\n/)
        .filter(Boolean)
        .map((line) => JSON.parse(line) as RecordedStep)
    : [];

  const videoMap = new Map<string, string>();
  const traceMap = new Map<string, string>();
  if (fs.existsSync(videosFile)) {
    const metas = fs
      .readFileSync(videosFile, 'utf8')
      .split(/\r?\n/)
      .filter(Boolean)
      .map((line) => JSON.parse(line) as VideoMeta);
    const testResultsRoot = path.resolve(outDir, '..', '..', 'test-results');
    const chapterSeen = new Map<string, number>();

    for (const m of metas) {
      const chKey = `${m.chapterNum}:${m.chapterSlug}`;
      const idx = chapterSeen.get(chKey) ?? 0;
      chapterSeen.set(chKey, idx + 1);

      const destDir = path.join(outDir, 'chapters', m.folderName);
      fs.mkdirSync(destDir, { recursive: true });

      const candidates = [
        m.outputDir ? path.join(m.outputDir, 'video.webm') : '',
        m.srcPath,
        findFallbackArtifact(testResultsRoot, m.chapterNum, m.chapterSlug, 'video.webm', idx) ?? '',
      ].filter(Boolean);

      for (const cand of candidates) {
        if (fs.existsSync(cand)) {
          const destFile = path.join(destDir, 'video.webm');
          try {
            fs.copyFileSync(cand, destFile);
            videoMap.set(`${m.chapterNum}:${m.showcase}`, path.relative(outDir, destFile).replace(/\\/g, '/'));
            break;
          } catch {
            // Try next candidate
          }
        }
      }

      const traceCandidates = [
        m.outputDir ? path.join(m.outputDir, 'trace.zip') : '',
        findFallbackArtifact(testResultsRoot, m.chapterNum, m.chapterSlug, 'trace.zip', idx) ?? '',
      ].filter(Boolean);

      for (const tc of traceCandidates) {
        if (fs.existsSync(tc)) {
          const destTrace = path.join(destDir, 'trace.zip');
          try {
            fs.copyFileSync(tc, destTrace);
            traceMap.set(`${m.chapterNum}:${m.showcase}`, path.relative(outDir, destTrace).replace(/\\/g, '/'));
            break;
          } catch {
            // Skip if unavailable
          }
        }
      }
    }
  }

  // Group steps by (chapterNum, showcase) in lifecycle order
  interface ChapterGroup {
    key: string;
    chapterNum: number;
    chapterSlug: string;
    chapterTitleEs: string;
    showcase: string;
    videoRel?: string;
    traceRel?: string;
    steps: RecordedStep[];
  }

  const groupMap = new Map<string, ChapterGroup>();
  for (const s of steps) {
    const key = `${String(s.chapterNum).padStart(2, '0')}-${s.showcase}`;
    let grp = groupMap.get(key);
    if (!grp) {
      grp = {
        key,
        chapterNum: s.chapterNum,
        chapterSlug: s.chapterSlug,
        chapterTitleEs: s.chapterTitleEs,
        showcase: s.showcase,
        videoRel: videoMap.get(`${s.chapterNum}:${s.showcase}`),
        traceRel: traceMap.get(`${s.chapterNum}:${s.showcase}`),
        steps: [],
      };
      groupMap.set(key, grp);
    }
    grp.steps.push(s);
  }

  const groups = [...groupMap.values()].sort((a, b) => {
    if (a.chapterNum !== b.chapterNum) return a.chapterNum - b.chapterNum;
    return a.showcase.localeCompare(b.showcase);
  });

  const showcases = [...new Set(groups.map((g) => g.showcase))];

  const tocHtml = groups
    .map(
      (g) =>
        `<a class="toc-item" data-showcase="${escapeHtml(g.showcase)}" href="#${escapeHtml(g.key)}">` +
        `<span class="toc-num">${String(g.chapterNum).padStart(2, '0')}</span>` +
        `<span class="toc-title">${escapeHtml(g.chapterTitleEs)}</span>` +
        `<span class="badge">${escapeHtml(g.showcase)}</span>` +
        `<span class="toc-count">${g.steps.length}</span>` +
        `</a>`,
    )
    .join('\n');

  const sectionsHtml = groups
    .map((g) => {
      const mediaLinks = [
        g.videoRel
          ? `<a class="video-link" href="${escapeHtml(g.videoRel)}" target="_blank">▶ Ver vídeo del capítulo</a>`
          : '',
        g.traceRel
          ? `<a class="video-link" style="background:#334155" href="${escapeHtml(g.traceRel)}" download>⬇ Trace</a>`
          : '',
      ]
        .filter(Boolean)
        .join(' ');
      const videoHtml = mediaLinks ? `<div style="display:flex;gap:8px;flex-wrap:wrap">${mediaLinks}</div>` : '';
      const cardsHtml = g.steps
        .map((s) => {
          const imgHtml = s.screenshotRel
            ? `<a href="${escapeHtml(s.screenshotRel)}" target="_blank"><img src="${escapeHtml(s.screenshotRel)}" alt="${escapeHtml(s.captionEs)}" loading="lazy" /></a>`
            : `<div class="no-shot">Sin captura</div>`;
          return (
            `<article class="step-card">` +
            `<div class="step-head"><span class="step-num">Paso ${s.stepNum}</span><span class="step-url" title="${escapeHtml(s.url)}">${escapeHtml(s.url)}</span></div>` +
            `<p class="step-caption">${escapeHtml(s.captionEs)}</p>` +
            `<div class="step-media">${imgHtml}</div>` +
            `</article>`
          );
        })
        .join('\n');
      return (
        `<section class="chapter" id="${escapeHtml(g.key)}" data-showcase="${escapeHtml(g.showcase)}">` +
        `<header class="chapter-header">` +
        `<div><h2>${String(g.chapterNum).padStart(2, '0')}. ${escapeHtml(g.chapterTitleEs)}</h2>` +
        `<span class="badge">${escapeHtml(g.showcase)}</span>` +
        `<span class="meta">${g.steps.length} pasos</span></div>` +
        `${videoHtml}` +
        `</header>` +
        `<div class="steps-grid">${cardsHtml}</div>` +
        `</section>`
      );
    })
    .join('\n');

  const filterButtons = [
    `<button class="filter-btn active" data-filter="all">Todos (${groups.length})</button>`,
    ...showcases.map(
      (sc) => `<button class="filter-btn" data-filter="${escapeHtml(sc)}">${escapeHtml(sc)}</button>`,
    ),
  ].join('\n');

  const html = `<!doctype html>
<html lang="es">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <title>FastBite · Guía visual y tutorial paso a paso</title>
  <style>
    :root { --bg:#0f172a; --card:#1e293b; --muted:#94a3b8; --text:#f8fafc; --accent:#38bdf8; --border:#334155; }
    * { box-sizing: border-box; }
    body { margin:0; font-family: system-ui, -apple-system, Segoe UI, Roboto, sans-serif; background:var(--bg); color:var(--text); line-height:1.45; }
    .top { padding:24px 28px; border-bottom:1px solid var(--border); background:#0b1220; position:sticky; top:0; z-index:10; }
    .top h1 { margin:0 0 6px; font-size:22px; }
    .top p { margin:0 0 12px; color:var(--muted); font-size:14px; }
    .filters { display:flex; flex-wrap:wrap; gap:8px; }
    .filter-btn { background:var(--card); color:var(--text); border:1px solid var(--border); border-radius:999px; padding:6px 14px; cursor:pointer; font-size:13px; }
    .filter-btn.active { background:var(--accent); color:#0b1220; border-color:var(--accent); font-weight:600; }
    .layout { display:grid; grid-template-columns: 290px 1fr; min-height:calc(100vh - 110px); }
    @media (max-width: 960px) { .layout { grid-template-columns: 1fr; } .sidebar { position:static; max-height:none; } }
    .sidebar { border-right:1px solid var(--border); padding:16px; position:sticky; top:112px; max-height:calc(100vh - 112px); overflow:auto; }
    .sidebar h3 { margin:0 0 10px; font-size:12px; text-transform:uppercase; letter-spacing:0.08em; color:var(--muted); }
    .toc-item { display:flex; align-items:center; gap:8px; padding:8px 10px; border-radius:8px; text-decoration:none; color:var(--text); font-size:13px; margin-bottom:4px; }
    .toc-item:hover { background:var(--card); }
    .toc-num { font-weight:700; color:var(--accent); min-width:22px; }
    .toc-title { flex:1; }
    .toc-count { color:var(--muted); font-size:12px; }
    main { padding:24px 28px 64px; }
    .chapter { margin-bottom:44px; scroll-margin-top:125px; }
    .chapter-header { display:flex; flex-wrap:wrap; justify-content:space-between; align-items:center; gap:12px; margin-bottom:16px; padding-bottom:10px; border-bottom:1px solid var(--border); }
    .chapter-header h2 { margin:0 10px 0 0; display:inline; font-size:20px; }
    .badge { display:inline-block; font-size:11px; padding:2px 8px; border-radius:999px; background:#0ea5e933; color:#7dd3fc; border:1px solid #0284c766; vertical-align:middle; }
    .meta { color:var(--muted); font-size:13px; margin-left:8px; }
    .video-link { display:inline-flex; align-items:center; gap:6px; background:#0284c7; color:#fff; text-decoration:none; padding:7px 14px; border-radius:8px; font-size:13px; font-weight:600; }
    .video-link:hover { background:#0369a1; }
    .steps-grid { display:grid; grid-template-columns: repeat(auto-fill, minmax(360px, 1fr)); gap:18px; }
    .step-card { background:var(--card); border:1px solid var(--border); border-radius:12px; overflow:hidden; display:flex; flex-direction:column; }
    .step-head { display:flex; justify-content:space-between; align-items:center; gap:8px; padding:10px 14px 4px; font-size:12px; }
    .step-num { font-weight:700; color:var(--accent); white-space:nowrap; }
    .step-url { color:var(--muted); overflow:hidden; text-overflow:ellipsis; white-space:nowrap; max-width:75%; }
    .step-caption { margin:4px 14px 12px; font-size:14px; font-weight:500; }
    .step-media { margin-top:auto; background:#020617; border-top:1px solid var(--border); }
    .step-media img { display:block; width:100%; height:auto; }
    .no-shot { padding:24px; text-align:center; color:var(--muted); font-size:13px; }
    .hidden { display:none !important; }
  </style>
</head>
<body>
  <header class="top">
    <h1>FastBite · Recorrido completo y tutorial paso a paso</h1>
    <p>Total: ${groups.length} capítulos · ${steps.length} pasos capturados · Generado ${escapeHtml(new Date().toISOString())}</p>
    <div class="filters">${filterButtons}</div>
  </header>
  <div class="layout">
    <aside class="sidebar">
      <h3>Capítulos</h3>
      ${tocHtml}
    </aside>
    <main>
      ${sectionsHtml || '<p>No hay pasos registrados todavía. Ejecuta con <code>--record</code>.</p>'}
    </main>
  </div>
  <script>
    const buttons = document.querySelectorAll('.filter-btn');
    buttons.forEach((btn) => {
      btn.addEventListener('click', () => {
        buttons.forEach((b) => b.classList.remove('active'));
        btn.classList.add('active');
        const filter = btn.dataset.filter;
        document.querySelectorAll('.chapter, .toc-item').forEach((el) => {
          const match = filter === 'all' || el.dataset.showcase === filter;
          el.classList.toggle('hidden', !match);
        });
      });
    });
  </script>
</body>
</html>
`;

  const indexPath = path.join(outDir, 'index.html');
  fs.mkdirSync(outDir, { recursive: true });
  fs.writeFileSync(indexPath, html, 'utf8');
  return indexPath;
}

// Allow running directly: `tsx src/gallery.ts <outDir>`
if (process.argv[1] && process.argv[1].endsWith('gallery.ts')) {
  const dir = process.argv[2];
  if (!dir) {
    console.error('Usage: tsx src/gallery.ts <outDir>');
    process.exit(2);
  }
  const idx = buildTutorialGallery(path.resolve(dir));
  console.log(`Gallery generated: ${idx}`);
}
