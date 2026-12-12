import { useMemo, useState } from "react";
import type { Appearance } from "../../../src/shared/contracts";
import { ColorWheel } from "../../../src/renderer/color-wheel";
import { appearanceColors, defaultBackground } from "../../../src/renderer/appearance";
import { APPEARANCE_BOUNDS, DEFAULT_ANDROID_APPEARANCE } from "./reader-layout";
import type { AndroidFontRecord } from "./bridge/android-bridge";

type Theme = "system" | "light" | "sepia" | "dark" | "custom";
type ColorTarget = "background" | "font";

export interface AndroidAppearancePanelProps {
  idPrefix: string;
  appearance: Appearance;
  fonts: readonly AndroidFontRecord[];
  downloadingFontId: string | null;
  fontError: string | null;
  marginClamped?: boolean;
  requestedMargin?: number;
  onChangeAppearance: (next: Appearance) => void;
  onDownloadFont: (fontId: string) => Promise<void>;
  disabled?: boolean;
  surface: "settings" | "reader";
}

function clampValue(value: number, min: number, max: number): number {
  return Math.max(min, Math.min(max, value));
}

function roundToStep(value: number, step: number): number {
  const rounded = Math.round(value / step) * step;
  const decimals = step.toString().includes(".") ? step.toString().split(".")[1].length : 0;
  return Number(rounded.toFixed(decimals));
}

function formatNumber(value: number): string {
  if (Number.isInteger(value)) return String(value);
  return String(Number(value.toFixed(2))).replace(/\.?0+$/, "");
}

function StepperRow(props: {
  id: string;
  label: string;
  value: number;
  min: number;
  max: number;
  step: number;
  unit: string;
  disabled?: boolean;
  onChange: (next: number) => void;
  note?: string;
}): JSX.Element {
  const atMin = props.value <= props.min;
  const atMax = props.value >= props.max;
  return (
    <div className="appearance-stepper">
      <div className="appearance-stepper-meta">
        <span id={`${props.id}-label`} className="reader-settings-label">
          {props.label}
        </span>
        <div className="appearance-stepper-value" id={props.id} aria-live="polite">
          {formatNumber(props.value)}{props.unit}
        </div>
      </div>
      <div className="stepper" role="group" aria-labelledby={`${props.id}-label`}>
        <button
          type="button"
          className="btn-secondary stepper-btn"
          aria-label={`Decrease ${props.label.toLowerCase()}`}
          disabled={props.disabled || atMin}
          onClick={() => props.onChange(clampValue(roundToStep(props.value - props.step, props.step), props.min, props.max))}
        >
          −
        </button>
        <button
          type="button"
          className="btn-secondary stepper-btn"
          aria-label={`Increase ${props.label.toLowerCase()}`}
          disabled={props.disabled || atMax}
          onClick={() => props.onChange(clampValue(roundToStep(props.value + props.step, props.step), props.min, props.max))}
        >
          +
        </button>
      </div>
      {props.note ? <p className="reader-settings-note">{props.note}</p> : null}
    </div>
  );
}

export function AndroidAppearancePanel(props: AndroidAppearancePanelProps): JSX.Element {
  const {
    idPrefix,
    appearance,
    fonts,
    downloadingFontId,
    fontError,
    marginClamped = false,
    requestedMargin,
    onChangeAppearance,
    onDownloadFont,
    disabled = false,
    surface,
  } = props;

  const [colorTarget, setColorTarget] = useState<ColorTarget>("background");
  const currentTheme = (appearance.theme ?? DEFAULT_ANDROID_APPEARANCE.theme) as Theme;
  const systemDark = typeof window !== "undefined" && typeof window.matchMedia === "function" && window.matchMedia("(prefers-color-scheme: dark)").matches;
  const palette = useMemo(() => appearanceColors({ ...appearance, theme: currentTheme }, systemDark), [appearance, currentTheme, systemDark]);
  const activeColor = colorTarget === "background"
    ? (appearance.backgroundColor ?? (currentTheme === "custom" ? palette.background : defaultBackground))
    : (appearance.fontColor ?? palette.color);
  const installedFonts = fonts.filter((font) => font.installed);
  const selectableFonts = installedFonts.length > 0 ? installedFonts : fonts.filter((font) => font.bundled);
  const selectedFamily = appearance.fontFamily;

  const applyTheme = (theme: Theme) => {
    if (theme === "custom") {
      onChangeAppearance({
        ...appearance,
        theme: "custom",
        backgroundColor: appearance.backgroundColor ?? defaultBackground,
        ...(appearance.fontColor ? { fontColor: appearance.fontColor } : {}),
      });
      return;
    }
    const next: Appearance = { ...appearance, theme };
    // Keep remembered custom colors when leaving custom, but theme controls presets.
    onChangeAppearance(next);
  };

  const applyColor = (color: string) => {
    if (colorTarget === "background") {
      onChangeAppearance({
        ...appearance,
        theme: "custom",
        backgroundColor: color,
        ...(appearance.fontColor ? { fontColor: appearance.fontColor } : {}),
      });
      return;
    }
    onChangeAppearance({
      ...appearance,
      theme: "custom",
      backgroundColor: palette.background,
      fontColor: color,
    });
  };

  const marginNote = marginClamped && typeof requestedMargin === "number"
    ? `Saved ${requestedMargin}px; narrowed automatically on this screen so text stays comfortable to read.`
    : undefined;

  return (
    <div className={["android-appearance-panel", `android-appearance-panel-${surface}`].join(" ")} role="group" aria-label="Appearance controls">
      <div className="reader-settings-group">
        <p className="reader-settings-label">Page theme</p>
        <div className="segmented-row segmented-row-wrap" role="group" aria-label="Page theme">
          {(["system", "light", "sepia", "dark", "custom"] as const).map((theme) => (
            <button
              key={theme}
              type="button"
              className={["segmented-btn", currentTheme === theme ? "active" : ""].join(" ")}
              aria-pressed={currentTheme === theme}
              disabled={disabled}
              onClick={() => applyTheme(theme)}
            >
              {theme === "system" ? "System" : theme === "light" ? "Light" : theme === "sepia" ? "Sepia" : theme === "dark" ? "Dark" : "Custom"}
            </button>
          ))}
        </div>
      </div>

      <div className="reader-settings-group" role="group" aria-label="Custom colors">
        <p className="reader-settings-label">Custom colors</p>
        <div className="segmented-row" role="group" aria-label="Color applies to">
          <button
            type="button"
            className={["segmented-btn", colorTarget === "background" ? "active" : ""].join(" ")}
            aria-pressed={colorTarget === "background"}
            disabled={disabled}
            onClick={() => setColorTarget("background")}
          >
            Background
          </button>
          <button
            type="button"
            className={["segmented-btn", colorTarget === "font" ? "active" : ""].join(" ")}
            aria-pressed={colorTarget === "font"}
            disabled={disabled}
            onClick={() => setColorTarget("font")}
          >
            Font
          </button>
        </div>
        <ColorWheel
          key={colorTarget}
          target={colorTarget}
          color={activeColor}
          backgroundColor={palette.background}
          fontColor={appearance.fontColor}
          active={appearance.theme === "custom" && (colorTarget === "background" || appearance.fontColor !== undefined)}
          apply={applyColor}
        />
        {appearance.fontColor ? (
          <button
            type="button"
            className="btn-secondary"
            disabled={disabled}
            onClick={() => {
              const next: Appearance = { ...appearance, backgroundColor: appearance.backgroundColor ?? palette.background };
              delete (next as { fontColor?: string }).fontColor;
              onChangeAppearance(next);
            }}
          >
            Reset font color to automatic
          </button>
        ) : null}
      </div>

      <div className="reader-settings-group" role="group" aria-label="Typography">
        <p className="reader-settings-label">Typography</p>
        <StepperRow
          id={`${idPrefix}-font-size`}
          label="Text size"
          value={appearance.fontSize}
          min={APPEARANCE_BOUNDS.fontSize.min}
          max={APPEARANCE_BOUNDS.fontSize.max}
          step={APPEARANCE_BOUNDS.fontSize.step}
          unit="px"
          disabled={disabled}
          onChange={(fontSize) => onChangeAppearance({ ...appearance, fontSize })}
        />
        <StepperRow
          id={`${idPrefix}-margin`}
          label="Page margins"
          value={appearance.margin}
          min={APPEARANCE_BOUNDS.margin.min}
          max={APPEARANCE_BOUNDS.margin.max}
          step={APPEARANCE_BOUNDS.margin.step}
          unit="px"
          disabled={disabled}
          onChange={(margin) => onChangeAppearance({ ...appearance, margin })}
          note={marginNote}
        />
        <StepperRow
          id={`${idPrefix}-line-height`}
          label="Line spacing"
          value={appearance.lineHeight}
          min={APPEARANCE_BOUNDS.lineHeight.min}
          max={APPEARANCE_BOUNDS.lineHeight.max}
          step={APPEARANCE_BOUNDS.lineHeight.step}
          unit=""
          disabled={disabled}
          onChange={(lineHeight) => onChangeAppearance({ ...appearance, lineHeight: Number(lineHeight.toFixed(2)) })}
        />
        <StepperRow
          id={`${idPrefix}-paragraph-spacing`}
          label="Paragraph spacing"
          value={appearance.paragraphSpacing}
          min={APPEARANCE_BOUNDS.paragraphSpacing.min}
          max={APPEARANCE_BOUNDS.paragraphSpacing.max}
          step={APPEARANCE_BOUNDS.paragraphSpacing.step}
          unit="em"
          disabled={disabled}
          onChange={(paragraphSpacing) => onChangeAppearance({ ...appearance, paragraphSpacing: Number(paragraphSpacing.toFixed(2)) })}
        />

        <label className="reader-settings-label" htmlFor={`${idPrefix}-font-family`}>
          Reading font
        </label>
        <select
          id={`${idPrefix}-font-family`}
          aria-label="Reading font"
          className="select-input"
          value={selectedFamily}
          disabled={disabled}
          onChange={(event) => onChangeAppearance({ ...appearance, fontFamily: event.target.value })}
        >
          {selectedFamily && !selectableFonts.some((font) => font.familyName === selectedFamily) ? (
            <option value={selectedFamily}>{selectedFamily}</option>
          ) : null}
          {selectableFonts.map((font) => (
            <option key={font.fontId} value={font.familyName}>
              {font.label}
            </option>
          ))}
        </select>
      </div>

      <div className="reader-settings-group" role="group" aria-label="Font library">
        <p className="reader-settings-label">Font library</p>
        <div className="font-catalog">
          {fonts.map((font) => {
            const selected = font.familyName === selectedFamily;
            const isDownloading = downloadingFontId === font.fontId;
            return (
              <article key={font.fontId} className="font-card" data-font-id={font.fontId}>
                <div className="font-card-header">
                  <div>
                    <p className="font-card-name">{font.label}</p>
                    <p className="font-sample" style={{ fontFamily: font.installed ? `"${font.familyName}", sans-serif` : "inherit" }}>
                      The quick brown fox jumps over the lazy dog.
                    </p>
                  </div>
                  <div className="font-badges">
                    {font.bundled ? <span className="font-badge">Included</span> : null}
                    {!font.bundled && font.installed ? <span className="font-badge">Available offline</span> : null}
                    {selected ? <span className="font-badge font-badge-selected">Selected</span> : null}
                  </div>
                </div>
                <p className="font-license">
                  {font.license.name}. {font.license.copyright}
                </p>
                <div className="font-card-actions">
                  {font.installed ? (
                    <button
                      type="button"
                      className={selected ? "btn-primary" : "btn-secondary"}
                      disabled={disabled || selected}
                      onClick={() => onChangeAppearance({ ...appearance, fontFamily: font.familyName })}
                    >
                      {selected ? "Selected" : "Use font"}
                    </button>
                  ) : (
                    <button
                      type="button"
                      className="btn-secondary"
                      disabled={disabled || Boolean(downloadingFontId)}
                      aria-busy={isDownloading}
                      onClick={() => { void onDownloadFont(font.fontId); }}
                    >
                      {isDownloading ? "Downloading…" : "Download"}
                    </button>
                  )}
                </div>
              </article>
            );
          })}
        </div>
        {fontError ? <p className="inline-error" role="alert">{fontError}</p> : null}
      </div>
    </div>
  );
}
