#!/usr/bin/env node
// Tutorial recorder: the runner. Scenes live in scenarios/<id>.mjs (default
// export { role, scenes }) and shared helpers in lib/, so several tutorials can
// be refreshed in parallel without editing one file.
//
// Usage: node tutorials/capture/record-tutorial.mjs <tutorial-id> <narration.txt> <output.webm> [speech-rate]

import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { pathToFileURL } from 'node:url';
import {
  authStatePath, baseURL, chromium, outputPath, qaDir, rawRoot, seed, tenantId, tenantName, tutorialId, validateOnly,
} from './lib/context.mjs';
import { installCursorOverlay, patchLocatorForCapture, pointerAt } from './lib/cursor.mjs';
import { narrationDurationSeconds } from './lib/narration.mjs';
import { setScenePlannedStart } from './lib/proof.mjs';
import {
  addCallout, auditVisibleDialogContrast, clearCallout, pageReadyAt, suppressAutomaticOnboarding,
} from './lib/page.mjs';

const scenarioPath = path.join(import.meta.dirname, 'scenarios', `${tutorialId}.mjs`);
if (!fs.existsSync(scenarioPath)) throw new Error(`Tutorial ${tutorialId} does not have an automated capture scenario yet.`);
const { default: scenario } = await import(pathToFileURL(scenarioPath).href);
const scenes = scenario?.scenes;
if (!Array.isArray(scenes) || scenes.length === 0) throw new Error(`Tutorial ${tutorialId} does not have an automated capture scenario yet.`);

fs.mkdirSync(path.dirname(outputPath), { recursive: true });
fs.mkdirSync(rawRoot, { recursive: true });
const videoDir = validateOnly
  ? null
  : fs.mkdtempSync(path.join(rawRoot, `tutorial-${tutorialId}-`));
const targetDuration = narrationDurationSeconds() + 2;
// Playwright starts each clip when the page is created, before scene timing
// begins, and keeps a short trailer while the page closes. Reserve that
// measured per-clip overhead so early scenes cannot push the closing workflow
// beyond the narration and get trimmed from the final MP4.
const clipOverheadSeconds = Number(process.env.TUTORIAL_CLIP_OVERHEAD_SECONDS || 1);
const sceneWeights = scenes.map((scene) => {
  const weight = Number(scene.weight ?? 1);
  return Number.isFinite(weight) && weight > 0 ? weight : 1;
});
const totalSceneWeight = sceneWeights.reduce((total, weight) => total + weight, 0);
// A scenario that shows a PDF inline (tutorial 11's contract preview) asks for
// the full Chromium build: the default headless shell has no PDF viewer and
// renders the preview as an empty frame.
// `uiLanguage` (e.g. 'en-GB') sets the browser's own language, which is what
// native date inputs format by: en-GB shows dd/mm/yyyy, as UAE users see it.
const browser = await chromium.launch({
  headless: true,
  ...(scenario.browserChannel ? { channel: scenario.browserChannel } : {}),
  ...(scenario.uiLanguage ? {
    args: [`--lang=${scenario.uiLanguage}`],
    env: { ...process.env, LANG: `${scenario.uiLanguage.replace('-', '_')}.UTF-8`, LANGUAGE: scenario.uiLanguage },
  } : {}),
});
const recordedVideoPaths = [];
// Seconds of lead-in (blank document, loading shell) at the start of each clip.
const clipLeadIns = [];
const storageStateByRole = new Map();

async function authenticatedStorageState(role) {
  if (storageStateByRole.has(role)) return storageStateByRole.get(role);
  if (role === 'superadmin') {
    storageStateByRole.set(role, authStatePath);
    return authStatePath;
  }
  if (role === 'anonymous') {
    storageStateByRole.set(role, undefined);
    return undefined;
  }
  const credentials = role === 'tenantAdmin'
    ? seed.adminLogin
    // The accounting track (Palm Ridge Properties) records most scenes as its Accountant.
    : role === 'accountant'
      ? seed.accountantLogin
    : role === 'renter'
      ? seed.renterLogins?.find((login) => login.name === 'Ahmed Hassan') || seed.renterLogins?.[0]
    // `renter:<name>` signs in as that seeded tenant (tutorial 11: Rajesh Kumar).
    : role.startsWith('renter:')
      ? seed.renterLogins?.find((login) => login.name === role.slice('renter:'.length))
      : role === 'propertyManager'
        ? seed.operatorLogins?.find((login) => login.role === 'PROPERTY_MANAGER')
        : role === 'securityGuard'
          ? seed.operatorLogins?.find((login) => login.role === 'SECURITY_GUARD')
    // Tutorial 52's outside promoter (tutorials/seed/seed_promoter_52.py).
    : role === 'promoter'
      ? seed.promoterLogin
      : null;
  if (!credentials?.email || !credentials?.password) {
    throw new Error(`The seed manifest does not include credentials for ${role}.`);
  }
  const loginContext = await browser.newContext({ baseURL });
  await suppressAutomaticOnboarding(loginContext);
  const loginPage = await loginContext.newPage();
  await loginPage.goto('/en/auth/login');
  await loginPage.locator('#login-email').fill(credentials.email);
  await loginPage.locator('#login-password').fill(credentials.password);
  await loginPage.getByRole('button', { name: /sign in|log in/i }).click();
  // The production dashboard keeps a few long-lived resources open, so the
  // default `load` wait can time out after navigation has already succeeded.
  // DOM readiness is enough to establish the authenticated storage state.
  await loginPage.waitForURL(/\/en\/dashboard/, { timeout: 30_000, waitUntil: 'domcontentloaded' });
  const state = await loginContext.storageState();
  await loginContext.close();
  storageStateByRole.set(role, state);
  return state;
}

// One browser context (and so one video clip) per scene, except that a scene
// marked `continues` (see `stepScene`) carries on in the previous scene's
// context and page when both run as the same role.
let live = null;
let recordingStartedAt = null;
// Anchored scenarios (`anchored: true`): a scene that continues the previous
// clip is planned to start where the previous one was planned to end, so one
// slow step (a cold backend posting a contract) is caught up by the scenes
// after it instead of pushing every later cue late. A new clip re-anchors on
// its own start: the time spent opening a context is not in the video.
let plannedStart = null;
let plannedDuration = 0;

async function closeLive() {
  if (!live) return;
  const { context, page, video, clipStartedAt } = live;
  live = null;
  const readyAt = pageReadyAt.get(page);
  await page.close();
  if (video) {
    // The first clip opens on the intro card, which is meant to be seen. Every
    // later clip opens on a blank document and the app's loading shell for a
    // second or so; those frames get replaced by the first ready frame (the
    // clip keeps its length, so scene timing against the narration is kept).
    // A small margin lands the cut safely past the ready moment.
    const leadIn = recordedVideoPaths.length > 0 && readyAt ? (readyAt - clipStartedAt) / 1000 + 0.15 : 0;
    recordedVideoPaths.push(await video.path());
    clipLeadIns.push(Math.max(0, leadIn));
  }
  await context.close();
}

async function openLive(role, sceneIndex, scene, host) {
  const storageState = await authenticatedStorageState(role);
  const contextOptions = {
    baseURL,
    storageState,
    viewport: { width: 1920, height: 1080 },
    colorScheme: 'light',
    locale: 'en-AE',
    // Dubai's date, not the recording machine's: "today" decides which cheques can be banked.
    ...(scenario.timezoneId ? { timezoneId: scenario.timezoneId } : {}),
  };
  if (!validateOnly) {
    contextOptions.recordVideo = { dir: videoDir, size: { width: 1920, height: 1080 } };
  }
  const context = await browser.newContext(contextOptions);
  await suppressAutomaticOnboarding(context);
  if (!validateOnly && sceneIndex === 0) {
    const introTitle = String(scene.title || 'Miftah tutorial').replaceAll('<', '&lt;').replaceAll('>', '&gt;');
    await context.addInitScript({
      content: `(() => {
        try {
          if (sessionStorage.getItem('rentaxisRecordingIntroShown')) return;
          sessionStorage.setItem('rentaxisRecordingIntroShown', '1');
        } catch {}
        const mount = () => {
          if (document.querySelector('[data-rentaxis-recording-intro]')) return;
          const root = document.createElement('div');
          root.dataset.rentaxisRecordingIntro = 'true';
          root.innerHTML = '<div style="font-size:18px;letter-spacing:.18em;text-transform:uppercase;color:#f59e0b;margin-bottom:18px">Miftah tutorial</div><div style="font-size:42px;line-height:1.1;font-weight:700;max-width:900px">${introTitle}</div>';
          Object.assign(root.style, {
            position: 'fixed', inset: '0', zIndex: '2147483647', display: 'flex',
            flexDirection: 'column', justifyContent: 'center', alignItems: 'center',
            textAlign: 'center', padding: '48px', color: '#f8fafc',
            background: 'linear-gradient(135deg, #0f172a 0%, #1e3a5f 100%)',
            fontFamily: 'Inter, ui-sans-serif, system-ui, sans-serif',
          });
          const mountTarget = document.body;
          if (mountTarget) mountTarget.append(root);
        };
        if (document.body) mount();
        else document.addEventListener('DOMContentLoaded', mount, { once: true });
      })();`,
    });
  }
  await context.addCookies([
    {
      name: 'active_tenant_id',
      value: tenantId,
      domain: host,
      path: '/',
      httpOnly: false,
      secure: baseURL.startsWith('https:'),
      sameSite: 'Lax',
    },
  ]);
  if (!validateOnly) await context.addInitScript(installCursorOverlay);
  // The clip's video starts with the page.
  const clipStartedAt = Date.now();
  const page = await context.newPage();
  const video = validateOnly ? null : page.video();
  if (!validateOnly) {
    patchLocatorForCapture(page);
    // Park the pointer where the cursor starts, so it is on screen from the first frame.
    await page.mouse.move(1500, 640);
    pointerAt.set(page, { x: 1500, y: 640 });
  }
  return { role, context, page, video, clipStartedAt };
}

try {
  const defaultRole = scenario.role || 'superadmin';
  const host = new URL(baseURL).hostname;

  // Warm-up (capture only): record-local.sh restores a database snapshot right
  // before the capture, so the backend starts cold and the first page loads
  // run seconds slow, on camera. A scenario can list read-only pages
  // (`warmup: [{ role, path }]`) to open once, unrecorded, before the take.
  if (!validateOnly && Array.isArray(scenario.warmup)) {
    for (const { role, path: warmPath } of scenario.warmup) {
      const context = await browser.newContext({ baseURL, storageState: await authenticatedStorageState(role) });
      await suppressAutomaticOnboarding(context);
      await context.addCookies([{ name: 'active_tenant_id', value: tenantId, domain: host, path: '/' }]);
      const page = await context.newPage();
      for (let round = 0; round < 2; round += 1) {
        await page.goto(`${baseURL}${warmPath}`, { waitUntil: 'commit', timeout: 60_000 }).catch(() => {});
        await page.locator('main').waitFor({ state: 'visible', timeout: 60_000 }).catch(() => {});
        await page.waitForTimeout(2500);
      }
      await context.close();
    }
    console.log('warmup=done');
  }

  for (const [sceneIndex, scene] of scenes.entries()) {
    const role = scene.role || defaultRole;
    if (!scene.continues || !live || live.role !== role) {
      if (scene.continues) {
        throw new Error(`Scene ${sceneIndex + 1} continues a page, but no page of role ${role} is open.`);
      }
      await closeLive();
      live = await openLive(role, sceneIndex, scene, host);
    }
    const { page } = live;

    const startedAt = Date.now();
    recordingStartedAt ??= startedAt;
    const anchored = scenario.anchored === true && scene.continues && plannedStart !== null;
    plannedStart = anchored ? plannedStart + plannedDuration * 1000 : startedAt;
    setScenePlannedStart(scenario.anchored === true ? plannedStart : null);
    if (!validateOnly) {
      // Approximate offset into the recording, for checking scenes against subtitle cues.
      console.log(`scene=${sceneIndex + 1} starts_at=${((startedAt - recordingStartedAt) / 1000).toFixed(1)}s title=${scene.title}`);
    }
    await scene.run(page);
    const activeTourCount = await page.locator('.shepherd-element:visible').count();
    if (activeTourCount > 0 && !scene.allowTour) {
      throw new Error(`An onboarding tour opened unexpectedly in scene ${sceneIndex + 1}; recording stopped.`);
    }
    await auditVisibleDialogContrast(page);
    if (scene.verifyTenantContext !== false) {
      // Role-specific sessions fetch their tenant membership after the
      // application shell is visible. Wait for that asynchronous label
      // before deciding the context is wrong, otherwise a healthy session
      // can fail the preflight during a slow production response.
      await page.getByText(tenantName, { exact: true }).first().waitFor({ state: 'visible', timeout: 10_000 });
    }
    if (qaDir) {
      fs.mkdirSync(qaDir, { recursive: true });
      const qaName = `${tutorialId}-${String(sceneIndex + 1).padStart(2, '0')}-${scene.title.toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/(^-|-$)/g, '')}.png`;
      await page.screenshot({ path: path.join(qaDir, qaName), fullPage: false });
    }
    await addCallout(page, scene.title, scene.body);
    const sceneDuration = validateOnly
      ? 0.5
      // A new clip pays Playwright's per-clip overhead; a continuing scene instead
      // pays the pause after its callout clears (below), which would otherwise
      // push every later scene behind the narration.
      : Math.max(1, targetDuration * (sceneWeights[sceneIndex] / totalSceneWeight) - (scene.continues ? 0.4 : clipOverheadSeconds));
    plannedDuration = sceneDuration + (validateOnly ? 0.1 : 0.4);
    const elapsedSeconds = (Date.now() - (scenario.anchored === true ? plannedStart : startedAt)) / 1000;
    await page.waitForTimeout(Math.max(500, (sceneDuration - elapsedSeconds) * 1000));
    await clearCallout(page);
    await page.waitForTimeout(validateOnly ? 100 : 400);
  }
} finally {
  await closeLive().catch(() => {});
  await browser.close();
}

if (validateOnly) {
  console.log(`tutorial=${tutorialId}`);
  console.log(`tenant=${tenantName}`);
  console.log('scenario_validation=passed');
} else {
  const expectedClips = scenes.filter((scene) => !scene.continues).length;
  if (recordedVideoPaths.length !== expectedClips || recordedVideoPaths.some((videoPath) => !fs.existsSync(videoPath))) {
    throw new Error(`Playwright produced ${recordedVideoPaths.length} clips for ${expectedClips} tutorial contexts.`);
  }
  if (clipLeadIns.some((seconds) => seconds > 0)) {
    // Re-encode once: each clip's lead-in becomes a still of its first ready
    // frame (trim it off, then clone the first remaining frame back over the
    // same length), and the clips are joined. VP8 at a high bitrate: this is an
    // intermediate that render-tutorial.sh encodes to H.264 anyway.
    const inputs = recordedVideoPaths.flatMap((videoPath) => ['-i', videoPath]);
    const chains = clipLeadIns.map((leadIn, index) => (leadIn > 0
      ? `[${index}:v]fps=25,trim=start=${leadIn.toFixed(3)},setpts=PTS-STARTPTS,`
        + `tpad=start_duration=${leadIn.toFixed(3)}:start_mode=clone[v${index}]`
      : `[${index}:v]fps=25,setpts=PTS-STARTPTS[v${index}]`));
    const joined = clipLeadIns.map((_, index) => `[v${index}]`).join('');
    const filter = `${chains.join(';')};${joined}concat=n=${clipLeadIns.length}:v=1:a=0[out]`;
    execFileSync('ffmpeg', [
      '-hide_banner', '-loglevel', 'error', '-y', ...inputs,
      '-filter_complex', filter, '-map', '[out]',
      '-c:v', 'libvpx', '-b:v', '12M', '-crf', '4', '-deadline', 'good', '-cpu-used', '4', '-threads', '8',
      outputPath,
    ]);
    console.log(`clip_lead_ins=${clipLeadIns.map((seconds) => seconds.toFixed(2)).join(',')}`);
  } else if (recordedVideoPaths.length === 1) {
    fs.copyFileSync(recordedVideoPaths[0], outputPath);
  } else {
    const concatPath = path.join(videoDir, 'concat.txt');
    fs.writeFileSync(
      concatPath,
      recordedVideoPaths.map((videoPath) => `file '${videoPath.replaceAll("'", "'\\''")}'`).join('\n'),
    );
    execFileSync('ffmpeg', [
      '-hide_banner',
      '-loglevel',
      'error',
      '-y',
      '-f',
      'concat',
      '-safe',
      '0',
      '-i',
      concatPath,
      '-c',
      'copy',
      outputPath,
    ]);
  }
  console.log(`tutorial=${tutorialId}`);
  console.log(`tenant=${tenantName}`);
  console.log(`target_duration=${targetDuration.toFixed(2)}`);
  console.log(`silent_video=${outputPath}`);
  console.log(`raw_video_dir=${videoDir}`);
}
