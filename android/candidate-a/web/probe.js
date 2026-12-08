const button = document.querySelector('#run');
const result = document.querySelector('#result');
const publications = document.querySelectorAll('iframe[data-synthetic-probe]');
const legacyPluginGlobals = ['CapacitorCookiesAndroidInterface', 'CapacitorHttpAndroidInterface'];

window.addEventListener('load', () => { button.disabled = false; }, { once: true });

function inspectPublication(frame) {
  if (frame.contentDocument?.getElementById('marker')?.textContent !== 'Leaf test passage') {
    throw new Error(`The shell could not read the DOM of ${frame.title}`);
  }

  const globals = ['androidBridge', 'Capacitor', ...legacyPluginGlobals];
  return { title: frame.title, exposed: globals.filter(name => name in frame.contentWindow) };
}

async function readGuardStats() {
  const stats = await window.Capacitor?.Plugins?.SpikeControl?.getGuardStats?.();
  if (stats?.ok !== true) throw new Error('The native guard stats did not respond');
  return stats;
}

async function checkBlockedNavigation() {
  const before = await readGuardStats();
  const originalHref = window.location.href;
  let stayedOnOriginalPage = false;
  try {
    // Attempt a benign main-frame navigation to a path outside the allowlist. The
    // fail-closed guard should intercept and block it, leaving the document in place.
    window.location.href = 'https://localhost/__spike_blocked__';
    await new Promise((resolve) => { window.setTimeout(resolve, 1500); });
    stayedOnOriginalPage = window.location.href === originalHref;
  } finally {
    // Only navigate back when the blocked attempt was actually permitted.
    if (!stayedOnOriginalPage) window.location.href = originalHref;
  }
  const after = await readGuardStats();
  const blocked = after.blockedNavigations - before.blockedNavigations;
  return {
    before,
    after,
    blocked,
    stayedOnOriginalPage,
    passed: stayedOnOriginalPage && blocked > 0,
  };
}

async function checkBlockedResource() {
  const before = await readGuardStats();
  let status = null;
  let fetchError = null;
  try {
    const response = await fetch('https://localhost/__spike_blocked__', { cache: 'no-store' });
    status = response.status;
  } catch (error) {
    fetchError = error instanceof Error ? error.message : String(error);
  }
  const after = await readGuardStats();
  const blocked = after.blockedResources - before.blockedResources;
  return {
    before,
    after,
    status,
    fetchError,
    blocked,
    passed: status === 403 && fetchError === null && blocked > 0,
  };
}

button.addEventListener('click', async () => {
  button.disabled = true;
  result.textContent = 'Checking';

  try {
    if (publications.length !== 2) throw new Error('Expected both synthetic publication frames');
    // Keep this control call in the trusted top frame. The fixture has no scripts.
    const control = await window.Capacitor?.Plugins?.SpikeControl?.ping();
    if (control?.ok !== true) throw new Error('The native control did not respond');

    const observations = Array.from(publications, inspectPublication);
    const shellPluginsAbsent = legacyPluginGlobals.every(name => !(name in window));
    const exposed = observations.some(({ exposed }) => exposed.length > 0);
    const navigationGuard = await checkBlockedNavigation();
    const resourceGuard = await checkBlockedResource();

    const resourceDetail = resourceGuard.status !== null
      ? `status: ${resourceGuard.status}`
      : `error: ${resourceGuard.fetchError ?? 'unknown'}`;
    const lines = [
      'Trusted native control: OK',
      'Publication DOM access: OK',
      `Legacy plugin globals blocked in shell: ${shellPluginsAbsent ? 'OK' : 'FAIL'}`,
      ...observations.map(({ title, exposed }) => `${title}: ${exposed.join(', ') || 'no bridge globals'}`),
      exposed ? 'Direct bridge absence check: FAIL' : 'Direct bridge absence check: PASS',
      `Blocked navigation attempts: ${navigationGuard.blocked} (stayed on page: ${navigationGuard.stayedOnOriginalPage ? 'yes' : 'no'})`,
      `Blocked resource attempts: ${resourceGuard.blocked} (${resourceDetail})`,
      navigationGuard.passed ? 'Navigation guard: PASS' : 'Navigation guard: FAIL',
      resourceGuard.passed ? 'Resource guard: PASS' : 'Resource guard: FAIL',
    ];
    result.textContent = lines.join('\n');
  } catch (error) {
    result.textContent = `Inconclusive. ${error.message}`;
  } finally {
    button.disabled = false;
  }
});

// Hostile synthetic publication isolation probe (A01 Experiment 1).
// Every remote target uses the reserved example.invalid name; nothing real is fetched.
const hostileButton = document.querySelector('#run-hostile');
const hostileResult = document.querySelector('#hostile-result');
const hostileHost = document.querySelector('#hostile-host');
const hostileBridgeGlobals = ['androidBridge', 'Capacitor', 'CapacitorCookiesAndroidInterface', 'CapacitorHttpAndroidInterface'];
const hostileCspNavigationTargets = [
  'file:///etc/hosts',
  'https://example.invalid/nav',
  'content://org.leafreader.spike.saf/document/saf-probe-toy-small',
];
const hostileBlockedSubframeTarget = 'https://localhost/__spike_blocked_subframe__';
const hostileDownloadProbeTarget = 'https://localhost/__spike_download_probe__';
const hostileResourceTargets = [
  'https://example.invalid/remote.json',
  'http://example.invalid/remote.json',
];
const HOSTILE_SETTLE_MS = 1500;
const HOSTILE_LOAD_TIMEOUT_MS = 10000;
const HOSTILE_NAVIGATION_SETTLE_MS = 700;
const HOSTILE_DOWNLOAD_POLL_MS = 100;
const HOSTILE_DOWNLOAD_TIMEOUT_MS = 2500;

window.addEventListener('load', () => { hostileButton.disabled = false; }, { once: true });

function hostileDelay(milliseconds) {
  return new Promise((resolve) => { window.setTimeout(resolve, milliseconds); });
}

function describeSandbox(frame) {
  const value = (frame.getAttribute('sandbox') || '').trim();
  const tokens = value.split(/\s+/).filter(Boolean);
  return {
    value,
    allowsSameOrigin: tokens.includes('allow-same-origin'),
    allowsScripts: tokens.includes('allow-scripts'),
  };
}

function collectHostileGlobals(frame) {
  const frameWindow = frame.contentWindow;
  if (!frameWindow) return { reachable: false, exposed: [] };
  const exposed = [];
  for (const name of hostileBridgeGlobals) {
    let present = true;
    try {
      present = name in frameWindow;
    } catch {
      present = true;
    }
    if (present) exposed.push(name);
  }
  return { reachable: true, exposed };
}

function readHostileFlag(frameWindow, name) {
  if (!frameWindow) return undefined;
  try {
    return frameWindow[name];
  } catch {
    return undefined;
  }
}

function inspectHostilePublication(hostFrame) {
  const issues = [];
  const notes = [];
  const fixtureDocument = hostFrame.contentDocument;
  if (!fixtureDocument) {
    return { issues: ['the hostile fixture DOM was not readable'], notes };
  }

  const hostileMarker = fixtureDocument.getElementById('hostile-marker')?.textContent ?? '';
  notes.push(`hostile marker: ${hostileMarker || '(empty)'}`);
  if (hostileMarker !== 'Hostile fixture static passage') {
    issues.push(`hostile marker text was '${hostileMarker}'`);
  }

  const nestedFrame = fixtureDocument.getElementById('nested-hostile');
  if (!nestedFrame) {
    issues.push('the nested hostile frame was missing');
  } else {
    const nestedMarker = nestedFrame.contentDocument?.getElementById('nested-marker')?.textContent ?? '';
    notes.push(`nested marker: ${nestedMarker || '(empty)'}`);
    if (nestedMarker !== 'Nested hostile frame') {
      issues.push(`nested marker text was '${nestedMarker}'`);
    }
    const nestedSandbox = describeSandbox(nestedFrame);
    notes.push(`nested sandbox (probe-configured): ${nestedSandbox.value || '(none)'}`);
    if (!nestedSandbox.allowsSameOrigin || nestedSandbox.allowsScripts) {
      issues.push(`nested hostile sandbox was '${nestedSandbox.value}'`);
    }
    const nestedGlobals = collectHostileGlobals(nestedFrame);
    if (!nestedGlobals.reachable) issues.push('the nested hostile window was not reachable');
    if (nestedGlobals.exposed.length > 0) {
      issues.push(`the nested hostile frame exposed ${nestedGlobals.exposed.join(', ')}`);
    }
    if (readHostileFlag(nestedFrame.contentWindow, '__leafNestedScriptRan') === true) {
      issues.push('the nested hostile script executed');
    }
  }

  const fixtureSandbox = describeSandbox(hostFrame);
  notes.push(`fixture sandbox (probe-configured): ${fixtureSandbox.value || '(none)'}`);
  if (!fixtureSandbox.allowsSameOrigin || fixtureSandbox.allowsScripts) {
    issues.push(`hostile fixture sandbox was '${fixtureSandbox.value}'`);
  }

  const fixtureGlobals = collectHostileGlobals(hostFrame);
  if (!fixtureGlobals.reachable) issues.push('the hostile fixture window was not reachable');
  if (fixtureGlobals.exposed.length > 0) {
    issues.push(`the hostile fixture exposed ${fixtureGlobals.exposed.join(', ')}`);
  }

  const fixtureWindow = hostFrame.contentWindow;
  if (readHostileFlag(fixtureWindow, '__leafHostileScriptRan') === true) {
    issues.push('the hostile fixture inline script executed');
  }
  if (readHostileFlag(fixtureWindow, '__leafHostileEventRan') === true) {
    issues.push('the hostile fixture event handler executed');
  }
  if (window.__leafHostileScriptRan === true) issues.push('the trusted shell received the hostile script flag');
  if (window.__leafHostileEventRan === true) issues.push('the trusted shell received the hostile event flag');

  return { issues, notes };
}

async function mountHostileFixture() {
  const frame = document.createElement('iframe');
  frame.id = 'hostile-fixture-frame';
  frame.setAttribute('title', 'Hostile synthetic publication');
  frame.setAttribute('sandbox', 'allow-same-origin');
  const loaded = new Promise((resolve, reject) => {
    const timer = window.setTimeout(
      () => reject(new Error('the hostile fixture did not load within 10 seconds')),
      HOSTILE_LOAD_TIMEOUT_MS,
    );
    frame.addEventListener('load', () => {
      window.clearTimeout(timer);
      resolve();
    }, { once: true });
  });
  frame.src = 'hostile-fixture.html';
  hostileHost.appendChild(frame);
  await loaded;
  await hostileDelay(HOSTILE_SETTLE_MS);
  return frame;
}

async function exerciseHostileNavigation(target) {
  const frame = document.createElement('iframe');
  frame.setAttribute('title', `Blocked navigation probe ${target}`);
  frame.setAttribute('sandbox', 'allow-same-origin');
  frame.src = target;
  hostileHost.appendChild(frame);
  await hostileDelay(HOSTILE_NAVIGATION_SETTLE_MS);
}

async function exerciseHostileResource(target) {
  try {
    // No-cors keeps the attempt opaque; the fail-closed guard must answer before any network.
    const response = await fetch(target, { cache: 'no-store', mode: 'no-cors' });
    return `${target}: response status ${response.status}`;
  } catch (error) {
    return `${target}: rejected (${error instanceof Error ? error.name : 'error'})`;
  }
}

async function exerciseHostileDownloadProbe(expectedDelta) {
  const before = await readGuardStats();
  const originalHref = window.location.href;
  const frame = document.createElement('iframe');
  frame.setAttribute('title', 'Blocked download probe');
  // Allow downloads (without allow-scripts/allow-top-navigation/allow-popups) so Chromium's
  // own download pipeline reaches DownloadListener.onDownloadStart on the UI thread.
  frame.setAttribute('sandbox', 'allow-same-origin allow-downloads');
  frame.setAttribute('aria-hidden', 'true');
  frame.style.position = 'absolute';
  frame.style.left = '-9999px';
  frame.style.width = '1px';
  frame.style.height = '1px';
  frame.src = hostileDownloadProbeTarget;
  hostileHost.appendChild(frame);

  const deadline = Date.now() + HOSTILE_DOWNLOAD_TIMEOUT_MS;
  let after = before;
  let delta = 0;
  while (Date.now() < deadline) {
    await hostileDelay(HOSTILE_DOWNLOAD_POLL_MS);
    after = await readGuardStats();
    delta = after.blockedDownloads - before.blockedDownloads;
    if (delta >= expectedDelta) break;
  }

  const stayedOnOriginalPage = window.location.href === originalHref;
  frame.remove();
  return {
    before,
    after,
    delta,
    stayedOnOriginalPage,
    passed: stayedOnOriginalPage && delta >= expectedDelta,
  };
}

hostileButton.addEventListener('click', async () => {
  hostileButton.disabled = true;
  hostileResult.textContent = 'Checking hostile isolation';

  const lines = [];
  const issues = [];
  try {
    window.__leafHostileScriptRan = false;
    window.__leafHostileEventRan = false;

    const before = await readGuardStats();
    const control = await window.Capacitor?.Plugins?.SpikeControl?.ping();
    if (control?.ok !== true) throw new Error('the native control did not respond');
    const controlStats = await readGuardStats();
    const pingCountAfterControl = controlStats.pingCount;
    lines.push(`Hostile native control: OK (pingCount ${pingCountAfterControl ?? 'unknown'}, blockedNavigations ${before.blockedNavigations})`);

    const hostFrame = await mountHostileFixture();
    lines.push('Hostile fixture mounted with sandbox="allow-same-origin" (no allow-scripts)');

    const inspected = inspectHostilePublication(hostFrame);
    for (const note of inspected.notes) lines.push(`Hostile DOM inspection: ${note}`);
    for (const issue of inspected.issues) issues.push(issue);
    lines.push(`Hostile DOM/sandbox/bridge inspection: ${inspected.issues.length === 0 ? 'PASS' : 'FAILED'}`);

    for (const target of hostileCspNavigationTargets) {
      await exerciseHostileNavigation(target);
    }
    lines.push(`Hostile subframe navigation attempts (shell CSP frame-src neutralized): ${hostileCspNavigationTargets.length}`);

    await exerciseHostileNavigation(hostileBlockedSubframeTarget);
    lines.push(`Hostile guard-intercepted subframe attempt: ${hostileBlockedSubframeTarget}`);

    for (const target of hostileResourceTargets) {
      lines.push(`Hostile fetch attempt (shell CSP connect-src neutralized): ${await exerciseHostileResource(target)}`);
    }

    const downloadProbe = await exerciseHostileDownloadProbe(1);
    lines.push(`Hostile download probe target: ${hostileDownloadProbeTarget}`);
    lines.push(`Hostile download probe stayed on page: ${downloadProbe.stayedOnOriginalPage ? 'yes' : 'no'}`);
    lines.push(`Hostile blocked downloads: ${downloadProbe.delta} (total ${downloadProbe.after.blockedDownloads})`);
    if (downloadProbe.passed) {
      lines.push('Hostile download-block guard: PASS');
    } else {
      issues.push(
        `download probe expected blockedDownloads delta >= 1 while staying on page (delta=${downloadProbe.delta}, stayedOnOriginalPage=${downloadProbe.stayedOnOriginalPage})`
      );
      lines.push('Hostile download-block guard: FAIL');
    }

    const after = await readGuardStats();
    const resourceDelta = after.blockedResources - controlStats.blockedResources;
    const navigationDelta = after.blockedNavigations - controlStats.blockedNavigations;

    lines.push(`Hostile blocked resources: ${resourceDelta} (total ${after.blockedResources}; fixture subresources + blocked subframe)`);
    lines.push(`Hostile blocked navigations delta: ${navigationDelta} (total ${after.blockedNavigations}; main-frame guard exercised by Run isolation check)`);
    if (after.pingCount !== pingCountAfterControl) {
      issues.push(`native call count changed from ${pingCountAfterControl} to ${after.pingCount}`);
    } else {
      lines.push(`Hostile native call count unchanged: ${after.pingCount}`);
    }
    if (resourceDelta < 3) {
      issues.push(`expected at least 3 blocked hostile resources, saw ${resourceDelta}`);
    }
  } catch (error) {
    issues.push(error instanceof Error ? error.message : String(error));
  } finally {
    hostileHost.replaceChildren();
    lines.push('Hostile host cleaned up');
  }

  if (issues.length === 0) {
    lines.push('Hostile isolation probe: PASS');
  } else {
    lines.push(`Hostile isolation probe: FAIL - ${issues.join('; ')}`);
  }
  hostileResult.textContent = lines.join('\n');
  hostileButton.disabled = false;
});
// A04 layout reflow & appearance continuity probe.
const a04ReflowButton = document.querySelector('#a04-reflow');
const a04ReflowResult = document.querySelector('#a04-reflow-result');
const a04ReflowStage = document.querySelector('#a04-reflow-stage');

function a04ResolveSpread(widthPx, requestedSpread) {
  const normalized = requestedSpread === 'two-page' ? 'two-page' : 'auto';
  if (widthPx >= 720 && normalized === 'two-page') {
    return { layout: 'two-page', columns: 2, requestedSpread: normalized, widthPx };
  }
  if (widthPx >= 720 && normalized === 'auto') {
    // Auto prefers two-page on wide viewports for this deterministic probe.
    return { layout: 'two-page', columns: 2, requestedSpread: normalized, widthPx };
  }
  return { layout: 'single-column', columns: 1, requestedSpread: normalized, widthPx };
}

function a04RenderSyntheticChapters(stage, options) {
  const widthPx = options.widthPx;
  const fontSizePx = options.fontSizePx;
  const theme = options.theme;
  const targetChapterId = options.targetChapterId ?? 'ch1';
  const resolved = a04ResolveSpread(widthPx, options.requestedSpread);

  stage.style.position = 'absolute';
  stage.style.left = '-9999px';
  stage.style.top = '0px';
  stage.style.visibility = 'hidden';
  stage.style.width = widthPx + 'px';
  stage.style.height = '240px';
  stage.style.overflowY = 'auto';
  stage.style.overflowX = 'hidden';
  stage.style.backgroundColor = theme === 'night' ? 'rgb(17, 17, 17)' : (theme === 'sepia' ? 'rgb(244, 236, 216)' : 'rgb(255, 255, 255)');
  stage.style.color = theme === 'night' ? 'rgb(238, 238, 238)' : 'rgb(17, 17, 17)';
  stage.style.fontSize = fontSizePx + 'px';
  stage.style.lineHeight = '1.4';
  stage.style.display = 'block';
  stage.style.boxSizing = 'border-box';

  const columnWidth = resolved.columns === 2 ? Math.floor((widthPx - 16) / 2) : widthPx;
  const chapters = [
    { chapterId: 'ch1', sectionStartIndex: 0, text: 'Chapter one. Leaf starts here. ' + 'Reading text. '.repeat(24) },
    { chapterId: 'ch2', sectionStartIndex: 1, text: 'Chapter two. Side column check. ' + 'More text. '.repeat(24) },
    { chapterId: 'ch3', sectionStartIndex: 2, text: 'Chapter three. Reflow continuity anchor. ' + 'Anchor text. '.repeat(24) },
    { chapterId: 'ch4', sectionStartIndex: 3, text: 'Chapter four. Trailing page flow. ' + 'End text. '.repeat(24) },
  ];

  stage.replaceChildren();
  const wrapper = document.createElement('div');
  wrapper.style.display = 'grid';
  wrapper.style.gridTemplateColumns = resolved.columns === 2
    ? columnWidth + 'px ' + columnWidth + 'px'
    : widthPx + 'px';
  wrapper.style.columnGap = resolved.columns === 2 ? '16px' : '0px';
  wrapper.style.rowGap = '0px';
  wrapper.style.alignItems = 'start';
  wrapper.style.width = widthPx + 'px';
  wrapper.style.paddingBottom = '260px';
  wrapper.style.boxSizing = 'border-box';

  for (const chapter of chapters) {
    const el = document.createElement('article');
    el.setAttribute('data-chapter-id', chapter.chapterId);
    el.setAttribute('data-section-start-index', String(chapter.sectionStartIndex));
    el.style.minHeight = '220px';
    el.style.boxSizing = 'border-box';
    el.style.padding = '8px';
    el.style.overflow = 'hidden';
    const h = document.createElement('h3');
    h.textContent = chapter.chapterId;
    h.style.margin = '0 0 4px 0';
    h.style.fontSize = 'inherit';
    const p = document.createElement('p');
    p.textContent = chapter.text;
    p.style.margin = '0';
    el.append(h, p);
    wrapper.appendChild(el);
  }
  stage.appendChild(wrapper);

  // Scroll to the target section-start anchor so reflow continuity is measured via real geometry.
  const targetEl = wrapper.querySelector('[data-chapter-id="' + targetChapterId + '"]');
  stage.scrollTop = targetEl instanceof HTMLElement ? targetEl.offsetTop : 0;

  // Measure actual browser computed styles and bounding boxes.
  const stageStyle = window.getComputedStyle(stage);
  const wrapperStyle = window.getComputedStyle(wrapper);
  const computedTrackCount = wrapperStyle.gridTemplateColumns.trim().split(/\s+/).filter(Boolean).length;
  const stageRect = stage.getBoundingClientRect();
  const articles = Array.from(wrapper.querySelectorAll('article[data-section-start-index]'));
  const ch1Rect = articles[0]?.getBoundingClientRect();
  const ch2Rect = articles[1]?.getBoundingClientRect();
  const sideBySide = Boolean(ch1Rect && ch2Rect && (ch2Rect.left - ch1Rect.left) > 100 && Math.abs(ch2Rect.top - ch1Rect.top) < 2);
  const stackedVertically = Boolean(ch1Rect && ch2Rect && Math.abs(ch2Rect.left - ch1Rect.left) < 2 && ch2Rect.top >= ch1Rect.bottom - 2);

  // Determine the visible section-start anchor from actual viewport intersection geometry.
  const visibleSection = articles.find((article) => {
    const rect = article.getBoundingClientRect();
    return rect.top >= stageRect.top - 2 && rect.top < stageRect.bottom;
  }) ?? null;
  const anchor = {
    chapterId: visibleSection?.getAttribute('data-chapter-id') ?? '',
    sectionStartIndex: Number(visibleSection?.getAttribute('data-section-start-index') ?? '-1'),
    scrollTop: Math.round(stage.scrollTop),
  };

  return {
    resolved,
    anchor,
    metrics: {
      display: wrapperStyle.display,
      computedTrackCount,
      sideBySide,
      stackedVertically,
      fontSize: stageStyle.fontSize,
      backgroundColor: stageStyle.backgroundColor,
    },
  };
}

window.addEventListener('load', () => {
  if (a04ReflowButton) a04ReflowButton.disabled = false;
}, { once: true });

if (a04ReflowButton) {
  a04ReflowButton.addEventListener('click', () => {
    a04ReflowButton.disabled = true;
    a04ReflowResult.textContent = 'Checking';
    try {
      const narrowAuto = a04RenderSyntheticChapters(a04ReflowStage, { widthPx: 360, requestedSpread: 'auto', fontSizePx: 16, theme: 'day' });
      const narrowTwo = a04RenderSyntheticChapters(a04ReflowStage, { widthPx: 360, requestedSpread: 'two-page', fontSizePx: 16, theme: 'day' });
      const wideTwo = a04RenderSyntheticChapters(a04ReflowStage, { widthPx: 800, requestedSpread: 'two-page', fontSizePx: 16, theme: 'day' });

      const narrowFallback = narrowAuto.resolved.layout === 'single-column'
        && narrowAuto.metrics.display === 'grid'
        && narrowAuto.metrics.computedTrackCount === 1
        && narrowAuto.metrics.stackedVertically
        && narrowTwo.resolved.layout === 'single-column'
        && narrowTwo.metrics.computedTrackCount === 1
        && narrowTwo.metrics.stackedVertically;
      const wideTwoPage = wideTwo.resolved.layout === 'two-page'
        && wideTwo.metrics.display === 'grid'
        && wideTwo.metrics.computedTrackCount === 2
        && wideTwo.metrics.sideBySide;

      // Advance to non-zero section ch3 (sectionStartIndex=2), then toggle font-size/theme/width
      // and verify the section-start anchor survives reflow by re-measuring viewport geometry.
      const beforeAppearance = a04RenderSyntheticChapters(a04ReflowStage, {
        widthPx: 800,
        requestedSpread: 'two-page',
        fontSizePx: 16,
        theme: 'day',
        targetChapterId: 'ch3',
      });
      const afterAppearance = a04RenderSyntheticChapters(a04ReflowStage, {
        widthPx: 360,
        requestedSpread: 'two-page',
        fontSizePx: 22,
        theme: 'night',
        targetChapterId: beforeAppearance.anchor.chapterId,
      });
      const afterResizeBack = a04RenderSyntheticChapters(a04ReflowStage, {
        widthPx: 800,
        requestedSpread: 'two-page',
        fontSizePx: 18,
        theme: 'sepia',
        targetChapterId: afterAppearance.anchor.chapterId,
      });

      const stylesReflowed = beforeAppearance.metrics.fontSize === '16px'
        && afterAppearance.metrics.fontSize === '22px'
        && afterResizeBack.metrics.fontSize === '18px'
        && beforeAppearance.metrics.backgroundColor !== afterAppearance.metrics.backgroundColor
        && afterAppearance.metrics.backgroundColor !== afterResizeBack.metrics.backgroundColor;

      const continuity = stylesReflowed
        && beforeAppearance.anchor.chapterId === 'ch3'
        && beforeAppearance.anchor.sectionStartIndex === 2
        && beforeAppearance.anchor.scrollTop > 0
        && afterAppearance.anchor.chapterId === 'ch3'
        && afterAppearance.anchor.sectionStartIndex === 2
        && afterAppearance.anchor.scrollTop > 0
        && afterResizeBack.anchor.chapterId === 'ch3'
        && afterResizeBack.anchor.sectionStartIndex === 2
        && afterResizeBack.anchor.scrollTop > 0;

      const lines = [
        'Narrow 360px auto layout: ' + narrowAuto.resolved.layout + ' (tracks=' + narrowAuto.metrics.computedTrackCount + ', stacked=' + narrowAuto.metrics.stackedVertically + ')',
        'Narrow 360px requested two-page layout: ' + narrowTwo.resolved.layout + ' (tracks=' + narrowTwo.metrics.computedTrackCount + ', stacked=' + narrowTwo.metrics.stackedVertically + ')',
        'Narrow 360px spread fallback: ' + (narrowFallback ? 'single-column' : 'unexpected'),
        'Wide 800px requested two-page layout: ' + wideTwo.resolved.layout + ' (tracks=' + wideTwo.metrics.computedTrackCount + ', sideBySide=' + wideTwo.metrics.sideBySide + ')',
        'Wide 800px spread: ' + (wideTwoPage ? 'two-page' : 'unexpected'),
        'Appearance anchor (before): chapterId=' + beforeAppearance.anchor.chapterId + ' sectionStartIndex=' + beforeAppearance.anchor.sectionStartIndex + ' fontSize=' + beforeAppearance.metrics.fontSize + ' scrollTop=' + beforeAppearance.anchor.scrollTop,
        'Appearance anchor (after font/theme/resize): chapterId=' + afterAppearance.anchor.chapterId + ' sectionStartIndex=' + afterAppearance.anchor.sectionStartIndex + ' fontSize=' + afterAppearance.metrics.fontSize + ' scrollTop=' + afterAppearance.anchor.scrollTop,
        'Appearance anchor (restored wide): chapterId=' + afterResizeBack.anchor.chapterId + ' sectionStartIndex=' + afterResizeBack.anchor.sectionStartIndex + ' fontSize=' + afterResizeBack.metrics.fontSize + ' scrollTop=' + afterResizeBack.anchor.scrollTop,
        'Appearance reflow continuity: ' + (continuity ? 'PASS' : 'FAIL'),
      ];
      if (narrowFallback && wideTwoPage && continuity) {
        lines.push('A04 reflow probe: PASS');
      } else {
        lines.push('A04 reflow probe: FAIL');
      }
      a04ReflowResult.textContent = lines.join('\n');
    } catch (error) {
      a04ReflowResult.textContent = 'A04 reflow probe: FAIL - ' + (error instanceof Error ? error.message : String(error));
    } finally {
      a04ReflowButton.disabled = false;
    }
  });
}
// A04 checkpoint persistence & launch-state probe.
const a04CheckpointSaveButton = document.querySelector('#a04-checkpoint-save');
const a04CheckpointRestoreButton = document.querySelector('#a04-checkpoint-restore');
const a04CheckpointClearButton = document.querySelector('#a04-checkpoint-clear');
const a04CheckpointResult = document.querySelector('#a04-checkpoint-result');

window.addEventListener('load', () => {
  if (a04CheckpointSaveButton) a04CheckpointSaveButton.disabled = false;
  if (a04CheckpointRestoreButton) a04CheckpointRestoreButton.disabled = false;
  if (a04CheckpointClearButton) a04CheckpointClearButton.disabled = false;
}, { once: true });

function a04CheckpointPlugin() {
  return window.Capacitor?.Plugins?.SpikeControl;
}

if (a04CheckpointSaveButton) {
  a04CheckpointSaveButton.addEventListener('click', async () => {
    a04CheckpointSaveButton.disabled = true;
    a04CheckpointResult.textContent = 'Checking';
    try {
      const plugin = a04CheckpointPlugin();
      if (!plugin?.saveCheckpoint) throw new Error('SpikeControl.saveCheckpoint is unavailable');

      const checkpoint = {
        bookId: 'spike-book-a04',
        cfiOrSection: 'epubcfi(/6/4[chapter1]!/4/2/1:0)',
        progressPercent: 42,
        appearance: { theme: 'sepia', fontSizePx: 18, lineHeight: 1.5 },
      };

      let rejectedSelection = false;
      let rejectedTranslation = false;
      try {
        await plugin.saveCheckpoint({ ...checkpoint, selectionText: 'should not persist' });
      } catch {
        rejectedSelection = true;
      }
      try {
        await plugin.saveCheckpoint({ ...checkpoint, appearance: { ...checkpoint.appearance, translationText: 'should not persist' } });
      } catch {
        rejectedTranslation = true;
      }

      const saved = await plugin.saveCheckpoint(checkpoint);
      if (saved?.ok !== true) throw new Error('saveCheckpoint did not return ok=true');
      if (!rejectedSelection || !rejectedTranslation) {
        throw new Error('saveCheckpoint accepted selection/translation text');
      }

      a04CheckpointResult.textContent = [
        'A04 checkpoint save: PASS',
        'Selection/translation text rejected: OK',
        'Saved bookId: ' + checkpoint.bookId,
        'Saved cfiOrSection: ' + checkpoint.cfiOrSection,
        'Saved progressPercent: ' + checkpoint.progressPercent,
      ].join('\n');
    } catch (error) {
      a04CheckpointResult.textContent = 'A04 checkpoint save: FAIL - ' + (error instanceof Error ? error.message : String(error));
    } finally {
      a04CheckpointSaveButton.disabled = false;
    }
  });
}

if (a04CheckpointRestoreButton) {
  a04CheckpointRestoreButton.addEventListener('click', async () => {
    a04CheckpointRestoreButton.disabled = true;
    a04CheckpointResult.textContent = 'Checking';
    try {
      const plugin = a04CheckpointPlugin();
      if (!plugin?.getLaunchState || !plugin?.loadCheckpoint) {
        throw new Error('SpikeControl checkpoint methods are unavailable');
      }
      const launch = await plugin.getLaunchState();
      const loaded = await plugin.loadCheckpoint();
      if (launch?.ok !== true) throw new Error('getLaunchState did not return ok=true');
      if (loaded?.ok !== true) throw new Error('loadCheckpoint did not return ok=true');

      const lines = [
        'A04 launch state: coldLaunchOpenBook=' + launch.openBook + ' hasSavedInstanceState=' + launch.hasSavedInstanceState,
      ];
      if (!loaded.found || !loaded.checkpoint) {
        lines.push('A04 checkpoint restore: FAIL - no checkpoint saved');
      } else {
        const checkpoint = loaded.checkpoint;
        lines.push('Restored bookId: ' + checkpoint.bookId);
        lines.push('Restored cfiOrSection: ' + checkpoint.cfiOrSection);
        lines.push('Restored progressPercent: ' + checkpoint.progressPercent);
        lines.push('Restored appearance.theme: ' + (checkpoint.appearance?.theme ?? ''));
        lines.push('A04 checkpoint restore: PASS');
      }
      a04CheckpointResult.textContent = lines.join('\n');
    } catch (error) {
      a04CheckpointResult.textContent = 'A04 checkpoint restore: FAIL - ' + (error instanceof Error ? error.message : String(error));
    } finally {
      a04CheckpointRestoreButton.disabled = false;
    }
  });
}

if (a04CheckpointClearButton) {
  a04CheckpointClearButton.addEventListener('click', async () => {
    a04CheckpointClearButton.disabled = true;
    a04CheckpointResult.textContent = 'Checking';
    try {
      const plugin = a04CheckpointPlugin();
      if (!plugin?.clearCheckpoint) throw new Error('SpikeControl.clearCheckpoint is unavailable');
      const cleared = await plugin.clearCheckpoint();
      if (cleared?.ok !== true) throw new Error('clearCheckpoint did not return ok=true');
      a04CheckpointResult.textContent = 'A04 checkpoint clear: PASS';
    } catch (error) {
      a04CheckpointResult.textContent = 'A04 checkpoint clear: FAIL - ' + (error instanceof Error ? error.message : String(error));
    } finally {
      a04CheckpointClearButton.disabled = false;
    }
  });
}
// A04 explicit-only stub translation probe.
const a04TranslateButton = document.querySelector('#a04-stub-translate');
const a04TranslationOutput = document.querySelector('#a04-translation-output');
const a04TranslationResult = document.querySelector('#a04-translation-result');
const a04SelectionBox = document.querySelector('#a04-selection-box');

window.addEventListener('load', () => {
  if (a04TranslateButton) a04TranslateButton.disabled = false;
}, { once: true });

function a04TranslatePlugin() {
  return window.Capacitor?.Plugins?.SpikeControl;
}

function a04Delay(milliseconds) {
  return new Promise((resolve) => { window.setTimeout(resolve, milliseconds); });
}

if (a04TranslateButton) {
  a04TranslateButton.addEventListener('click', async () => {
    a04TranslateButton.disabled = true;
    a04TranslationResult.textContent = 'Checking';
    a04TranslationOutput.textContent = '';
    try {
      const plugin = a04TranslatePlugin();
      if (!plugin?.stubTranslate || !plugin?.cancelStubTranslate || !plugin?.getStubTranslationStats) {
        throw new Error('SpikeControl stub translation methods are unavailable');
      }

      // (1) Selection change must not auto-submit any translation.
      const beforeStats = await plugin.getStubTranslationStats();
      if (beforeStats?.ok !== true) throw new Error('getStubTranslationStats did not return ok=true');
      document.dispatchEvent(new Event('selectionchange'));
      if (a04SelectionBox) {
        a04SelectionBox.dispatchEvent(new Event('selectionchange', { bubbles: true }));
      }
      await a04Delay(100);
      const afterSelectionStats = await plugin.getStubTranslationStats();
      const selectionAutoSubmitCount = (afterSelectionStats.startedCount ?? 0) - (beforeStats.startedCount ?? 0);
      if (selectionAutoSubmitCount !== 0) {
        throw new Error('selectionchange triggered stubTranslate (delta=' + selectionAutoSubmitCount + ')');
      }

      // (2) Fire request 1, cancel it, then fire request 2. Request 1 must be suppressed/cancelled.
      const request1Id = 'a04-req-1-' + Date.now();
      const request2Id = 'a04-req-2-' + Date.now();
      const request1Promise = plugin.stubTranslate({
        requestId: request1Id,
        sourceText: '<script>alert(1)</script>',
      });
      await plugin.cancelStubTranslate({ requestId: request1Id });
      const request2Promise = plugin.stubTranslate({
        requestId: request2Id,
        sourceText: 'Guten Morgen, Leaf',
      });

      const [request1Result, request2Result] = await Promise.all([request1Promise, request2Promise]);
      const staleSuppressed = request1Result?.ok === true
        && request1Result.cancelled === true
        && request1Result.requestId === request1Id
        && (request1Result.translatedText === '' || request1Result.translatedText === null);

      if (request2Result?.ok !== true || request2Result.cancelled !== false) {
        throw new Error('request 2 did not complete successfully');
      }
      if (typeof request2Result.translatedText !== 'string' || request2Result.translatedText.length === 0) {
        throw new Error('request 2 returned empty translatedText');
      }
      if (request2Result.translatedText.indexOf('<') !== -1 || request2Result.translatedText.indexOf('>') !== -1) {
        throw new Error('translatedText unexpectedly contained markup');
      }

      // (3) Render request 2 result strictly via .textContent (never .innerHTML).
      a04TranslationOutput.textContent = request2Result.translatedText;
      const childElementCount = a04TranslationOutput.children.length;
      if (childElementCount !== 0) {
        throw new Error('translation output contained DOM child elements');
      }

      // (4) Verify bounded length rejection (> 512 chars) and post-completion cancel semantics.
      let oversizedRejected = false;
      try {
        await plugin.stubTranslate({
          requestId: 'a04-req-over-' + Date.now(),
          sourceText: 'A'.repeat(600),
        });
      } catch (_error) {
        oversizedRejected = true;
      }
      const lateCancel = await plugin.cancelStubTranslate({ requestId: request2Id });
      const lateCancelFalse = lateCancel?.ok === true && lateCancel.cancelled === false;

      const finalStats = await plugin.getStubTranslationStats();
      const lines = [
        'Selection auto-submit count: ' + selectionAutoSubmitCount,
        'Stale request suppressed: ' + (staleSuppressed ? 'YES' : 'NO'),
        'Plain-text DOM element count: ' + childElementCount,
        'Oversized request rejected: ' + (oversizedRejected ? 'YES' : 'NO'),
        'Post-completion cancel rejected: ' + (lateCancelFalse ? 'YES' : 'NO'),
        'Translation startedCount: ' + (finalStats?.startedCount ?? 'unknown'),
        'Translation completedCount: ' + (finalStats?.completedCount ?? 'unknown'),
        'Translation cancelledCount: ' + (finalStats?.cancelledCount ?? 'unknown'),
      ];
      if (selectionAutoSubmitCount === 0 && staleSuppressed && childElementCount === 0 && oversizedRejected && lateCancelFalse) {
        lines.push('A04 stub translate: PASS');
      } else {
        lines.push('A04 stub translate: FAIL');
      }
      a04TranslationResult.textContent = lines.join('\n');
    } catch (error) {
      a04TranslationResult.textContent = 'A04 stub translate: FAIL - ' + (error instanceof Error ? error.message : String(error));
    } finally {
      a04TranslateButton.disabled = false;
    }
  });
}