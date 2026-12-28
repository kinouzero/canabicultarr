import presets from '../../../backend/resources/theme-presets.json' with { type: 'json' };
import { shallowRef, watch } from 'vue';
import { appearanceIsDark } from './appearance.ts';
export const paletteKeys = ["canvas", "surface", "subtle", "border", "text", "muted", "accent", "accentText", "focus", "success", "warning", "danger", "info", "overlay", "actionWater", "actionPlant", "actionHarvest", "actionMaintenance", "actionEdit", "actionMedia", "actionLink", "shadow", "photoOverlay", "photoText"] as const;
export const paletteGroups = {
 surfaces: ['canvas', 'surface', 'subtle', 'border'],
 typography: ['text', 'muted', 'accent', 'accentText', 'focus'],
 statuses: ['success', 'warning', 'danger', 'info'],
 actions: ['actionWater', 'actionPlant', 'actionHarvest', 'actionMaintenance', 'actionEdit', 'actionMedia', 'actionLink'],
 effects: ['overlay', 'shadow', 'photoOverlay', 'photoText'],
} as const satisfies Record<string, readonly PaletteKey[]>;
export type PaletteKey = typeof paletteKeys[number];
export type Palette = Record<PaletteKey, string>;
export const themePresets = presets satisfies Record<string, { light: Palette; dark: Palette }>;
export type ThemePreset = keyof typeof themePresets;
export interface ThemeSettings { preset: ThemePreset | 'custom'; light: Palette; dark: Palette }
export function presetTheme(preset: ThemePreset = 'botanical'): ThemeSettings { return { preset, light: { ...themePresets[preset].light }, dark: { ...themePresets[preset].dark } }; }
export function readTheme(value: unknown): ThemeSettings {
 if (!value || typeof value !== 'object') return presetTheme();
 const candidate = value as ThemeSettings;
 if (!(candidate.preset === 'custom' || Object.hasOwn(themePresets, candidate.preset))) return presetTheme();
 const defaults = presetTheme(candidate.preset === 'custom' ? 'botanical' : candidate.preset);
 const light = { ...defaults.light, ...candidate.light }, dark = { ...defaults.dark, ...candidate.dark };
 if (![light, dark].every(palette => paletteKeys.every(key => /^#[0-9a-f]{6}$/i.test(palette[key])))) return presetTheme();
 return { preset: candidate.preset, light, dark };
}
function cachedTheme() { try { return readTheme(JSON.parse(localStorage.getItem('instance-theme') ?? 'null')); } catch { return presetTheme(); } }
export const instanceTheme = shallowRef<ThemeSettings>(cachedTheme());
const aliases: Record<PaletteKey, string[]> = {
 canvas: ['--app-canvas'], surface: ['--app-surface', '--theme-surface'], subtle: ['--app-subtle', '--theme-subtle'], border: ['--app-border', '--theme-border'],
 text: ['--app-text', '--theme-text'], muted: ['--app-muted', '--theme-muted'], accent: ['--theme-accent', '--app-accent', '--theme-accent-fill', '--theme-brand'], accentText: ['--theme-accent-text'],
 focus: ['--theme-focus'], success: ['--theme-success'], warning: ['--theme-warning'], danger: ['--theme-danger'], info: ['--theme-info'], overlay: ['--theme-overlay-color'],
 actionWater: ['--theme-action-water'], actionPlant: ['--theme-action-plant'], actionHarvest: ['--theme-action-harvest'], actionMaintenance: ['--theme-action-maintenance'], actionEdit: ['--theme-action-edit'], actionMedia: ['--theme-action-media'], actionLink: ['--theme-action-link'], shadow: ['--theme-shadow'], photoOverlay: ['--theme-photo-overlay'], photoText: ['--theme-photo-text'],
};
export function renderTheme(theme: ThemeSettings = instanceTheme.value, dark = appearanceIsDark.value) {
 const palette = theme[dark ? 'dark' : 'light']; const style = document.documentElement.style;
 for (const key of paletteKeys) for (const token of aliases[key]) style.setProperty(token, palette[key]);
 style.setProperty('--theme-overlay', `${palette.overlay}88`);
 for (const severity of ['danger', 'warning', 'info', 'success'] as const) style.setProperty(`--theme-${severity}-soft`, `color-mix(in srgb, ${palette[severity]} 14%, ${palette.surface})`);
 document.querySelector('meta[name="theme-color"]')?.setAttribute('content', palette.canvas);
}
export function applyTheme(value: unknown) {
 instanceTheme.value = readTheme(value); renderTheme();
 try { localStorage.setItem('instance-theme', JSON.stringify(instanceTheme.value)); } catch { /* Keep the current in-memory palette. */ }
}
export function initializeTheme() {
 renderTheme(); watch(appearanceIsDark, () => renderTheme(), { flush: 'sync' });
 window.addEventListener('storage', event => { if (event.key === 'instance-theme') { instanceTheme.value = cachedTheme(); renderTheme(); } });
}
