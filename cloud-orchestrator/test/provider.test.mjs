import test from "node:test";
import assert from "node:assert/strict";

import {
  DEFAULT_MODEL,
  EchoProvider,
  MAX_CONTEXT_MESSAGES,
  OpenAICompatibleProvider,
  SYSTEM_PROMPT,
  buildReferenceContext,
  buildUserContent,
  createProvider,
  extractProviderText,
  resolveChatCompletionsUrl,
} from "../dist/providers/index.js";

test("base URL'e /chat/completions eklenir", () => {
  assert.equal(
    resolveChatCompletionsUrl("https://api.groq.com/openai/v1/"),
    "https://api.groq.com/openai/v1/chat/completions"
  );
  assert.equal(
    resolveChatCompletionsUrl("https://openrouter.ai/api/v1"),
    "https://openrouter.ai/api/v1/chat/completions"
  );
  assert.equal(
    resolveChatCompletionsUrl("https://generativelanguage.googleapis.com/v1beta/openai"),
    "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions"
  );
  assert.equal(
    resolveChatCompletionsUrl("https://api.openai.com/v1/chat/completions"),
    "https://api.openai.com/v1/chat/completions"
  );
});

test("baglam penceresi son 3 mesaji tutar", () => {
  const context = buildReferenceContext(["m1", "m2", "m3", "m4", "m5"]);
  assert.ok(context.includes("[1] m3"));
  assert.ok(context.includes("[3] m5"));
  assert.ok(!context.includes("m1"));
  assert.ok(!context.includes("m2"));
  assert.equal(context.split("\n").length, MAX_CONTEXT_MESSAGES);
});

test("baglam yoksa context_window tek parca olarak kirpilir", () => {
  const context = buildReferenceContext([], "x".repeat(5000));
  assert.equal(context.length, 4000);
});

test("kullanici icerigi katı kurallari ve TEXT blogunu tasir", () => {
  const content = buildUserContent({
    text: "Kodunuz {{OTP_1}}",
    tokens: ["{{OTP_1}}"],
    sourceLang: "tr",
    targetLang: "en",
    mode: "chat_outgoing",
    contextMessages: ["selam", "naber"],
    glossary: { "Swift Çeviri": "SwiftTranslate" },
    retryInstruction: "sayfa",
    rejectedIssues: ["Eksik yer tutucu: {{OTP_1}}"],
  });

  assert.ok(content.includes("TARGET_LANG: en"));
  assert.ok(content.includes("REFERENCE CONTEXT"));
  assert.ok(content.includes("[2] naber"));
  assert.ok(content.includes("GLOSSARY"));
  assert.ok(content.includes("CORRECTION REQUIRED"));
  assert.ok(content.includes("PREVIOUS REJECTION REASONS"));
  assert.ok(content.includes("<<<\nKodunuz {{OTP_1}}\n>>>"));
});

test("createProvider anahtar yoksa echo fallback kullanir", () => {
  assert.ok(createProvider({}) instanceof EchoProvider);
  assert.ok(createProvider({ TRANSLATION_ENDPOINT: "https://x.test/v1" }) instanceof EchoProvider);
  assert.ok(createProvider({ TRANSLATION_API_KEY: "k" }) instanceof EchoProvider);
});

test("createProvider iki degisken de varsa gercek adaptoru secer", () => {
  const provider = createProvider({
    TRANSLATION_ENDPOINT: "https://api.groq.com/openai/v1",
    TRANSLATION_API_KEY: "test-key",
    TRANSLATION_MODEL: "llama-3.3-70b-versatile",
  });
  assert.ok(provider instanceof OpenAICompatibleProvider);
  assert.equal(provider.name, "openai-compatible");
});

test("DEV_ECHO=1 gercek anahtarlari gecersiz kilar", () => {
  const provider = createProvider({
    TRANSLATION_ENDPOINT: "https://api.groq.com/openai/v1",
    TRANSLATION_API_KEY: "test-key",
    DEV_ECHO: "1",
  });
  assert.ok(provider instanceof EchoProvider);
});

test("echo saglayici metni aynen dondurur ve guard'lardan gecer", async () => {
  const provider = new EchoProvider();
  const text = "Kod {{OTP_1}}";
  assert.equal(
    await provider.translate({
      text,
      tokens: ["{{OTP_1}}"],
      sourceLang: "tr",
      targetLang: "en",
      mode: "chat_outgoing",
    }),
    text
  );
});

test("gercek adaptor temperature 0, sistem promptu ve son 3 mesaji gonderir", async () => {
  const originalFetch = globalThis.fetch;
  const calls = [];

  globalThis.fetch = async (url, init) => {
    calls.push({ url: String(url), init });
    return new Response(
      JSON.stringify({ choices: [{ message: { content: "Your code is {{OTP_1}}" } }] }),
      { status: 200, headers: { "Content-Type": "application/json" } }
    );
  };

  try {
    const provider = createProvider({
      TRANSLATION_ENDPOINT: "https://api.groq.com/openai/v1",
      TRANSLATION_API_KEY: "test-key",
      TRANSLATION_MODEL: "llama-3.3-70b-versatile",
    });

    const result = await provider.translate({
      text: "Kodunuz {{OTP_1}}",
      tokens: ["{{OTP_1}}"],
      sourceLang: "tr",
      targetLang: "en",
      mode: "chat_outgoing",
      contextMessages: ["m1", "m2", "m3", "m4"],
    });

    assert.equal(result, "Your code is {{OTP_1}}");
    assert.equal(calls.length, 1);

    const call = calls[0];
    assert.equal(call.url, "https://api.groq.com/openai/v1/chat/completions");
    assert.equal(call.init.headers.Authorization, "Bearer test-key");

    const body = JSON.parse(call.init.body);
    assert.equal(body.temperature, 0);
    assert.equal(body.stream, false);
    assert.equal(body.model, "llama-3.3-70b-versatile");
    assert.equal(body.messages[0].role, "system");
    assert.equal(body.messages[0].content, SYSTEM_PROMPT);

    const userContent = body.messages[1].content;
    assert.ok(userContent.includes("[3] m4"));
    assert.ok(!userContent.includes("m1"));
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test("saglayici 5xx hatasi tekrar denenebilir olarak isaretlenir", async () => {
  const originalFetch = globalThis.fetch;
  globalThis.fetch = async () => new Response("boom", { status: 503 });

  try {
    const provider = new OpenAICompatibleProvider({
      endpoint: "https://api.example.test/v1",
      apiKey: "k",
    });

    await assert.rejects(
      () =>
        provider.translate({
          text: "merhaba",
          tokens: [],
          sourceLang: "tr",
          targetLang: "en",
          mode: "chat_outgoing",
        }),
      (error) => {
        assert.equal(error.name, "ProviderError");
        assert.equal(error.retryable, true);
        return true;
      }
    );
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test("yanit bicimleri ayni sekilde cozulur", () => {
  assert.equal(extractProviderText({ text: "a" }), "a");
  assert.equal(extractProviderText({ output: "b" }), "b");
  assert.equal(extractProviderText({ choices: [{ message: { content: "c" } }] }), "c");
  assert.equal(extractProviderText({ content: [{ type: "text", text: "d" }] }), "d");
  assert.equal(extractProviderText({ unexpected: true }), null);
});

test("varsayilan model tanimli", () => {
  assert.equal(typeof DEFAULT_MODEL, "string");
  assert.ok(DEFAULT_MODEL.length > 0);
});
