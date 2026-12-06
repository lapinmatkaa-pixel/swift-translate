/**
 * Sağlayıcı fabrikası.
 *
 * Öncelik:
 *  1. `DEV_ECHO=1` → EchoProvider (bilinçli yerel geliştirme; model çağrılmaz).
 *  2. `TRANSLATION_ENDPOINT` + `TRANSLATION_API_KEY` tanımlı → OpenAI uyumlu gerçek model.
 *  3. Aksi halde → EchoProvider (istek metni aynen döner; guard'lar yine çalışır).
 *
 * Böylece anahtar yokken orkestratör ayakta kalır ve uçtan uca akış test edilebilir;
 * üretimde iki değişkenin de tanımlı olması gerekir.
 */

import {
  DEFAULT_MODEL,
  OpenAICompatibleProvider,
} from "./openaiCompatible.js";
import { type ProviderEnv, type ProviderRequest, type TranslationProvider } from "./types.js";

/** Model çağrısı yapmayan, metni aynen döndüren sağlayıcı. */
export class EchoProvider implements TranslationProvider {
  readonly name = "dev-echo";

  async translate(request: ProviderRequest): Promise<string> {
    return request.text;
  }
}

export function createProvider(env: ProviderEnv): TranslationProvider {
  if (env.DEV_ECHO === "1") return new EchoProvider();

  const endpoint = env.TRANSLATION_ENDPOINT?.trim();
  const apiKey = env.TRANSLATION_API_KEY?.trim();

  if (endpoint && apiKey) {
    const timeoutMs = Number.parseInt(env.UPSTREAM_TIMEOUT_MS ?? "", 10);
    return new OpenAICompatibleProvider({
      endpoint,
      apiKey,
      model: env.TRANSLATION_MODEL?.trim() || DEFAULT_MODEL,
      timeoutMs: Number.isFinite(timeoutMs) ? timeoutMs : undefined,
    });
  }

  return new EchoProvider();
}

export { OpenAICompatibleProvider } from "./openaiCompatible.js";
export {
  DEFAULT_MODEL,
  MAX_CONTEXT_MESSAGES,
  SYSTEM_PROMPT,
  buildReferenceContext,
  buildUserContent,
  extractProviderText,
  resolveChatCompletionsUrl,
} from "./openaiCompatible.js";
export { ProviderError } from "./types.js";
export type { ProviderEnv, ProviderRequest, TranslationProvider } from "./types.js";
