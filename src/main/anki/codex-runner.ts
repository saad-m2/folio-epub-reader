import crypto from "node:crypto";
import fs from "node:fs";
import { homedir } from "node:os";
import path from "node:path";
import { spawn } from "node:child_process";
import type { CodexModelOption } from "../../shared/anki";

export class CodexError extends Error {
  readonly exitCode: number | null;
  readonly stderr: string;

  constructor(message: string, exitCode: number | null = null, stderr = "") {
    super(message);
    this.name = "CodexError";
    this.exitCode = exitCode;
    this.stderr = stderr;
  }
}

export interface CodexAvailability {
  available: boolean;
  version?: string;
  availableModels?: CodexModelOption[];
  error?: string;
}

export interface CodexRunMetadata {
  model?: string;
  reasoningEffort?: string;
}

export interface RunStructuredOptions {
  prompt: string;
  schemaPath: string;
  model?: string | null;
  reasoningEffort?: string | null;
  timeoutMs?: number;
  onMetadata?: (meta: CodexRunMetadata) => void;
}

export interface CodexRunner {
  checkAvailable(): Promise<CodexAvailability>;
  runStructured<T>(options: RunStructuredOptions): Promise<T>;
}

export interface CodexCliRunnerOptions {
  command?: string;
  sandboxDir: string;
  tmpDir: string;
  defaultModel?: string | null;
  defaultReasoningEffort?: string | null;
  defaultTimeoutMs?: number;
}

export function parseCodexRunMetadata(stderr: string): CodexRunMetadata {
  const modelMatch = stderr.match(/^\s*model:\s*([^\r\n]+)$/im);
  const reasoningMatch = stderr.match(/^\s*reasoning effort:\s*([^\r\n]+)$/im);
  const model = modelMatch?.[1]?.trim();
  const reasoningEffort = reasoningMatch?.[1]?.trim();
  return {
    ...(model ? { model: model.slice(0, 128) } : {}),
    ...(reasoningEffort ? { reasoningEffort: reasoningEffort.slice(0, 32) } : {}),
  };
}

export function readCachedCodexModels(cachePath = path.join(homedir(), ".codex", "models_cache.json")): CodexModelOption[] {
  try {
    if (!fs.existsSync(cachePath)) return [];
    const stat = fs.statSync(cachePath);
    if (!stat.isFile() || stat.size > 8 * 1024 * 1024) return [];
    const parsed = JSON.parse(fs.readFileSync(cachePath, "utf8")) as {
      models?: Array<{
        slug?: unknown;
        display_name?: unknown;
        visibility?: unknown;
        default_reasoning_level?: unknown;
        supported_reasoning_levels?: Array<{ effort?: unknown }>;
      }>;
    };
    if (!Array.isArray(parsed.models)) return [];
    const seen = new Set<string>();
    const out: CodexModelOption[] = [];
    for (const entry of parsed.models) {
      if (out.length >= 64) break;
      if (typeof entry.slug !== "string") continue;
      const slug = entry.slug.trim();
      if (!slug || slug.length > 128 || seen.has(slug)) continue;
      if (entry.visibility !== undefined && entry.visibility !== "list") continue;
      seen.add(slug);
      const displayName = typeof entry.display_name === "string" && entry.display_name.trim()
        ? entry.display_name.trim().slice(0, 128)
        : undefined;
      const defaultReasoningLevel = typeof entry.default_reasoning_level === "string" && entry.default_reasoning_level.trim()
        ? entry.default_reasoning_level.trim().slice(0, 32)
        : undefined;
      const supportedReasoningLevels = Array.isArray(entry.supported_reasoning_levels)
        ? entry.supported_reasoning_levels
            .map((lvl) => (typeof lvl?.effort === "string" ? lvl.effort.trim().slice(0, 32) : ""))
            .filter((lvl) => /^[a-z0-9_-]+$/.test(lvl))
            .slice(0, 16)
        : undefined;
      out.push({
        slug,
        ...(displayName ? { displayName } : {}),
        ...(defaultReasoningLevel ? { defaultReasoningLevel } : {}),
        ...(supportedReasoningLevels && supportedReasoningLevels.length > 0 ? { supportedReasoningLevels } : {}),
      });
    }
    return out;
  } catch {
    return [];
  }
}

export function extractJsonFromText(raw: string): string {
  const trimmed = raw.trim();
  const fenced = trimmed.match(/^```(?:json)?\s*([\s\S]*?)\s*```$/i);
  if (fenced) return fenced[1].trim();
  return trimmed;
}

export class CodexCliRunner implements CodexRunner {
  readonly command: string;
  readonly sandboxDir: string;
  readonly tmpDir: string;
  readonly defaultModel: string | null;
  readonly defaultReasoningEffort: string | null;
  readonly defaultTimeoutMs: number;

  constructor(options: CodexCliRunnerOptions) {
    this.command = options.command ?? "codex";
    this.sandboxDir = options.sandboxDir;
    this.tmpDir = options.tmpDir;
    this.defaultModel = options.defaultModel ?? null;
    this.defaultReasoningEffort = options.defaultReasoningEffort ?? null;
    this.defaultTimeoutMs = options.defaultTimeoutMs ?? 180_000;
  }

  async checkAvailable(): Promise<CodexAvailability> {
    try {
      const { stdout, stderr, exitCode } = await this.execProcess(["--version"], undefined, 10_000);
      if (exitCode !== 0) {
        return {
          available: false,
          error: stderr.trim() || `Exited with code ${exitCode}`,
        };
      }
      await this.requireLogin();
      const availableModels = readCachedCodexModels();
      return {
        available: true,
        version: stdout.trim(),
        ...(availableModels.length > 0 ? { availableModels } : {}),
      };
    } catch (err) {
      return {
        available: false,
        error: err instanceof Error ? err.message : String(err),
      };
    }
  }

  private async requireLogin(): Promise<void> {
    const login = await this.execProcess(["login", "status"], undefined, 10_000);
    if (login.exitCode !== 0 || !/logged in using chatgpt/i.test(login.stdout + login.stderr)) {
      throw new CodexError("Sign in with ChatGPT using `codex login`. Auto-Anki requires a ChatGPT login.");
    }
  }

  async runStructured<T>(options: RunStructuredOptions): Promise<T> {
    await this.requireLogin();
    fs.mkdirSync(this.tmpDir, { recursive: true });

    const outPath = path.join(this.tmpDir, `codex-out-${crypto.randomUUID()}.json`);
    const args = [
      "exec",
      "--skip-git-repo-check",
      "--sandbox",
      "read-only",
      "--ephemeral",
      "--ignore-user-config",
      "--disable", "shell_tool",
      "--disable", "unified_exec",
      "--disable", "apps",
      "-c", 'web_search="disabled"',
      "--color",
      "never",
      "-C",
      this.sandboxDir,
      "--output-schema",
      path.resolve(options.schemaPath),
      "-o",
      outPath,
    ];

    const model = options.model ?? this.defaultModel;
    if (model) {
      args.push("-m", model);
    }
    const reasoningEffort = options.reasoningEffort ?? this.defaultReasoningEffort;
    if (reasoningEffort && /^[a-z0-9_-]+$/.test(reasoningEffort)) {
      args.push("-c", `model_reasoning_effort="${reasoningEffort}"`);
    }
    args.push("-");

    try {
      const timeoutMs = options.timeoutMs ?? this.defaultTimeoutMs;
      const { stdout, stderr, exitCode } = await this.execProcess(args, options.prompt, timeoutMs);
      if (exitCode !== 0) {
        throw new CodexError(
          `Codex CLI exited with code ${exitCode}: ${stderr.trim().slice(-600) || "Unknown error"}`,
          exitCode,
          stderr,
        );
      }

      options.onMetadata?.(parseCodexRunMetadata(stderr));

      const rawOutput = fs.existsSync(outPath) ? fs.readFileSync(outPath, "utf8") : stdout;
      const cleaned = extractJsonFromText(rawOutput);
      if (!cleaned) {
        throw new CodexError("Codex CLI returned an empty response.", exitCode, stderr);
      }
      try {
        return JSON.parse(cleaned) as T;
      } catch (parseErr) {
        throw new CodexError(
          `Codex CLI returned invalid JSON: ${(parseErr as Error).message}. Raw output: ${cleaned.slice(0, 400)}`,
          exitCode,
          stderr,
        );
      }
    } finally {
      try {
        if (fs.existsSync(outPath)) fs.unlinkSync(outPath);
      } catch {
        // Ignore cleanup failures
      }
    }
  }

  private execProcess(
    args: string[],
    stdinText: string | undefined,
    timeoutMs: number,
  ): Promise<{ stdout: string; stderr: string; exitCode: number | null }> {
    return new Promise((resolve, reject) => {
      fs.mkdirSync(this.sandboxDir, { recursive: true });

      const env = { ...process.env };
      for (const key of ["OPENAI_API_KEY", "CODEX_API_KEY", "ANKI_CONNECT_KEY", "AUTO_ANKI_TOKEN"]) {
        delete env[key];
      }
      const isCmdShim = process.platform === "win32" && /\.(?:cmd|bat)$/i.test(this.command);
      const child = spawn(this.command, args, {
        cwd: this.sandboxDir,
        stdio: ["pipe", "pipe", "pipe"],
        windowsHide: true,
        shell: isCmdShim,
        env,
      });

      let stdout = "";
      let stderr = "";
      let settled = false;

      const timer = setTimeout(() => {
        if (!settled) {
          settled = true;
          child.kill("SIGTERM");
          reject(
            new CodexError(`Codex CLI timed out after ${Math.round(timeoutMs / 1000)}s`, null, stderr),
          );
        }
      }, timeoutMs);

      child.stdout.setEncoding("utf8");
      child.stdout.on("data", (chunk: string) => {
        stdout += chunk;
      });
      child.stderr.setEncoding("utf8");
      child.stderr.on("data", (chunk: string) => {
        stderr += chunk;
      });

      child.on("error", (err) => {
        if (!settled) {
          settled = true;
          clearTimeout(timer);
          reject(new CodexError(`Failed to launch Codex CLI ("${this.command}"): ${err.message}`, null, stderr));
        }
      });

      child.on("close", (exitCode) => {
        if (!settled) {
          settled = true;
          clearTimeout(timer);
          resolve({ stdout, stderr, exitCode });
        }
      });

      if (stdinText !== undefined) {
        child.stdin.write(stdinText, "utf8");
      }
      child.stdin.end();
    });
  }
}
