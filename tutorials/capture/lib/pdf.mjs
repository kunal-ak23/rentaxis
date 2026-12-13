// Show a PDF the app produced, in the recording. Headless Chromium cannot paint
// its PDF viewer into the screencast (tutorial 11 found a stale frame), so the
// PDF's own bytes are rendered with pdftoppm and laid over the page as images:
// the video shows the very document the user would see.
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { navTimeoutMs, validateOnly } from './context.mjs';

function tempDir() {
  const root = process.env.TUTORIAL_WORK_DIR || os.tmpdir();
  fs.mkdirSync(root, { recursive: true });
  return fs.mkdtempSync(path.join(root, 'pdf-'));
}

const isPdf = (response) => /application\/pdf/i.test(response.headers()['content-type'] || '');

/**
 * Run `action` (a click) and return the PDF it produced: a response with a PDF
 * content type on any page of the context (a new tab, an iframe, a fetch), or a
 * download. Throws when neither arrives.
 */
export async function pdfFromAction(page, action) {
  const context = page.context();
  const viaResponse = context.waitForEvent('response', { predicate: isPdf, timeout: navTimeoutMs })
    .then(async (response) => {
      // A PDF opened in a new tab can be gone before its body is read: fetch it again with the same session.
      const bytes = await response.body().catch(async () => (await context.request.get(response.url())).body());
      return { bytes, url: response.url() };
    });
  const viaDownload = page.waitForEvent('download', { timeout: navTimeoutMs })
    .then(async (download) => ({ bytes: fs.readFileSync(await download.path()), url: download.url(), name: download.suggestedFilename() }));
  viaResponse.catch(() => {});
  viaDownload.catch(() => {});
  await action();
  const result = await Promise.any([viaResponse, viaDownload]).catch(() => null);
  if (!result?.bytes?.length || result.bytes.subarray(0, 4).toString() !== '%PDF') {
    throw new Error('The action did not produce a PDF.');
  }
  // Close any tab the PDF opened in: the recording stays on the app page.
  for (const other of context.pages()) if (other !== page) await other.close().catch(() => {});
  return result;
}

/** Text of a PDF (pdftotext), for asserting what the document says. */
export function pdfText(bytes) {
  const dir = tempDir();
  try {
    fs.writeFileSync(path.join(dir, 'd.pdf'), bytes);
    return execFileSync('pdftotext', ['-layout', path.join(dir, 'd.pdf'), '-'], { encoding: 'utf8' });
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
}

/** Number of pages (pdfinfo). */
export function pdfPageCount(bytes) {
  const dir = tempDir();
  try {
    fs.writeFileSync(path.join(dir, 'd.pdf'), bytes);
    const info = execFileSync('pdfinfo', [path.join(dir, 'd.pdf')], { encoding: 'utf8' });
    return Number(/Pages:\s+(\d+)/.exec(info)?.[1] || 1);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
}

/**
 * Lay pages `first`..`last` of the PDF over the page, centred on a viewer-grey
 * backdrop, 1000 px wide, in a scrollable panel. Capture only. `blur` boxes are
 * [pageIndex, left, top, width, height] in that 1000 px space.
 */
export async function showPdf(page, bytes, { first = 1, last = 1, title = '', blur = [] } = {}) {
  if (validateOnly) return;
  const dir = tempDir();
  const images = [];
  try {
    fs.writeFileSync(path.join(dir, 'd.pdf'), bytes);
    execFileSync('pdftoppm', ['-png', '-r', '130', '-f', String(first), '-l', String(last), path.join(dir, 'd.pdf'), path.join(dir, 'p')]);
    for (const file of fs.readdirSync(dir).filter((f) => f.endsWith('.png')).sort()) {
      images.push(fs.readFileSync(path.join(dir, file)).toString('base64'));
    }
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
  await page.evaluate(({ images, title, blur }) => {
    document.querySelector('[data-demo-pdf]')?.remove();
    const cover = document.createElement('div');
    cover.dataset.demoPdf = 'true';
    Object.assign(cover.style, {
      position: 'fixed', inset: '0', zIndex: '2147483000', background: '#525659', overflowY: 'auto',
      display: 'flex', flexDirection: 'column', alignItems: 'center', gap: '18px', padding: '22px 0 160px',
    });
    if (title) {
      const bar = document.createElement('div');
      bar.textContent = title;
      Object.assign(bar.style, { color: '#f1f5f9', font: '600 16px Inter, system-ui, sans-serif', letterSpacing: '.02em' });
      cover.append(bar);
    }
    images.forEach((data, index) => {
      const sheet = document.createElement('div');
      Object.assign(sheet.style, { position: 'relative', width: '1000px', flex: '0 0 auto', boxShadow: '0 2px 10px rgba(0,0,0,.45)' });
      const img = document.createElement('img');
      img.src = `data:image/png;base64,${data}`;
      Object.assign(img.style, { width: '1000px', height: 'auto', display: 'block' });
      sheet.append(img);
      for (const [pageIndex, left, top, width, height] of blur) {
        if (pageIndex !== index) continue;
        const box = document.createElement('div');
        Object.assign(box.style, { position: 'absolute', left: `${left}px`, top: `${top}px`, width: `${width}px`, height: `${height}px`,
          backdropFilter: 'blur(7px)', background: 'rgba(255,255,255,.35)' });
        sheet.append(box);
      }
      cover.append(sheet);
    });
    document.body.append(cover);
  }, { images, title, blur });
  await page.locator('[data-demo-pdf] img').last().waitFor({ state: 'visible', timeout: navTimeoutMs });
  await page.waitForFunction(() => [...document.querySelectorAll('[data-demo-pdf] img')].every((i) => i.complete));
}

/** Smoothly scroll the PDF panel to `y` px. */
export async function scrollPdf(page, y, ms = 1200) {
  if (validateOnly) return;
  await page.evaluate(({ y, ms }) => new Promise((resolve) => {
    const el = document.querySelector('[data-demo-pdf]');
    if (!el) return resolve();
    const from = el.scrollTop; const start = performance.now();
    const step = (now) => {
      const t = Math.min(1, (now - start) / ms);
      el.scrollTop = from + (y - from) * (t < 0.5 ? 2 * t * t : 1 - (-2 * t + 2) ** 2 / 2);
      if (t < 1) requestAnimationFrame(step); else resolve();
    };
    requestAnimationFrame(step);
  }), { y, ms });
}

export async function closePdf(page) {
  if (validateOnly) return;
  await page.evaluate(() => document.querySelector('[data-demo-pdf]')?.remove());
}

/** The first page (1-based) whose text contains `needle`, or 1. */
export function pdfPageContaining(bytes, needle) {
  const pages = pdfPageCount(bytes);
  const dir = tempDir();
  try {
    fs.writeFileSync(path.join(dir, 'd.pdf'), bytes);
    for (let n = 1; n <= pages; n += 1) {
      const text = execFileSync('pdftotext', ['-layout', '-f', String(n), '-l', String(n), path.join(dir, 'd.pdf'), '-'], { encoding: 'utf8' });
      if (text.includes(needle)) return n;
    }
    return 1;
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
}
