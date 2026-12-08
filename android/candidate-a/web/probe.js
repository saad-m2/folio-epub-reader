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
const hostileResourceTargets = [
  'https://example.invalid/remote.json',
  'http://example.invalid/remote.json',
];
const HOSTILE_SETTLE_MS = 1500;
const HOSTILE_LOAD_TIMEOUT_MS = 10000;
const HOSTILE_NAVIGATION_SETTLE_MS = 700;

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
    lines.push(`Hostile blocked downloads: ${after.blockedDownloads} (no download triggered in this probe)`);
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
