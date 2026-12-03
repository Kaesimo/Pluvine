/**
 * Pluvine — audio asset manifest.
 *
 * Maps each mixer layer to the recording file it plays, served from
 * `public/sounds/`. The engine never hardcodes file names; a missing or
 * unreadable file is reported through its asset status and the layer falls
 * back to its built-in procedural voice where one exists.
 *
 * The mapping lives in `layerAssets.json` so build scripts (which run under
 * plain Node, not Vite) can read the same manifest — `prepare-mobile-sounds.mjs`
 * refuses to package an APK that is missing any of these recordings.
 */

import layerAssets from './layerAssets.json';

export const ASSET_BASE = `${import.meta.env?.BASE_URL ?? '/'}sounds/`;

/**
 * All runtime recordings are Ogg Opus 96k, built by `npm run sounds:sync`
 * from the originals in sounds/ (rain layers, wind, AC, and thunder alike).
 */
export const LAYER_ASSETS: Record<string, string> = layerAssets;
