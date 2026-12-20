import { PERMISSIONS, EVENTS, AI_CAPABILITIES, SDK_VERSION, ICON_SYMBOLS, settingProblem } from "@bugos/protocol";
import type { AppManifest } from "@bugos/protocol";

const SEMVER = /^\d+\.\d+\.\d+$/;
const APP_ID = /^[a-z][a-z0-9]*(\.[a-z][a-z0-9-]*)+$/;

/** Returns a list of problems; empty means the manifest is valid. */
export function validateManifest(m: unknown): string[] {
  const errors: string[] = [];
  if (typeof m !== "object" || m === null || Array.isArray(m)) return ["manifest must be a JSON object"];
  const o = m as Record<string, any>;
  const str = (k: string, max: number) => {
    if (typeof o[k] !== "string" || !o[k] || o[k].length > max) errors.push(`"${k}" must be a non-empty string of at most ${max} characters`);
  };
  if (typeof o.id !== "string" || !APP_ID.test(o.id) || o.id.length > 100) errors.push('"id" must be a reverse-DNS identifier such as com.example.app');
  str("name", 40);
  str("description", 200);
  str("author", 80);
  if (!SEMVER.test(o.version ?? "")) errors.push('"version" must be semantic (1.2.3)');
  if (!SEMVER.test(o.sdkVersion ?? "")) errors.push('"sdkVersion" must be semantic (1.2.3)');
  else if (!sdkCompatible(o.sdkVersion)) errors.push(`sdkVersion ${o.sdkVersion} is not compatible with this BugOS (SDK ${SDK_VERSION})`);
  if (o.entry !== "main.js") errors.push('"entry" must be "main.js"');
  const list = (k: string, v: unknown, allowed?: readonly string[]) => {
    if (!Array.isArray(v) || v.some((x) => typeof x !== "string")) return void errors.push(`"${k}" must be an array of strings`);
    if (new Set(v).size !== v.length) errors.push(`"${k}" has duplicates`);
    if (allowed) for (const x of v) if (!allowed.includes(x)) errors.push(`"${k}" has unknown entry "${x}"`);
  };
  list("permissions", o.permissions, PERMISSIONS);
  list("events", o.events, EVENTS);
  if (typeof o.requirements !== "object" || o.requirements === null) errors.push('"requirements" is required');
  else {
    list("requirements.capabilities", o.requirements.capabilities);
    list("requirements.ai", o.requirements.ai, AI_CAPABILITIES);
    if (o.requirements.optionalAi !== undefined) list("requirements.optionalAi", o.requirements.optionalAi, AI_CAPABILITIES);
  }
  if (o.icon !== undefined) {
    if (typeof o.icon !== "object" || o.icon === null || !ICON_SYMBOLS.includes(o.icon.symbol)) errors.push(`"icon.symbol" must be one of ${ICON_SYMBOLS.join(", ")}`);
    else if (!/^#[0-9a-fA-F]{6}$/.test(o.icon.color ?? "")) errors.push('"icon.color" must be a colour such as #C6F36B');
  }
  if (o.setup !== undefined) {
    const h = o.setup?.highlights;
    if (!Array.isArray(h) || h.length > 4 || h.some((x) => typeof x !== "object" || x === null || typeof x.title !== "string" || !x.title || x.title.length > 60 || typeof x.text !== "string" || !x.text || x.text.length > 200))
      errors.push('"setup.highlights" must be up to four { title, text } entries');
  }
  if (o.settings !== undefined) {
    if (!Array.isArray(o.settings) || o.settings.length > 20) errors.push('"settings" must be an array of at most 20 settings');
    else {
      const keys = new Set<string>();
      for (const st of o.settings) {
        if (typeof st !== "object" || st === null || typeof st.key !== "string" || !/^[a-z][a-zA-Z0-9]{0,39}$/.test(st.key)) { errors.push("each setting needs a camelCase \"key\""); continue; }
        if (keys.has(st.key)) errors.push(`setting "${st.key}" is declared twice`);
        keys.add(st.key);
        if (typeof st.label !== "string" || !st.label || st.label.length > 60) errors.push(`setting "${st.key}" needs a label`);
        if (st.description !== undefined && (typeof st.description !== "string" || st.description.length > 200)) errors.push(`setting "${st.key}" has an invalid description`);
        if (!["toggle", "choice", "text"].includes(st.type)) { errors.push(`setting "${st.key}" has unknown type "${st.type}"`); continue; }
        if (st.type === "choice" && (!Array.isArray(st.options) || st.options.length < 2 || st.options.length > 12 || st.options.some((op: any) => typeof op !== "object" || op === null || typeof op.value !== "string" || !op.value || typeof op.label !== "string" || !op.label)))
          { errors.push(`setting "${st.key}" needs two to twelve options`); continue; }
        const why = settingProblem(st, st.default);
        if (why) errors.push(`setting "${st.key}": default ${why}`);
      }
    }
  }
  const r = o.resources;
  if (typeof r !== "object" || r === null) errors.push('"resources" is required');
  else {
    if (typeof r.memoryMB !== "number" || r.memoryMB < 16 || r.memoryMB > 256) errors.push('"resources.memoryMB" must be between 16 and 256');
    if (typeof r.backgroundExecution !== "boolean") errors.push('"resources.backgroundExecution" must be a boolean');
    if (typeof r.networkAccess !== "boolean") errors.push('"resources.networkAccess" must be a boolean');
    if (Array.isArray(o.permissions) && o.permissions.includes("network") !== (r.networkAccess === true))
      errors.push('the "network" permission and "resources.networkAccess" must be declared together');
  }
  return errors;
}

/** Pre-1.0: the minor version must match. */
export function sdkCompatible(appSdk: string, hostSdk: string = SDK_VERSION): boolean {
  const [aMaj, aMin] = appSdk.split(".").map(Number);
  const [hMaj, hMin] = hostSdk.split(".").map(Number);
  return aMaj === hMaj && (aMaj > 0 ? aMin <= hMin : aMin === hMin);
}

export type { AppManifest };
