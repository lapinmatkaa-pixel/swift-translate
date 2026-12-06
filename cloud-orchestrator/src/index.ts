/**
 * SwiftTranslate Cloud Orchestrator — Cloudflare Workers (edge).
 *
 * Uç noktalar:
 *   GET  /health            → sağlık + aktif sağlayıcı adı (sır içermez)
 *   GET  /ws                → WebSocket (translate.req / translate.res)
 *   POST /v1/translate      → HTTP yedeği (WebSocket kuramayan istemciler için)
 *
 * Akış (her iki taşıma için ortak):
 *   istek doğrula → token listesini metinle karşılaştır → sağlayıcıyı çağır →
 *   `runGroundingGuards` → kabul edilmezse bir kez sıkılaştırılmış talimatla tekrar dene →
 *   hâlâ geçmiyorsa açık hata kodu döndür.
 *
 * Sağlayıcı seçimi `providers/index.ts` içindedir: endpoint + API anahtarı tanımlıysa
 * gerçek model, değilse (veya DEV_ECHO=1 ise) echo modu. Sunucu düz metin görmez:
 * `text` her zaman istemcide maskelenmiş metindir ve hiçbir metin kalıcı saklanmaz.
 */

import {
  PROTOCOL_VERSION,
  errorResponse,
  parseTranslateRequest,
  successResponse,
  tokensInText,
  type ErrorCode,
  type TranslateGuards,
  type TranslateRequest,
  type TranslateResponse,
} from "./protocol.js";
import { RETRY_INSTRUCTION, runGroundingGuards, type GuardReport } from "./groundingGuard.js";
import { ProviderError, createProvider, type ProviderEnv } from "./providers/index.js";

export interface Env extends ProviderEnv {
  /** Virgülle ayrılmış origin listesi. Varsayılan: "*". */
  ALLOWED_ORIGINS?: string;
  RATE_LIMIT_PER_MINUTE?: string;
}

const MAX_BODY_BYTES = 64 * 1024;
const MAX_ATTEMPTS = 2;

const rateBuckets = new Map<string, { count: number; resetAt: number }>();

function corsHeaders(request: Request, env: Env): Headers {
  const allowed = (env.ALLOWED_ORIGINS ?? "*")
    .split(",")
    .map((entry) => entry.trim())
    .filter((entry) => entry.length > 0);
  const origin = request.headers.get("Origin") ?? "";
  const allowOrigin = allowed.includes("*") ? "*" : allowed.includes(origin) ? origin : allowed[0] ?? "null";

  const headers = new Headers();
  headers.set("Access-Control-Allow-Origin", allowOrigin);
  headers.set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
  headers.set("Access-Control-Allow-Headers", "Content-Type, Authorization");
  headers.set("Access-Control-Max-Age", "86400");
  headers.set("Vary", "Origin");
  return headers;
}

function originAllowed(request: Request, env: Env): boolean {
  const configured = env.ALLOWED_ORIGINS?.trim();
  if (!configured || configured === "*") return true;
  const origin = request.headers.get("Origin");
  if (!origin) return true; // yerel istemciler (Android) Origin göndermez
  return configured.split(",").map((entry) => entry.trim()).includes(origin);
}

function json(payload: unknown, status: number, headers?: Headers): Response {
  const merged = headers ?? new Headers();
  merged.set("Content-Type", "application/json; charset=utf-8");
  merged.set("Cache-Control", "no-store");
  return new Response(JSON.stringify(payload), { status, headers: merged });
}

function clientKey(request: Request): string {
  return (
    request.headers.get("cf-connecting-ip") ??
    request.headers.get("x-forwarded-for")?.split(",")[0]?.trim() ??
    "anonymous"
  );
}

function allowRequest(request: Request, env: Env): boolean {
  const limit = Number.parseInt(env.RATE_LIMIT_PER_MINUTE ?? "60", 10);
  if (!Number.isFinite(limit) || limit <= 0) return true;

  const key = clientKey(request);
  const now = Date.now();
  const bucket = rateBuckets.get(key);

  if (!bucket || bucket.resetAt <= now) {
    rateBuckets.set(key, { count: 1, resetAt: now + 60_000 });
    if (rateBuckets.size > 5_000) {
      for (const [existingKey, existing] of rateBuckets) {
        if (existing.resetAt <= now) rateBuckets.delete(existingKey);
      }
    }
    return true;
  }

  bucket.count += 1;
  return bucket.count <= limit;
}

function sameSet(left: string[], right: string[]): boolean {
  if (left.length !== right.length) return false;
  const sortedLeft = [...left].sort();
  const sortedRight = [...right].sort();
  return sortedLeft.every((value, index) => value === sortedRight[index]);
}

function buildGuards(report: GuardReport | null, startedAt: number, attempts: number): TranslateGuards {
  return {
    token_integrity: report?.tokenIntegrity.ok ?? false,
    conversational_leak: report?.leak.ok ?? false,
    latency_ms: Date.now() - startedAt,
    attempts,
    repairs: report?.repairs ?? [],
  };
}

/** Doğrulanmış isteği çevirir; guard'lar geçmezse en fazla bir kez tekrar dener. */
export async function processTranslation(request: TranslateRequest, env: Env): Promise<TranslateResponse> {
  const started = Date.now();
  const declared = request.tokens;
  const found = tokensInText(request.text);

  if (!sameSet(declared, found)) {
    return errorResponse(
      request,
      "BAD_REQUEST",
      "tokens alanı metindeki {{TAG_N}} yer tutucularıyla eşleşmiyor. Maskeleme istemcide bozulmuş olabilir.",
      false
    );
  }

  const provider = createProvider(env);
  let lastReport: GuardReport | null = null;
  let attempts = 0;

  for (let attempt = 1; attempt <= MAX_ATTEMPTS; attempt += 1) {
    attempts = attempt;

    let candidate: string;
    try {
      candidate = await provider.translate({
        text: request.text,
        tokens: request.tokens,
        sourceLang: request.source_lang,
        targetLang: request.target_lang,
        mode: request.mode,
        contextMessages: request.context_messages,
        contextWindow: request.context_window,
        glossary: request.glossary,
        retryInstruction: attempt > 1 ? RETRY_INSTRUCTION : undefined,
        rejectedIssues: lastReport?.issues,
      });
    } catch (cause) {
      const error =
        cause instanceof ProviderError
          ? cause
          : new ProviderError("Beklenmeyen sağlayıcı hatası.", true);
      const code: ErrorCode = "UPSTREAM_ERROR";
      return errorResponse(
        request,
        code,
        error.message,
        error.retryable,
        buildGuards(lastReport, started, attempts)
      );
    }

    const report = runGroundingGuards(request.text, candidate);
    lastReport = report;

    if (report.accepted) {
      return successResponse(request, report.candidate, buildGuards(report, started, attempts));
    }
  }

  const failureCode: ErrorCode = lastReport?.failureCode ?? "CONVERSATIONAL_LEAK";
  const detail = lastReport?.issues.join(" | ") ?? "Bilinmeyen guard hatası.";
  return errorResponse(
    request,
    failureCode,
    failureCode === "TOKEN_INTEGRITY"
      ? `Çeviri yer tutucuları korumadı: ${detail}`
      : `Çeviri çıktısı çeviri sınırlarını aştı: ${detail}`,
    true,
    buildGuards(lastReport, started, attempts)
  );
}

async function handleSocketMessage(socket: WebSocket, raw: string | ArrayBuffer, env: Env): Promise<void> {
  let parsed: unknown;
  try {
    parsed = typeof raw === "string" ? JSON.parse(raw) : JSON.parse(new TextDecoder().decode(raw));
  } catch {
    socket.send(JSON.stringify(errorResponse(null, "BAD_REQUEST", "Geçersiz JSON.", false)));
    return;
  }

  const parsedRequest = parseTranslateRequest(parsed);
  if (!parsedRequest.ok) {
    const id =
      typeof parsed === "object" && parsed !== null && typeof (parsed as Record<string, unknown>).id === "string"
        ? ((parsed as Record<string, unknown>).id as string)
        : null;
    socket.send(JSON.stringify(errorResponse(id ? { id } : null, "BAD_REQUEST", parsedRequest.error.message, false)));
    return;
  }

  const response = await processTranslation(parsedRequest.value, env);
  socket.send(JSON.stringify(response));
}

function openSocket(env: Env): Response {
  const pair = new WebSocketPair();
  const client = pair[0];
  const server = pair[1];

  server.accept();

  server.addEventListener("message", (event: MessageEvent) => {
    const data = event.data as string | ArrayBuffer;
    void handleSocketMessage(server, data, env).catch(() => {
      try {
        server.send(JSON.stringify(errorResponse(null, "INTERNAL", "Sunucu hatası.", true)));
      } catch {
        server.close(1011, "internal error");
      }
    });
  });

  server.addEventListener("error", () => {
    try {
      server.close(1011, "socket error");
    } catch {
      // zaten kapalı
    }
  });

  return new Response(null, { status: 101, webSocket: client });
}

export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    const url = new URL(request.url);
    const cors = corsHeaders(request, env);

    if (request.method === "OPTIONS") {
      return new Response(null, { status: 204, headers: cors });
    }

    if (url.pathname === "/health") {
      return json(
        {
          ok: true,
          service: "swift-translate-orchestrator",
          protocol: PROTOCOL_VERSION,
          provider: createProvider(env).name,
          now: Date.now(),
        },
        200,
        cors
      );
    }

    if (!originAllowed(request, env)) {
      return json(errorResponse(null, "BAD_REQUEST", "Origin izinli değil.", false), 403, cors);
    }

    if (url.pathname === "/ws") {
      if (request.headers.get("Upgrade")?.toLowerCase() !== "websocket") {
        return json(errorResponse(null, "BAD_REQUEST", "WebSocket yükseltmesi gerekli.", false), 426, cors);
      }
      return openSocket(env);
    }

    if (url.pathname === "/v1/translate") {
      if (request.method !== "POST") {
        return json(errorResponse(null, "BAD_REQUEST", "Yalnızca POST desteklenir.", false), 405, cors);
      }

      const declaredLength = Number.parseInt(request.headers.get("content-length") ?? "0", 10);
      if (Number.isFinite(declaredLength) && declaredLength > MAX_BODY_BYTES) {
        return json(errorResponse(null, "BAD_REQUEST", "Gövde çok büyük.", false), 413, cors);
      }

      if (!allowRequest(request, env)) {
        return json(errorResponse(null, "RATE_LIMITED", "Dakikalık istek sınırı aşıldı.", true), 429, cors);
      }

      let body: unknown;
      try {
        body = await request.json();
      } catch {
        return json(errorResponse(null, "BAD_REQUEST", "Geçersiz JSON gövdesi.", false), 400, cors);
      }

      const parsedRequest = parseTranslateRequest(body);
      if (!parsedRequest.ok) {
        return json(errorResponse(null, "BAD_REQUEST", parsedRequest.error.message, false), 400, cors);
      }

      const response = await processTranslation(parsedRequest.value, env);
      return json(response, response.ok ? 200 : 422, cors);
    }

    return json(errorResponse(null, "BAD_REQUEST", "Bilinmeyen uç nokta.", false), 404, cors);
  },
} satisfies ExportedHandler<Env>;
