/**
 * SwiftTranslate tel protokolü (v1.0).
 *
 * İstemci → sunucu:  { "type": "translate.req", ... }
 * Sunucu → istemci:  { "type": "translate.res", ... }
 *
 * Tasarım kararları:
 *  - `text` alanı HER ZAMAN maskelenmiş metindir. Düz metin sunucuya hiçbir zaman gitmez.
 *  - `tokens`, maskelenmiş metinde bulunan `{{TAG_N}}` yer tutucularının tam listesidir.
 *    Sunucu bu listeyi metinden yeniden çıkarır ve eşleşmezse isteği reddeder; böylece
 *    istemci/sunucu arasında yer tutucu kayması sessizce kabul edilmez.
 *  - `id` istemci tarafından üretilir ve yanıtta aynen yankılanır (eşleştirme anahtarı).
 */

export const PROTOCOL_VERSION = "1.0";

export const MAX_TEXT_LENGTH = 8_000;
export const MAX_CONTEXT_LENGTH = 4_000;
export const MAX_CONTEXT_MESSAGES = 3;
export const MAX_CONTEXT_MESSAGE_LENGTH = 1_000;
export const MAX_TOKENS = 64;
export const MAX_GLOSSARY_ENTRIES = 200;

export const MODES = ["chat_incoming", "chat_outgoing", "game_overlay", "screen_ocr"] as const;
export type Mode = (typeof MODES)[number];

export type ErrorCode =
  | "BAD_REQUEST"
  | "TOKEN_INTEGRITY"
  | "CONVERSATIONAL_LEAK"
  | "UPSTREAM_ERROR"
  | "RATE_LIMITED"
  | "INTERNAL";

export interface TranslateError {
  code: ErrorCode;
  message: string;
  retryable: boolean;
}

export interface TranslateRequest {
  type: "translate.req";
  id: string;
  v: string;
  source_lang: string;
  target_lang: string;
  mode: Mode;
  text: string;
  tokens: string[];
  context_window?: string;
  /** Son 3 mesaja kadar bağlam (sağlayıcı adaptörü en fazla 3 tanesini enjekte eder). */
  context_messages?: string[];
  glossary?: Record<string, string>;
  client_ts?: number;
}

export interface TranslateGuards {
  token_integrity: boolean;
  conversational_leak: boolean;
  latency_ms: number;
  attempts: number;
  repairs: string[];
}

export interface TranslateResponse {
  type: "translate.res";
  id: string;
  v: string;
  ok: boolean;
  text?: string;
  guards?: TranslateGuards;
  error?: TranslateError;
  ts: number;
}

export type ParseResult =
  | { ok: true; value: TranslateRequest }
  | { ok: false; error: TranslateError };

const LANGUAGE_PATTERN = /^(?:auto|[a-z]{2,3}(?:-[A-Za-z0-9]{2,8})*)$/;
export const TOKEN_PATTERN = /\{\{[A-Z][A-Z0-9_]*_\d{1,3}\}\}/g;
const TOKEN_SINGLE = /^\{\{[A-Z][A-Z0-9_]*_\d{1,3}\}\}$/;

function invalid(message: string): ParseResult {
  return { ok: false, error: { code: "BAD_REQUEST", message, retryable: false } };
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function asString(value: unknown, maxLength: number): string | null {
  if (typeof value !== "string") return null;
  if (value.length === 0 || value.length > maxLength) return null;
  return value;
}

/** Ham JSON gövdesini doğrular ve tipli isteğe dönüştürür. */
export function parseTranslateRequest(input: unknown): ParseResult {
  if (!isRecord(input)) return invalid("Gövde bir JSON nesnesi olmalıdır.");
  if (input.type !== "translate.req") return invalid('type alanı "translate.req" olmalıdır.');

  const id = asString(input.id, 64);
  if (id === null) return invalid("id alanı 1-64 karakterlik bir dize olmalıdır.");

  const version = typeof input.v === "string" ? input.v : "";
  if (version.split(".")[0] !== PROTOCOL_VERSION.split(".")[0]) {
    return invalid(`Desteklenmeyen protokol sürümü: ${version || "(boş)"}. Beklenen: ${PROTOCOL_VERSION}`);
  }

  const sourceLang = asString(input.source_lang, 24);
  if (sourceLang === null || !LANGUAGE_PATTERN.test(sourceLang)) {
    return invalid("source_lang geçersiz (örn. \"auto\" veya \"tr\").");
  }

  const targetLang = asString(input.target_lang, 24);
  if (targetLang === null || !LANGUAGE_PATTERN.test(targetLang) || targetLang === "auto") {
    return invalid("target_lang geçerli bir dil kodu olmalıdır (\"auto\" olamaz).");
  }

  if (typeof input.mode !== "string" || !(MODES as readonly string[]).includes(input.mode)) {
    return invalid(`mode şunlardan biri olmalıdır: ${MODES.join(", ")}`);
  }

  const text = asString(input.text, MAX_TEXT_LENGTH);
  if (text === null) return invalid(`text 1-${MAX_TEXT_LENGTH} karakter olmalıdır.`);

  if (!Array.isArray(input.tokens)) return invalid("tokens bir dizi olmalıdır.");
  if (input.tokens.length > MAX_TOKENS) return invalid(`En fazla ${MAX_TOKENS} yer tutucu gönderilebilir.`);

  const tokens: string[] = [];
  for (const candidate of input.tokens) {
    if (typeof candidate !== "string" || !TOKEN_SINGLE.test(candidate)) {
      return invalid("tokens yalnızca {{TAG_N}} biçimindeki yer tutucuları içermelidir.");
    }
    if (!tokens.includes(candidate)) tokens.push(candidate);
  }

  let contextWindow: string | undefined;
  if (input.context_window !== undefined) {
    const parsed = asString(input.context_window, MAX_CONTEXT_LENGTH);
    if (parsed === null) return invalid(`context_window en fazla ${MAX_CONTEXT_LENGTH} karakter olmalıdır.`);
    contextWindow = parsed;
  }

  let contextMessages: string[] | undefined;
  if (input.context_messages !== undefined) {
    if (!Array.isArray(input.context_messages)) return invalid("context_messages bir dizi olmalıdır.");
    if (input.context_messages.length > MAX_CONTEXT_MESSAGES) {
      return invalid(`context_messages en fazla ${MAX_CONTEXT_MESSAGES} mesaj içerebilir.`);
    }
    const cleaned: string[] = [];
    for (const message of input.context_messages) {
      const parsed = asString(message, MAX_CONTEXT_MESSAGE_LENGTH);
      if (parsed === null) {
        return invalid(`context_messages öğeleri 1-${MAX_CONTEXT_MESSAGE_LENGTH} karakter olmalıdır.`);
      }
      cleaned.push(parsed);
    }
    contextMessages = cleaned;
  }

  let glossary: Record<string, string> | undefined;
  if (input.glossary !== undefined) {
    if (!isRecord(input.glossary)) return invalid("glossary bir nesne olmalıdır.");
    const entries = Object.entries(input.glossary);
    if (entries.length > MAX_GLOSSARY_ENTRIES) {
      return invalid(`glossary en fazla ${MAX_GLOSSARY_ENTRIES} girdi içerebilir.`);
    }
    const cleaned: Record<string, string> = {};
    for (const [key, value] of entries) {
      if (typeof value !== "string" || key.length === 0 || key.length > 200 || value.length > 500) {
        return invalid("glossary anahtarları 1-200, değerleri en fazla 500 karakter olmalıdır.");
      }
      cleaned[key] = value;
    }
    glossary = cleaned;
  }

  let clientTs: number | undefined;
  if (input.client_ts !== undefined) {
    if (typeof input.client_ts !== "number" || !Number.isFinite(input.client_ts)) {
      return invalid("client_ts sayı olmalıdır.");
    }
    clientTs = input.client_ts;
  }

  const value: TranslateRequest = {
    type: "translate.req",
    id,
    v: PROTOCOL_VERSION,
    source_lang: sourceLang,
    target_lang: targetLang,
    mode: input.mode as Mode,
    text,
    tokens,
  };
  if (contextWindow !== undefined) value.context_window = contextWindow;
  if (contextMessages !== undefined) value.context_messages = contextMessages;
  if (glossary !== undefined) value.glossary = glossary;
  if (clientTs !== undefined) value.client_ts = clientTs;

  return { ok: true, value };
}

/** Maskelenmiş metindeki yer tutucuları (tekrarsız, sıralı) döner. */
export function tokensInText(text: string): string[] {
  return [...new Set(text.match(TOKEN_PATTERN) ?? [])].sort();
}

export function successResponse(
  request: TranslateRequest,
  text: string,
  guards: TranslateGuards
): TranslateResponse {
  return {
    type: "translate.res",
    id: request.id,
    v: PROTOCOL_VERSION,
    ok: true,
    text,
    guards,
    ts: Date.now(),
  };
}

export function errorResponse(
  request: Pick<TranslateRequest, "id"> | null,
  code: ErrorCode,
  message: string,
  retryable: boolean,
  guards?: TranslateGuards
): TranslateResponse {
  const response: TranslateResponse = {
    type: "translate.res",
    id: request?.id ?? crypto.randomUUID(),
    v: PROTOCOL_VERSION,
    ok: false,
    error: { code, message, retryable },
    ts: Date.now(),
  };
  if (guards !== undefined) response.guards = guards;
  return response;
}
