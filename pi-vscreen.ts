/**
 * Pi Virtual Screen extension (pi-vscreen)
 *
 * A complete Android background virtual-screen control layer bundled with the
 * extension. The extension deploys a small privileged daemon (Java, run via
 * app_process as shell uid 2000 through Shizuku) and talks to it over an
 * authenticated loopback HTTP socket.
 *
 * Absorbed design ideas from the best open-source virtual-screen engines:
 *  - persistent privileged service (no per-action process spawn)
 *  - direct InputManager.injectInputEvent with displayId (no `input` spawn)
 *  - ImageReader latest-frame cache + JPEG cache (never "no frame" when idle)
 *  - shell-identity UiAutomation accessibility tree with stale-ref detection
 *  - accessibility SET_TEXT with read-back verification (no soft keyboard)
 *  - IME HIDE policy + display-0 refusal guards
 *  - batch action steps + closed-loop waits (waitText/waitChange/waitIdle)
 *  - loopback token auth, launch only on the agent display
 */
import { type ExtensionAPI } from "@earendil-works/pi-coding-agent";
import { StringEnum } from "@earendil-works/pi-ai";
import { Type } from "typebox";
import { createHash, randomBytes } from "node:crypto";
import { gzipSync } from "node:zlib";
import { existsSync, readFileSync, writeFileSync, mkdirSync } from "node:fs";
import { readFile } from "node:fs/promises";
import { homedir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const TOOL_NAME = "vscreen";
const DAEMON_PORT = 7811;
const REMOTE_DIR = "/data/local/tmp/pi-vscreen";
const REMOTE_DEX = REMOTE_DIR + "/classes.dex";
const AGENT_DIR = process.env.PI_CODING_AGENT_DIR || join(homedir(), ".pi", "agent");
const STATE_FILE = join(AGENT_DIR, "pi-vscreen-state.json");
const CHUNK = 16000;

type BridgeConfig = { port: number; token: string };
type DaemonState = { port: number; token: string; dexHash?: string };

let bridgeCached: BridgeConfig | null = null;
let daemonState: DaemonState | null = null;
let ensurePromise: Promise<DaemonState> | null = null;
let lastError: string | null = null;

// ---------------------------------------------------------------- bridge

async function readBridge(force = false): Promise<BridgeConfig> {
  if (bridgeCached && !force) return bridgeCached;
  const candidates = [
    process.env.PI_ANDROID_BRIDGE_FILE,
    process.env.PI_CODING_AGENT_DIR && join(process.env.PI_CODING_AGENT_DIR, "device-bridge.json"),
    join(homedir(), ".pi", "agent", "device-bridge.json"),
    join(homedir(), ".pi", "device-bridge.json"),
  ].filter((x): x is string => Boolean(x));
  for (const path of candidates) {
    try {
      const cfg = JSON.parse(readFileSync(path, "utf8"));
      if (typeof cfg.port === "number" && typeof cfg.token === "string" && cfg.token.length > 0) {
        bridgeCached = { port: cfg.port, token: cfg.token };
        return bridgeCached;
      }
    } catch {
      // try next
    }
  }
  throw new Error("Android bridge config not found (device-bridge.json)");
}

async function bridgeCall(path: string, body: unknown, timeoutMs = 30000): Promise<any> {
  const cfg = await readBridge();
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  try {
    const res = await fetch(`http://127.0.0.1:${cfg.port}${path}`, {
      method: "POST",
      headers: { "Content-Type": "application/json", Authorization: `Bearer ${cfg.token}` },
      body: JSON.stringify(body ?? {}),
      signal: controller.signal,
    });
    const text = await res.text();
    let data: any;
    try {
      data = text ? JSON.parse(text) : {};
    } catch {
      throw new Error(`Invalid bridge JSON (${res.status}): ${text.slice(0, 200)}`);
    }
    if (res.status === 401) {
      const fresh = await readBridge(true);
      if (fresh.token !== cfg.token) return bridgeCall(path, body, timeoutMs);
    }
    if (!res.ok || data.ok === false) {
      const reason = data.reason || data.error || `Bridge error ${res.status}`;
      const code = data.code ? `[${data.code}] ` : "";
      throw new Error(`${code}${reason}`);
    }
    return data;
  } finally {
    clearTimeout(timer);
  }
}

async function shizukuExec(command: string, timeoutMs = 30000): Promise<string> {
  const res = await bridgeCall("/app/shizuku/exec", { command, timeoutMs }, timeoutMs + 15000);
  if (res.exitCode !== 0) {
    const detail = (res.stderr || res.stdout || "").toString().trim().slice(0, 600);
    throw new Error(`Shizuku command failed (exit ${res.exitCode}): ${detail}`);
  }
  return String(res.stdout || "");
}

// ---------------------------------------------------------------- daemon HTTP

async function daemonRaw(port: number, token: string, path: string, body: unknown, timeoutMs: number): Promise<any> {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  try {
    const res = await fetch(`http://127.0.0.1:${port}${path}`, {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-Token": token },
      body: JSON.stringify(body ?? {}),
      signal: controller.signal,
    });
    const text = await res.text();
    let data: any;
    try {
      data = text ? JSON.parse(text) : {};
    } catch {
      throw new Error(`Invalid daemon JSON (${res.status}): ${text.slice(0, 200)}`);
    }
    if (!res.ok) {
      const code = data.code ? `[${data.code}] ` : "";
      throw new Error(`${code}${data.error || `daemon error ${res.status}`}`);
    }
    return data;
  } finally {
    clearTimeout(timer);
  }
}

function loadState(): DaemonState {
  if (daemonState) return daemonState;
  try {
    const raw = JSON.parse(readFileSync(STATE_FILE, "utf8"));
    if (typeof raw.token === "string" && raw.token.length >= 16) {
      daemonState = { port: DAEMON_PORT, token: raw.token, dexHash: raw.dexHash };
      return daemonState;
    }
  } catch {
    // create new
  }
  daemonState = { port: DAEMON_PORT, token: randomBytes(24).toString("hex") };
  saveState();
  return daemonState;
}

function saveState() {
  try {
    mkdirSync(dirname(STATE_FILE), { recursive: true });
    writeFileSync(STATE_FILE, JSON.stringify(daemonState, null, 2), { mode: 0o600 });
  } catch {
    // non-fatal
  }
}

function findDexPath(): string {
  const candidates: string[] = [];
  try {
    candidates.push(join(dirname(fileURLToPath(import.meta.url)), "pi-vscreen.dex"));
  } catch {
    // ignore
  }
  candidates.push(join(AGENT_DIR, "extensions", "pi-vscreen.dex"));
  candidates.push(join(homedir(), ".pi", "agent", "extensions", "pi-vscreen.dex"));
  for (const p of candidates) if (existsSync(p)) return p;
  throw new Error(`pi-vscreen.dex not found (looked in: ${candidates.join(", ")})`);
}

async function dexHash(): Promise<{ path: string; data: Buffer; sha256: string }> {
  const path = findDexPath();
  const data = await readFile(path);
  return { path, data, sha256: createHash("sha256").update(data).digest("hex") };
}

async function deployDex(force = false): Promise<string> {
  const dex = await dexHash();
  if (!force) {
    try {
      const out = await shizukuExec(`sha256sum ${REMOTE_DEX} 2>/dev/null || true`, 5000);
      if (out.trim().startsWith(dex.sha256)) return dex.sha256;
    } catch {
      // redeploy
    }
  }
  const b64 = gzipSync(dex.data, { level: 9 }).toString("base64");
  await shizukuExec(`mkdir -p ${REMOTE_DIR} && chmod 777 ${REMOTE_DIR} && : > ${REMOTE_DIR}/dex.b64`, 10000);
  for (let i = 0; i < b64.length; i += CHUNK) {
    const chunk = b64.slice(i, i + CHUNK);
    await shizukuExec(`printf '%s' '${chunk}' >> ${REMOTE_DIR}/dex.b64`, 10000);
  }
  const out = await shizukuExec(
    `base64 -d ${REMOTE_DIR}/dex.b64 | gzip -dc > ${REMOTE_DEX} && chmod 644 ${REMOTE_DEX} && rm -f ${REMOTE_DIR}/dex.b64 && sha256sum ${REMOTE_DEX}`,
    15000,
  );
  const got = out.trim().split(/\s+/)[0];
  if (got !== dex.sha256) throw new Error(`dex hash mismatch after deploy: ${got} != ${dex.sha256}`);
  return dex.sha256;
}

async function tryStatus(port: number, token: string, timeoutMs = 1200): Promise<any | null> {
  try {
    const st = await daemonRaw(port, token, "/status", {}, timeoutMs);
    return st.ok ? st : null;
  } catch {
    return null;
  }
}

async function startDaemon(forceRestart: boolean): Promise<DaemonState> {
  const st = loadState();
  const localSha = (await dexHash()).sha256;
  if (!forceRestart && st.dexHash === localSha) {
    const existing = await tryStatus(st.port, st.token, 1200);
    if (existing) {
      if ((existing.displayId ?? -1) <= 0) {
        await daemonRaw(st.port, st.token, "/create", { width: 1080, height: 2400, dpi: 420 }, 15000);
      }
      return st;
    }
  }
  const sha = await deployDex(false);
  st.dexHash = sha;
  saveState();
  await shizukuExec(`pkill -f '[a]ether.vscreen.PiVScreen' 2>/dev/null; pkill -f '[a]ether.vscreen.UiAgentMain' 2>/dev/null; true`, 8000);
  const launchCmd =
    `cd ${REMOTE_DIR} && (PI_VSCREEN_TOKEN='${st.token}' CLASSPATH=${REMOTE_DEX} nohup app_process /system/bin aether.vscreen.PiVScreen ${st.port} > ${REMOTE_DIR}/daemon.log 2>&1 &); sleep 0.25; cat ${REMOTE_DIR}/daemon.log 2>/dev/null || true`;
  const launchOut = await shizukuExec(launchCmd, 12000);
  const deadline = Date.now() + 6000;
  let status: any = null;
  while (Date.now() < deadline) {
    status = await tryStatus(st.port, st.token, 800);
    if (status) break;
    await new Promise((r) => setTimeout(r, 150));
  }
  if (!status) {
    const log = await shizukuExec(`tail -40 ${REMOTE_DIR}/daemon.log 2>/dev/null || true`, 5000).catch(() => "");
    throw new Error(`vscreen daemon failed to start. log:\n${log || launchOut}`);
  }
  if ((status.displayId ?? -1) <= 0) {
    await daemonRaw(st.port, st.token, "/create", { width: 1080, height: 2400, dpi: 420 }, 15000);
  }
  return st;
}

async function ensureDaemon(forceRestart = false): Promise<DaemonState> {
  if (forceRestart) ensurePromise = null;
  if (!ensurePromise) {
    ensurePromise = startDaemon(forceRestart).catch((err) => {
      ensurePromise = null;
      lastError = err instanceof Error ? err.message : String(err);
      throw err;
    });
  }
  return ensurePromise;
}

async function daemonCall(path: string, body: unknown = {}, timeoutMs = 30000): Promise<any> {
  const st = await ensureDaemon();
  try {
    return await daemonRaw(st.port, st.token, path, body, timeoutMs);
  } catch (err) {
    // one transparent restart if the daemon died
    const alive = await tryStatus(st.port, st.token, 700);
    if (alive) throw err;
    ensurePromise = null;
    const fresh = await ensureDaemon(false);
    return daemonRaw(fresh.port, fresh.token, path, body, timeoutMs);
  }
}

function ensureOk(r: any): any {
  if (r && r.ok === false) {
    const code = r.code ? `[${r.code}] ` : "";
    throw new Error(`${code}${r.error || JSON.stringify(r).slice(0, 400)}`);
  }
  return r;
}

async function shutdownDaemon(): Promise<void> {
  const st = daemonState || loadState();
  try {
    await daemonRaw(st.port, st.token, "/shutdown", {}, 1500);
  } catch {
    // already gone
  }
  try {
    await shizukuExec(`pkill -f '[a]ether.vscreen.PiVScreen' 2>/dev/null; pkill -f '[a]ether.vscreen.UiAgentMain' 2>/dev/null; true`, 6000);
  } catch {
    // ignore
  }
  ensurePromise = null;
}

// ---------------------------------------------------------------- result helpers

function stripImage(payload: any): any {
  if (!payload || typeof payload !== "object") return payload;
  const copy: any = { ...payload };
  delete copy.imageBase64;
  if (copy.observe) copy.observe = stripImage(copy.observe);
  if (copy.act) copy.act = stripImage(copy.act);
  return copy;
}

function imageBlock(payload: any): any | null {
  const src = payload?.observe?.imageBase64 ? payload.observe : payload;
  if (!src?.imageBase64) return null;
  return {
    type: "image",
    data: src.imageBase64,
    mimeType: src.mime || "image/jpeg",
  };
}

function buildResult(payload: any, opts?: { isError?: boolean }) {
  const clean = stripImage(payload);
  const content: any[] = [{ type: "text", text: JSON.stringify(clean) }];
  const img = imageBlock(payload);
  if (img) content.push(img);
  return {
    content,
    details: clean,
    structuredContent: clean,
    ...(opts?.isError || payload?.ok === false ? { isError: true } : {}),
  };
}

// ---------------------------------------------------------------- schemas

const StepSchema = Type.Object({
  type: StringEnum(
    [
      "tap",
      "click",
      "longClick",
      "swipe",
      "longPress",
      "scroll",
      "text",
      "setText",
      "key",
      "launch",
      "wait",
      "waitText",
      "waitChange",
      "waitIdle",
      "clip",
    ],
    { description: "step type" },
  ),
  x: Type.Optional(Type.Number()),
  y: Type.Optional(Type.Number()),
  x1: Type.Optional(Type.Number()),
  y1: Type.Optional(Type.Number()),
  x2: Type.Optional(Type.Number()),
  y2: Type.Optional(Type.Number()),
  points: Type.Optional(Type.Array(Type.Array(Type.Number()), { description: "swipe path [[x,y],...]" })),
  durationMs: Type.Optional(Type.Number()),
  ms: Type.Optional(Type.Number()),
  timeoutMs: Type.Optional(Type.Number()),
  quietMs: Type.Optional(Type.Number()),
  minDiff: Type.Optional(Type.Number()),
  text: Type.Optional(Type.String()),
  textSel: Type.Optional(Type.String({ description: "setText: match node text (use 'text' for the value)" })),
  replace: Type.Optional(Type.Boolean()),
  ref: Type.Optional(Type.String({ description: "node ref from observe" })),
  desc: Type.Optional(Type.String()),
  rid: Type.Optional(Type.String()),
  cls: Type.Optional(Type.String()),
  exact: Type.Optional(Type.Boolean()),
  index: Type.Optional(Type.Number()),
  key: Type.Optional(Type.String({ description: "BACK/HOME/ENTER/DEL/TAB/SPACE/SEARCH/MENU/APP_SWITCH/UP/DOWN/LEFT/RIGHT/PASTE/..." })),
  code: Type.Optional(Type.Number()),
  meta: Type.Optional(Type.Number()),
  direction: Type.Optional(StringEnum(["up", "down", "left", "right"])),
  amount: Type.Optional(Type.Number({ description: "scroll fraction 0.05..0.9 (def 0.45)" })),
  package: Type.Optional(Type.String()),
  uri: Type.Optional(Type.String()),
  component: Type.Optional(Type.String()),
  waitMs: Type.Optional(Type.Number()),
  restart: Type.Optional(Type.Boolean()),
});

const VsParams = Type.Object({
  action: StringEnum(
    ["status", "start", "launch", "observe", "screenshot", "nodes", "act", "apps", "clip", "preview", "close"],
    { description: "what to do" },
  ),
  width: Type.Optional(Type.Number({ description: "start: virtual display width (def 1080)" })),
  height: Type.Optional(Type.Number({ description: "start: virtual display height (def 2400)" })),
  dpi: Type.Optional(Type.Number({ description: "start: density (def 420)" })),
  package: Type.Optional(Type.String({ description: "launch: package name" })),
  uri: Type.Optional(Type.String({ description: "launch: deep-link URI" })),
  component: Type.Optional(Type.String({ description: "launch: explicit component" })),
  waitMs: Type.Optional(Type.Number({ description: "launch: wait for top app (def 2500)" })),
  restart: Type.Optional(Type.Boolean({ description: "launch: force-stop an existing task on another display first (def true)" })),
  screenshot: Type.Optional(Type.Boolean({ description: "observe/act: include JPEG image (def true)" })),
  nodes: Type.Optional(Type.Boolean({ description: "observe/act: include accessibility nodes (def true)" })),
  quality: Type.Optional(Type.Number({ description: "JPEG quality 1..100 (def 80)" })),
  maxWidth: Type.Optional(Type.Number({ description: "scale image down to this width (0=full; 720 is fast)" })),
  region: Type.Optional(Type.Array(Type.Number(), { description: "crop [x,y,w,h] before JPEG (zoom/OCR aid)" })),
  waitNewMs: Type.Optional(Type.Number({ description: "wait up to this long for a newer frame" })),
  maxNodes: Type.Optional(Type.Number({ description: "max returned nodes (def 250)" })),
  steps: Type.Optional(Type.Array(StepSchema, { description: "act: ordered input/wait/launch steps" })),
  stopOnError: Type.Optional(Type.Boolean({ description: "act: stop at first failed step (def true)" })),
  observeAfter: Type.Optional(Type.Boolean({ description: "act: return observe (nodes+image) after steps (def true)" })),
  filter: Type.Optional(Type.String({ description: "apps: package/label filter" })),
  limit: Type.Optional(Type.Number({ description: "apps: max results" })),
  text: Type.Optional(Type.String({ description: "clip: text to set; omit to read clipboard" })),
});

const VSCREEN_GUIDE = [
  "Use vscreen for Android background virtual-screen automation without touching the user's real screen (display 0 is always refused).",
  "Fast start: ONE vscreen(action=\"launch\", package=\"...\" or uri=\"...\") → ONE vscreen(action=\"observe\") (nodes + JPEG) or go straight to vscreen(action=\"act\") with steps. Do not poll observe in a loop while the app loads; put waitText/waitChange/waitIdle inside act. Screenshot is only needed when pixels matter: act already returns accessibility nodes by default (text/desc/rid/ref/center/clickable/editable) with no image.",
  "Prefer batching in vscreen(action=\"act\", steps=[...]) with waitText/waitChange/waitIdle for closed-loop confirmation; act returns a fresh accessibility observation by default WITHOUT a screenshot, but automatically attaches one when the screen has no usable nodes; set screenshot=true to force an image or observeAfter=false to skip. Foreground mode also uses the accessibility tree — screenshots are only needed when you want to look at pixels, not for every step.",
  "Step types: tap{x,y}, click{text|desc|rid|ref|x,y}, longClick, swipe{x1,y1,x2,y2,durationMs|points}, longPress{x,y}, scroll{direction,amount}, text{text,replace} (focused field, SET_TEXT verified), setText{ref|textSel|desc|rid,text}, key{key}, launch{package|uri|component}, wait{ms}, waitText{text,timeoutMs}, waitChange{timeoutMs}, waitIdle{quietMs}, clip{text}.",
  "Node refs are stale-checked; click by text/desc is usually more precise than coordinates. Use region=[x,y,w,h] and maxWidth=720 to zoom/read small text or reduce tokens.",
  "vscreen(action=\"apps\", filter=...) lists launchable packages; vscreen(action=\"status\") reports display/foreground app/frame state; vscreen(action=\"close\") stops the daemon and releases the virtual display.",
  "Pass mode=\"foreground\" to operate the user's real screen (display 0) instead of the off-screen virtual display: same nodes/input speed, visible to the user, no force-stop. Default mode is background and never touches display 0.",
  "vscreen(action=\"preview\", enabled=true|false) shows or hides a draggable floating live preview of the background virtual screen; its X button closes the preview, drag moves it, tap toggles size. Background operations automatically show the preview unless the user closed it (X / enabled=false); call preview enabled=true to re-enable auto preview.",
].join(" ");

// ---------------------------------------------------------------- extension

export default function piVScreenExtension(pi: ExtensionAPI) {
  pi.registerTool({
    name: TOOL_NAME,
    label: "Virtual Screen",
    description:
      "Control a persistent background Android virtual display via Shizuku: launch apps, read accessibility nodes + JPEG screenshot, batch tap/swipe/type/key actions with closed-loop waits. Never touches display 0.",
    promptSnippet:
      "Background Android virtual screen: launch apps, observe nodes+JPEG, batch input steps with waits",
    promptGuidelines: [VSCREEN_GUIDE],
    parameters: VsParams,
    executionMode: "sequential",
    annotations: { readOnlyHint: false, destructiveHint: true, openWorldHint: true },

    async execute(_toolCallId, params, signal, onUpdate, ctx) {
      const action = params.action;
      if (signal?.aborted) throw new Error("Cancelled");

      if (action === "close") {
        await shutdownDaemon();
        return buildResult({ ok: true, closed: true });
      }

      if (action === "status") {
        const st = await ensureDaemon();
        const s = await daemonRaw(st.port, st.token, "/status", {}, 8000);
        return buildResult(ensureOk(s));
      }

      if (action === "start") {
        const st = await ensureDaemon();
        const r = await daemonRaw(st.port, st.token, "/create", {
          width: params.width ?? 1080,
          height: params.height ?? 2400,
          dpi: params.dpi ?? 420,
        }, 15000);
        return buildResult(ensureOk(r));
      }

      if (action === "launch") {
        if (!params.package && !params.uri && !params.component) {
          throw new Error("launch requires package, uri or component");
        }
        const r = await daemonCall("/launch", {
          package: params.package,
          uri: params.uri,
          component: params.component,
          waitMs: params.waitMs ?? 2500,
          restart: params.restart ?? true,
          foreground: params.mode === "foreground",
        }, 20000);
        return buildResult(r);
      }

      if (action === "preview") {
        const r = await daemonCall("/preview", {
          enabled: params.enabled ?? true,
          width: params.width,
          x: params.x,
          y: params.y,
        }, 8000);
        return buildResult(ensureOk(r));
      }

      if (action === "apps") {
        const r = await daemonCall("/apps", { filter: params.filter ?? "", limit: params.limit ?? 200 }, 15000);
        return buildResult(ensureOk(r));
      }

      if (action === "clip") {
        const r = await daemonCall("/clip", params.text !== undefined ? { text: params.text } : {}, 8000);
        return buildResult(ensureOk(r));
      }

      const fg = params.mode === "foreground";
      const observeBody = (defaultShot = true) => ({
        screenshot: params.screenshot ?? defaultShot,
        nodes: params.nodes ?? true,
        quality: params.quality ?? 80,
        maxWidth: params.maxWidth ?? 720,
        region: params.region,
        waitNewMs: params.waitNewMs ?? 0,
        maxNodes: params.maxNodes ?? 250,
        foreground: fg,
      });

      if (action === "observe") {
        const r = await daemonCall("/observe", observeBody(), 20000);
        return buildResult(ensureOk(r));
      }

      if (action === "screenshot") {
        const r = await daemonCall("/screenshot", {
          quality: params.quality ?? 80,
          maxWidth: params.maxWidth ?? 720,
          region: params.region,
          waitNewMs: params.waitNewMs ?? 0,
          foreground: fg,
        }, 15000);
        return buildResult(ensureOk(r));
      }

      if (action === "nodes") {
        const r = await daemonCall("/nodes", { maxNodes: params.maxNodes ?? 250, foreground: fg }, 12000);
        return buildResult(ensureOk(r));
      }

      if (action === "act") {
        if (!Array.isArray(params.steps) || params.steps.length === 0) {
          throw new Error("act requires steps[]");
        }
        onUpdate?.({
          content: [{ type: "text", text: `vscreen act: ${params.steps.length} step(s)` }],
          details: { pending: true, steps: params.steps.length },
        });
        const actRes = await daemonCall("/act", {
          steps: params.steps,
          stopOnError: params.stopOnError ?? true,
          foreground: fg,
        }, 90000);
        if (params.observeAfter === false) {
          return buildResult(actRes);
        }
        const obs = await daemonCall("/observe", {
          ...observeBody(false),
          waitNewMs: params.waitNewMs ?? 140,
        }, 20000).catch((err) => ({ ok: false, error: String(err) }));
        // Safety net: a screen with no usable accessibility nodes (canvas, image-only
        // pages, games, WebView gaps) would leave the model blind with nodes only.
        // Retry the node tree once first (launch transitions often time out), then
        // attach a screenshot only if the tree is still empty/unavailable.
        let nodesUsable = Array.isArray(obs?.nodes) && obs.nodes.length > 0 && !obs?.nodesError;
        if (params.screenshot !== false && !nodesUsable && !obs?.imageBase64) {
          await new Promise((r) => setTimeout(r, 300));
          try {
            const retry = await daemonCall("/nodes", { maxNodes: params.maxNodes ?? 250, foreground: fg }, 12000);
            if (Array.isArray(retry?.nodes) && retry.nodes.length > 0) {
              obs.nodes = retry.nodes;
              obs.nodesTotal = retry.nodesTotal;
              obs.windows = retry.windows;
              delete obs.nodesError;
              nodesUsable = true;
            }
          } catch {
            // still unavailable
          }
        }
        if (params.screenshot !== false && !nodesUsable && !obs?.imageBase64) {
          try {
            const shot = await daemonCall("/screenshot", {
              quality: params.quality ?? 80,
              maxWidth: params.maxWidth ?? 720,
              region: params.region,
              waitNewMs: params.waitNewMs ?? 0,
              foreground: fg,
            }, 12000);
            if (shot?.imageBase64) {
              obs.imageBase64 = shot.imageBase64;
              obs.mime = shot.mime ?? "image/jpeg";
              obs.imageWidth = shot.imageWidth;
              obs.imageHeight = shot.imageHeight;
              obs.imageBytes = shot.imageBytes;
              obs.fallbackScreenshot = true;
            }
          } catch {
            // keep the node-only observation if the screenshot also fails
          }
        }
        return buildResult({ ok: actRes.ok !== false, act: actRes, observe: obs }, { isError: actRes.ok === false });
      }

      throw new Error(`Unsupported vscreen action: ${String(action)}`);
    },
  });

  pi.registerCommand("vscreen", {
    description: "Inspect, start/restart or stop the Pi virtual screen daemon",
    getArgumentCompletions(prefix: string) {
      const subs = [
        { value: "status", label: "status", description: "Show daemon/display/foreground app status" },
        { value: "start", label: "start", description: "Start or recreate the virtual display" },
        { value: "restart", label: "restart", description: "Restart the privileged daemon" },
        { value: "stop", label: "stop", description: "Stop the daemon and release the display" },
        { value: "preview", label: "preview on|off", description: "Show or hide the floating live preview" },
      ];
      const p = prefix.trim().toLowerCase();
      return p ? subs.filter((s) => s.value.startsWith(p)) : subs;
    },
    async handler(args, ctx) {
      const sub = (args.trim().split(/\s+/)[0] || "status").toLowerCase();
      try {
        if (sub === "preview") {
          const on = (args.trim().split(/\s+/)[1] || "on").toLowerCase() !== "off";
          const r = await daemonCall("/preview", { enabled: on }, 8000);
          ctx.ui.notify(`vscreen preview ${on ? "shown" : "hidden"}${r.visible ? ` (${r.width}x${r.height})` : ""}`, "info");
          return;
        }
        if (sub === "stop") {
          await shutdownDaemon();
          ctx.ui.notify("vscreen daemon stopped", "info");
          return;
        }
        if (sub === "restart") {
          await ensureDaemon(true);
          const st = loadState();
          const status = await daemonRaw(st.port, st.token, "/status", {}, 8000);
          ctx.ui.notify(`vscreen restarted: display ${status.displayId} (${status.width}x${status.height})`, "info");
          return;
        }
        if (sub === "start") {
          const st = await ensureDaemon(true);
          const status = await daemonRaw(st.port, st.token, "/status", {}, 8000);
          ctx.ui.notify(`vscreen ready: display ${status.displayId} (${status.width}x${status.height})`, "info");
          return;
        }
        const st = await ensureDaemon();
        const status = await daemonRaw(st.port, st.token, "/status", {}, 8000);
        const app = status.app ? `${status.app.package}/${status.app.activity}` : "(no foreground app)";
        ctx.ui.notify(
          `vscreen display=${status.displayId} ${status.width}x${status.height}@${status.dpi} frame=${status.frameVersion} app=${app}`,
          "info",
        );
      } catch (err) {
        const msg = err instanceof Error ? err.message : String(err);
        ctx.ui.notify(`vscreen: ${msg}`, "warning");
      }
    },
  });

  pi.on("session_start", async (_event, ctx) => {
    try {
      const active = pi.getActiveTools();
      if (!active.includes(TOOL_NAME)) {
        pi.setActiveTools([...active, TOOL_NAME]);
      }
    } catch {
      // ignore activation failure
    }
    ensureDaemon()
      .then(async (st) => {
        // Preview suppression is per-session: a fresh Pi session clears any
        // previous session's "closed by X" state, so the next background
        // operation shows the floating preview again automatically.
        await daemonRaw(st.port, st.token, "/preview", { reset: true }, 5000);
      })
      .catch((err) => {
        lastError = err instanceof Error ? err.message : String(err);
      });
  });

  pi.on("session_shutdown", async () => {
    await shutdownDaemon();
  });
}
