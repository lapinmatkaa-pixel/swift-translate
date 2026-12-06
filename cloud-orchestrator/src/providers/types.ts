/**
 * Sağlayıcı katmanı sözleşmesi.
 *
 * Orkestratör (index.ts) yalnızca bu arayüze bağlıdır; hangi modelin kullanıldığını
 * bilmez. Bu sayede OpenAI uyumlu sağlayıcılar (Groq, OpenRouter, Gemini OpenAI uç
 * noktası, OpenAI) ve yerel echo modu aynı guard akışından geçer.
 */

import type { Mode } from "../protocol.js";

export interface ProviderEnv {
  /** OpenAI uyumlu base URL (ör. https://api.groq.com/openai/v1). */
  TRANSLATION_ENDPOINT?: string;
  TRANSLATION_API_KEY?: string;
  TRANSLATION_MODEL?: string;
  /** "1" ise model çağrılmaz; istek metni aynen döner (yerel geliştirme). */
  DEV_ECHO?: string;
  UPSTREAM_TIMEOUT_MS?: string;
}

/** Maskelenmiş çeviri isteği; düz metin içermez. */
export interface ProviderRequest {
  text: string;
  tokens: string[];
  sourceLang: string;
  targetLang: string;
  mode: Mode;
  /** Son 3 mesaja kadar bağlam (protokoldeki `context_messages`). */
  contextMessages?: string[];
  /** Tek parça bağlam; `contextMessages` yoksa kullanılır. */
  contextWindow?: string;
  glossary?: Record<string, string>;
  /** Sadece retry denemesinde doldurulur. */
  retryInstruction?: string;
  /** Önceki reddin nedenleri (modele düzeltme sinyali). */
  rejectedIssues?: string[];
}

export interface TranslationProvider {
  readonly name: string;
  translate(request: ProviderRequest): Promise<string>;
}

/** Sağlayıcı katmanı hatası; orkestratör bunu `UPSTREAM_ERROR` olarak eşler. */
export class ProviderError extends Error {
  constructor(
    message: string,
    readonly retryable: boolean
  ) {
    super(message);
    this.name = "ProviderError";
  }
}
