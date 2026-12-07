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
