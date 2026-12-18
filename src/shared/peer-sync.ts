import type { ReaderLocation } from "./contracts";
import {
  PEER_LIMITS,
  type SyncBookEntry,
  type SyncCredentialEntry,
  type SyncedSettingsBundle,
} from "./peer-protocol";
import type { Availability, CloudProvider, ProviderConfiguration } from "./translation";

export type LocalSyncBook = {
  bookId: string;
  entry: SyncBookEntry;
};

export type LocalCredentialState = {
  provider: CloudProvider;
  configured: boolean;
  unreadable: boolean;
  versionId?: string;
  updatedAt: number;
  updatedBy?: string;
  tombstone: boolean;
  availability: Availability;
};

export type PositionApplyAction = {
  bookId: string;
  contentHash: string;
  title: string;
  location: ReaderLocation | null;
  overallProgress: number;
  positionUpdatedAt: number;
  positionUpdatedBy: string | null;
  mergedLastOpenedAt: number;
};

export type FreshImportPrompt = {
  bookId: string;
  contentHash: string;
  title: string;
  remoteProgress: number;
  remoteLocation: ReaderLocation | null;
  remotePositionUpdatedAt: number;
  remotePositionUpdatedBy: string | null;
  remoteLastOpenedAt: number;
};

export type LegacyPositionConflict = {
  bookId: string;
  contentHash: string;
  title: string;
  localProgress: number;
  remoteProgress: number;
  localLocation: ReaderLocation | null;
  remoteLocation: ReaderLocation | null;
  remotePositionUpdatedAt: number;
  remoteLastOpenedAt: number;
};

export type EditionMatchCandidate = {
  localBookId: string;
  localTitle: string;
  packageId: string;
  remoteContentHash: string;
  remoteProgress: number;
  portableLocation: ReaderLocation;
  remotePositionUpdatedAt: number;
  remotePositionUpdatedBy: string | null;
  remoteLastOpenedAt: number;
};

export type CredentialSyncAction =
  | {
      action: "save";
      provider: CloudProvider;
      configuration: ProviderConfiguration;
      versionId: string;
      updatedAt: number;
      updatedBy: string;
      availability?: Availability;
    }
  | {
      action: "remove";
      provider: CloudProvider;
      versionId: string;
      updatedAt: number;
      updatedBy: string;
    }
  | {
      action: "update_availability";
      provider: CloudProvider;
      versionId: string;
      availability: Availability;
    };

export type SyncPlanInput = {
  localNowMs: number;
  peerNowMs: number;
  allowClockSkewOverride?: boolean;
  activeOpenBookId?: string;
  localBooks: LocalSyncBook[];
  remoteBooks: SyncBookEntry[];
  localSettings?: SyncedSettingsBundle;
  remoteSettings?: SyncedSettingsBundle;
  credentialSyncBothEnabled: boolean;
  localCredentials?: LocalCredentialState[];
  remoteCredentials?: SyncCredentialEntry[];
};

export type SyncReconciliationPlan = {
  clockSkewBlocked: boolean;
  clockSkewMs: number;
  positionsToApply: PositionApplyAction[];
  activeSessionUpdates: PositionApplyAction[];
  lastOpenedOnlyUpdates: Array<{ bookId: string; mergedLastOpenedAt: number }>;
  freshImportPrompts: FreshImportPrompt[];
  legacyConflicts: LegacyPositionConflict[];
  editionMatchCandidates: EditionMatchCandidate[];
  skippedRemoteOnlyCount: number;
  settingsToApply?: SyncedSettingsBundle;
  credentialActions: CredentialSyncAction[];
};

const PROGRESS_EQUIVALENCE_EPSILON = 0.001;

export function stripCfiForPortableLocation(location: ReaderLocation): ReaderLocation {
  const { cfi: _ignored, ...rest } = location;
  return rest;
}

export function positionsEquivalent(a: SyncBookEntry, b: SyncBookEntry): boolean {
  if (Math.abs(a.overallProgress - b.overallProgress) > PROGRESS_EQUIVALENCE_EPSILON) return false;
  if (!a.location && !b.location) return true;
  if (!a.location || !b.location) return false;
  return a.location.href === b.location.href
    && Math.abs((a.location.resourceProgress ?? 0) - (b.location.resourceProgress ?? 0)) <= PROGRESS_EQUIVALENCE_EPSILON;
}

export function compareLww(
  aUpdatedAt: number,
  aUpdatedBy: string | null | undefined,
  bUpdatedAt: number,
  bUpdatedBy: string | null | undefined,
): number {
  if (aUpdatedAt !== bUpdatedAt) return aUpdatedAt > bUpdatedAt ? 1 : -1;
  const aKey = aUpdatedBy ?? "";
  const bKey = bUpdatedBy ?? "";
  if (aKey === bKey) return 0;
  return aKey > bKey ? 1 : -1;
}

export function buildSyncReconciliationPlan(input: SyncPlanInput): SyncReconciliationPlan {
  const clockSkewMs = Math.abs(input.peerNowMs - input.localNowMs);
  const clockSkewBlocked = clockSkewMs > PEER_LIMITS.clockSkewThresholdMs && !input.allowClockSkewOverride;

  const localByHash = new Map<string, LocalSyncBook>();
  const localByPackageId = new Map<string, LocalSyncBook[]>();
  for (const item of input.localBooks) {
    localByHash.set(item.entry.contentHash, item);
    if (item.entry.packageId) {
      const list = localByPackageId.get(item.entry.packageId) ?? [];
      list.push(item);
      localByPackageId.set(item.entry.packageId, list);
    }
  }

  const remotePackageCounts = new Map<string, number>();
  for (const remote of input.remoteBooks) {
    if (remote.packageId) {
      remotePackageCounts.set(remote.packageId, (remotePackageCounts.get(remote.packageId) ?? 0) + 1);
    }
  }

  const positionsToApply: PositionApplyAction[] = [];
  const activeSessionUpdates: PositionApplyAction[] = [];
  const lastOpenedOnlyUpdates: Array<{ bookId: string; mergedLastOpenedAt: number }> = [];
  const freshImportPrompts: FreshImportPrompt[] = [];
  const legacyConflicts: LegacyPositionConflict[] = [];
  const editionMatchCandidates: EditionMatchCandidate[] = [];
  let skippedRemoteOnlyCount = 0;

  for (const remote of input.remoteBooks) {
    const local = localByHash.get(remote.contentHash);
    if (!local) {
      // Optional edition-match candidate when both sides have at most one book for a non-blank package_id.
      if (
        remote.packageId
        && remote.location
        && remote.positionSyncInitialized
        && remotePackageCounts.get(remote.packageId) === 1
      ) {
        const localCandidates = localByPackageId.get(remote.packageId);
        if (localCandidates && localCandidates.length === 1) {
          editionMatchCandidates.push({
            localBookId: localCandidates[0].bookId,
            localTitle: localCandidates[0].entry.title ?? remote.title ?? "Untitled book",
            packageId: remote.packageId,
            remoteContentHash: remote.contentHash,
            remoteProgress: remote.overallProgress,
            portableLocation: stripCfiForPortableLocation(remote.location),
            remotePositionUpdatedAt: remote.positionUpdatedAt,
            remotePositionUpdatedBy: remote.positionUpdatedBy,
            remoteLastOpenedAt: remote.lastOpenedAt,
          });
          continue;
        }
      }
      skippedRemoteOnlyCount += 1;
      continue;
    }

    const mergedLastOpenedAt = Math.max(local.entry.lastOpenedAt, remote.lastOpenedAt);
    const title = local.entry.title ?? remote.title ?? "Untitled book";

    // Rule 1: Confirmed-deletion / fresh-import 0% protection.
    if (!local.entry.positionSyncInitialized && local.entry.location === null) {
      if (remote.positionSyncInitialized && (remote.location !== null || remote.overallProgress > PROGRESS_EQUIVALENCE_EPSILON)) {
        freshImportPrompts.push({
          bookId: local.bookId,
          contentHash: remote.contentHash,
          title,
          remoteProgress: remote.overallProgress,
          remoteLocation: remote.location,
          remotePositionUpdatedAt: remote.positionUpdatedAt,
          remotePositionUpdatedBy: remote.positionUpdatedBy,
          remoteLastOpenedAt: remote.lastOpenedAt,
        });
      } else if (mergedLastOpenedAt > local.entry.lastOpenedAt) {
        lastOpenedOnlyUpdates.push({ bookId: local.bookId, mergedLastOpenedAt });
      }
      continue;
    }

    // Ignore uninitialized remote books so they never erase initialized local reading progress.
    if (!remote.positionSyncInitialized) {
      if (mergedLastOpenedAt > local.entry.lastOpenedAt) {
        lastOpenedOnlyUpdates.push({ bookId: local.bookId, mergedLastOpenedAt });
      }
      continue;
    }

    // Rule 2: First-sync legacy conflict protection (both updatedBy == null and differing positions).
    if (
      local.entry.positionUpdatedBy === null
      && remote.positionUpdatedBy === null
      && !positionsEquivalent(local.entry, remote)
    ) {
      legacyConflicts.push({
        bookId: local.bookId,
        contentHash: remote.contentHash,
        title,
        localProgress: local.entry.overallProgress,
        remoteProgress: remote.overallProgress,
        localLocation: local.entry.location,
        remoteLocation: remote.location,
        remotePositionUpdatedAt: remote.positionUpdatedAt,
        remoteLastOpenedAt: remote.lastOpenedAt,
      });
      continue;
    }

    // Rule 3: Normal LWW merge.
    const cmp = compareLww(
      remote.positionUpdatedAt,
      remote.positionUpdatedBy,
      local.entry.positionUpdatedAt,
      local.entry.positionUpdatedBy,
    );
    if (cmp > 0 && !positionsEquivalent(local.entry, remote)) {
      const action: PositionApplyAction = {
        bookId: local.bookId,
        contentHash: remote.contentHash,
        title,
        location: remote.location,
        overallProgress: remote.overallProgress,
        positionUpdatedAt: remote.positionUpdatedAt,
        positionUpdatedBy: remote.positionUpdatedBy,
        mergedLastOpenedAt,
      };
      if (input.activeOpenBookId && input.activeOpenBookId === local.bookId) {
        activeSessionUpdates.push(action);
      } else {
        positionsToApply.push(action);
      }
    } else if (mergedLastOpenedAt > local.entry.lastOpenedAt) {
      lastOpenedOnlyUpdates.push({ bookId: local.bookId, mergedLastOpenedAt });
    }
  }

  // Settings bundle LWW reconciliation
  let settingsToApply: SyncedSettingsBundle | undefined;
  if (input.localSettings && input.remoteSettings) {
    const localUntouched = input.localSettings.updatedBy === null && input.localSettings.updatedAt === 0;
    const remoteEdited = input.remoteSettings.updatedBy !== null || input.remoteSettings.updatedAt > 0;
    const remoteWins = (localUntouched && remoteEdited)
      || compareLww(
        input.remoteSettings.updatedAt,
        input.remoteSettings.updatedBy,
        input.localSettings.updatedAt,
        input.localSettings.updatedBy,
      ) > 0;
    if (remoteWins) {
      settingsToApply = input.remoteSettings;
    }
  }

  // Opt-in cloud credentials merge
  const credentialActions: CredentialSyncAction[] = [];
  if (input.credentialSyncBothEnabled && input.remoteCredentials && input.localCredentials) {
    const localCredMap = new Map(input.localCredentials.map((c) => [c.provider, c]));
    for (const remote of input.remoteCredentials) {
      const local = localCredMap.get(remote.provider);
      // Never overwrite or emit tombstone logic against unreadable/invalidated keys unless remote explicitly replaces with a newer valid config.
      if (!local || (local.updatedAt === 0 && !local.configured && !local.tombstone)) {
        if (!remote.tombstone && remote.configuration) {
          credentialActions.push({
            action: "save",
            provider: remote.provider,
            configuration: remote.configuration,
            versionId: remote.versionId,
            updatedAt: remote.updatedAt,
            updatedBy: remote.updatedBy,
            ...(remote.availability ? { availability: remote.availability } : {}),
          });
        }
        continue;
      }

      // Same credential version_id: sync availability metadata only when version_id matches!
      if (local.versionId && local.versionId === remote.versionId && !local.tombstone && !remote.tombstone) {
        if (
          remote.availability
          && (remote.availability.state !== local.availability.state || remote.availability.resetAt !== local.availability.resetAt)
          && (remote.availability.state === "exhausted" || (local.availability.state === "unknown" && remote.availability.state === "available"))
        ) {
          credentialActions.push({
            action: "update_availability",
            provider: remote.provider,
            versionId: remote.versionId,
            availability: remote.availability,
          });
        }
        continue;
      }

      const cmp = compareLww(remote.updatedAt, remote.updatedBy, local.updatedAt, local.updatedBy);
      if (cmp > 0) {
        if (remote.tombstone) {
          if (!local.tombstone) {
            credentialActions.push({
              action: "remove",
              provider: remote.provider,
              versionId: remote.versionId,
              updatedAt: remote.updatedAt,
              updatedBy: remote.updatedBy,
            });
          }
        } else if (remote.configuration) {
          credentialActions.push({
            action: "save",
            provider: remote.provider,
            configuration: remote.configuration,
            versionId: remote.versionId,
            updatedAt: remote.updatedAt,
            updatedBy: remote.updatedBy,
            ...(remote.availability ? { availability: remote.availability } : {}),
          });
        }
      }
    }
  }

  if (clockSkewBlocked) {
    return {
      clockSkewBlocked: true,
      clockSkewMs,
      positionsToApply: [],
      activeSessionUpdates: [],
      lastOpenedOnlyUpdates: [],
      freshImportPrompts,
      legacyConflicts,
      editionMatchCandidates,
      skippedRemoteOnlyCount,
      credentialActions: [],
    };
  }

  return {
    clockSkewBlocked: false,
    clockSkewMs,
    positionsToApply,
    activeSessionUpdates,
    lastOpenedOnlyUpdates,
    freshImportPrompts,
    legacyConflicts,
    editionMatchCandidates,
    skippedRemoteOnlyCount,
    ...(settingsToApply ? { settingsToApply } : {}),
    credentialActions,
  };
}
