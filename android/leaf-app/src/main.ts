import {
  createLeafAndroidBridge,
  type LeafAndroidBridge,
  type LeafBridgePlugin,
} from "./bridge/android-bridge";

function byId<T extends HTMLElement>(id: string): T {
  const element = document.getElementById(id);
  if (!element) {
    throw new Error(`Missing required element: ${id}`);
  }
  return element as T;
}

function setText(id: string, value: string): void {
  byId<HTMLElement>(id).textContent = value;
}

function setVerifyResult(message: string, state: "idle" | "pass" | "error"): void {
  const el = byId<HTMLElement>("verify-result");
  el.textContent = message;
  el.dataset.state = state === "error" ? "error" : "ok";
}

function formatSettingsSummary(value: {
  mode?: string;
  pageLayout?: string;
  appearance?: { theme: string; fontFamily: string; fontSize: number };
}): string {
  const mode = value.mode ?? "continuous";
  const layout = value.pageLayout ?? "single";
  const theme = value.appearance?.theme ?? "system";
  const font = value.appearance?.fontFamily ?? "Georgia";
  const size = value.appearance?.fontSize ?? 18;
  return `${mode}, ${layout}, ${theme}, ${font} ${size}px`;
}

async function renderLiveStatus(bridge: LeafAndroidBridge): Promise<void> {
  const [launch, library, settings, guard] = await Promise.all([
    bridge.getLaunchState(),
    bridge.listLibrary(),
    bridge.getSettings(),
    bridge.getGuardStats(),
  ]);

  if (launch.ok) {
    const destination = launch.value.coldLaunchOpensLibrary ? "Library" : "Restore";
    const saved = launch.value.hasSavedInstanceState ? "saved instance" : "cold launch";
    setText("launch-state", `${destination} (${saved})`);
    setText("book-count", String(launch.value.bookCount));
  } else {
    setText("launch-state", `Unavailable (${launch.error.code})`);
    setText("book-count", "Unavailable");
  }

  if (library.ok) {
    setText("book-count", String(library.value.length));
  } else if (!launch.ok) {
    setText("book-count", "Unavailable");
  }

  if (settings.ok) {
    setText("settings-state", formatSettingsSummary(settings.value));
  } else {
    setText("settings-state", `Unavailable (${settings.error.code})`);
  }

  if (guard.ok) {
    setText(
      "guard-state",
      `nav ${guard.value.blockedNavigations}, res ${guard.value.blockedResources}, dl ${guard.value.blockedDownloads}`,
    );
  } else {
    setText("guard-state", `Unavailable (${guard.error.code})`);
  }
}

function makeFakePlugin(overrides: Partial<LeafBridgePlugin> = {}): LeafBridgePlugin {
  const base: LeafBridgePlugin = {
    async getLaunchState() {
      return {
        ok: true,
        value: { hasSavedInstanceState: false, coldLaunchOpensLibrary: true, bookCount: 0 },
      };
    },
    async listLibrary() {
      return { ok: true, value: [] };
    },
    async getBookDetails() {
      return { ok: false, error: { code: "NOT_FOUND", correlationId: crypto.randomUUID() } };
    },
    async openSession() {
      return { ok: false, error: { code: "NOT_FOUND", correlationId: crypto.randomUUID() } };
    },
    async closeSession() {
      return { ok: false, error: { code: "NOT_FOUND", correlationId: crypto.randomUUID() } };
    },
    async saveLocator() {
      return { ok: false, error: { code: "NOT_FOUND", correlationId: crypto.randomUUID() } };
    },
    async removeBook() {
      return { ok: false, error: { code: "NOT_FOUND", correlationId: crypto.randomUUID() } };
    },
    async getSettings() {
      return { ok: true, value: {} };
    },
    async saveSettings(request: unknown) {
      return { ok: true, value: request };
    },
    async listFonts() {
      return { ok: true, value: [] };
    },
    async getGuardStats() {
      return {
        ok: true,
        value: { blockedNavigations: 0, blockedResources: 0, blockedDownloads: 0 },
      };
    },
  };
  return { ...base, ...overrides };
}

async function runSelfCheck(bridge: LeafAndroidBridge): Promise<void> {
  const checks: string[] = [];

  const launch = await bridge.getLaunchState();
  checks.push(launch.ok ? "launch:ok" : `launch:${launch.error.code}`);

  const library = await bridge.listLibrary();
  checks.push(library.ok ? "library:ok" : `library:${library.error.code}`);

  const settings = await bridge.getSettings();
  checks.push(settings.ok ? "settings:ok" : `settings:${settings.error.code}`);

  const guard = await bridge.getGuardStats();
  checks.push(guard.ok ? "guard:ok" : `guard:${guard.error.code}`);

  // Confirm malformed native payloads are rejected (leaked documentUri/filePath).
  const leakingPlugin = makeFakePlugin({
    async getLaunchState() {
      return {
        ok: true,
        value: {
          hasSavedInstanceState: false,
          coldLaunchOpensLibrary: true,
          bookCount: 1,
          documentUri: "content://com.android.providers/secret/book.epub",
        },
      };
    },
  });
  const leakingBridge = createLeafAndroidBridge(leakingPlugin);
  const leaked = await leakingBridge.getLaunchState();
  const leakedRejected = !leaked.ok && leaked.error.code === "SERVICE_UNAVAILABLE";
  checks.push(`leak:${leakedRejected ? "rejected" : "accepted"}`);

  // Confirm unconfirmed removeBook requests are rejected before calling native.
  let removeCalled = false;
  const removePlugin = makeFakePlugin({
    async removeBook() {
      removeCalled = true;
      return { ok: true, value: { removed: true, bookId: "00000000-0000-4000-8000-000000000001" } };
    },
  });
  const removeBridge = createLeafAndroidBridge(removePlugin);
  const unconfirmed = await removeBridge.removeBook({
    bookId: "00000000-0000-4000-8000-000000000001",
    confirmed: false as unknown as true,
  });
  const unconfirmedRejected =
    !unconfirmed.ok && unconfirmed.error.code === "INVALID_REQUEST" && removeCalled === false;
  checks.push(`unconfirmed:${unconfirmedRejected ? "rejected" : "accepted"}`);

  // Confirm selection/translation text is rejected recursively before calling native.
  let saveCalled = false;
  const savePlugin = makeFakePlugin({
    async saveLocator() {
      saveCalled = true;
      return {
        ok: true,
        value: { saved: true, bookId: "00000000-0000-4000-8000-000000000001", accessGeneration: 1 },
      };
    },
  });
  const saveBridge = createLeafAndroidBridge(savePlugin);
  const forbidden = await saveBridge.saveLocator({
    sessionId: "00000000-0000-4000-8000-000000000002",
    bookId: "00000000-0000-4000-8000-000000000001",
    location: {
      href: "chapter-1.xhtml",
      selectionText: "secret selection",
    } as unknown as { href: string },
    progress: 0.25,
  });
  const forbiddenRejected = !forbidden.ok && forbidden.error.code === "INVALID_REQUEST" && saveCalled === false;
  checks.push(`forbidden:${forbiddenRejected ? "rejected" : "accepted"}`);

  const allPassed =
    leakedRejected &&
    unconfirmedRejected &&
    forbiddenRejected &&
    launch.ok &&
    library.ok &&
    settings.ok &&
    guard.ok;

  if (allPassed) {
    setVerifyResult("A06 bridge foundation: PASS", "pass");
  } else {
    setVerifyResult(`A06 bridge foundation: FAIL (${checks.join(", ")})`, "error");
  }
}

async function bootstrap(): Promise<void> {
  const bridge = createLeafAndroidBridge();
  await renderLiveStatus(bridge);

  const verifyButton = byId<HTMLButtonElement>("verify-bridge");
  verifyButton.addEventListener("click", () => {
    void runSelfCheck(bridge).catch((error: unknown) => {
      const message = error instanceof Error ? error.message : "unknown error";
      setVerifyResult(`A06 bridge foundation: FAIL (${message})`, "error");
    });
  });
}

void bootstrap().catch((error: unknown) => {
  const message = error instanceof Error ? error.message : "unknown error";
  setVerifyResult(`A06 bridge foundation: FAIL (${message})`, "error");
});
