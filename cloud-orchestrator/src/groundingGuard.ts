/**
 * Grounding guard'ları.
 *
 * İki bağımsız kontrol:
 *  1. `tokenIntegrityCheck` — maskelenmiş metindeki `{{TAG_N}}` yer tutucularının çeviride
 *     birebir, aynı sayıda ve bozulmadan bulunduğunu doğrular. Eksik, fazla, çoğaltılmış
 *     veya biçimi bozulmuş (`{ {IBAN_1} }`, `{{iban_1}}`, `{{IBAN}}`) her durum reddedilir.
 *  2. `conversationalLeakCheck` — modelin çeviri yerine sohbet etmeye, soruyu yanıtlamaya
 *     veya ek cümle/teklif üretmeye başlamasını yakalar.
 *
 * Guard'lar "en iyi çaba" değildir: `runGroundingGuards` kabul kararı verir ve çağıran katman
 * (index.ts) retry hakkı bir kez olmak üzere yalnızca bu karara uyar.
 */

import { tokensInText } from "./protocol.js";

const CANONICAL_TOKEN = /\{\{[A-Z][A-Z0-9_]*_\d{1,3}\}\}/g;
const CANONICAL_TOKEN_SINGLE = /^\{\{[A-Z][A-Z0-9_]*_\d{1,3}\}\}$/;
const ANY_BRACE_TOKEN = /\{\{[^{}\n]{1,64}\}\}/g;

export interface TokenIntegrityResult {
  ok: boolean;
  expected: string[];
  actual: string[];
  missing: string[];
  unexpected: string[];
  duplicated: string[];
  malformed: string[];
}

export type LeakCode =
  | "EMPTY_OUTPUT"
  | "ASSISTANT_PREAMBLE"
  | "FOLLOW_UP_OFFER"
  | "ADDED_QUESTION"
  | "ANSWERED_QUESTION"
  | "EXTRA_SENTENCES";

export interface LeakIssue {
  code: LeakCode;
  evidence: string;
}

export interface LeakResult {
  ok: boolean;
  issues: LeakIssue[];
}

export interface SanitizedCandidate {
  text: string;
  repairs: string[];
}

export interface GuardReport {
  accepted: boolean;
  candidate: string;
  tokenIntegrity: TokenIntegrityResult;
  leak: LeakResult;
  repairs: string[];
  failureCode: "TOKEN_INTEGRITY" | "CONVERSATIONAL_LEAK" | null;
  issues: string[];
}

/** Retry sırasında modele eklenen sıkılaştırma talimatı. */
export const RETRY_INSTRUCTION = [
  "Your previous answer violated the grounding contract.",
  "Return ONLY the translation of the user text, with no explanations, no added sentences and no questions.",
  "Every placeholder token such as {{IBAN_1}} must appear exactly once, byte-for-byte identical, in the same syntactic position.",
  "Never answer the content of the text, never continue the conversation and never address the reader.",
].join(" ");

function normalize(value: string): string {
  return value.replace(/\s+/g, " ").trim();
}

function countTokens(text: string): Map<string, number> {
  const counts = new Map<string, number>();
  for (const token of text.match(CANONICAL_TOKEN) ?? []) {
    counts.set(token, (counts.get(token) ?? 0) + 1);
  }
  return counts;
}

/** `{{...}}` görünümlü ama kanonik biçime uymayan parçaları döner. */
export function findMalformedTokens(text: string): string[] {
  const malformed: string[] = [];
  for (const candidate of text.match(ANY_BRACE_TOKEN) ?? []) {
    if (!CANONICAL_TOKEN_SINGLE.test(candidate)) malformed.push(candidate);
  }
  return malformed;
}

export function tokenIntegrityCheck(sourceMasked: string, translated: string): TokenIntegrityResult {
  const expected = tokensInText(sourceMasked);
  const actual = tokensInText(translated);
  const expectedCounts = countTokens(sourceMasked);
  const actualCounts = countTokens(translated);

  const missing: string[] = [];
  const duplicated: string[] = [];
  const unexpected: string[] = [];

  for (const [token, expectedCount] of expectedCounts) {
    const actualCount = actualCounts.get(token) ?? 0;
    if (actualCount === 0) missing.push(token);
    else if (actualCount > expectedCount) duplicated.push(token);
  }
  for (const [token, actualCount] of actualCounts) {
    if (actualCount > 0 && !expectedCounts.has(token)) unexpected.push(token);
  }

  const malformed = findMalformedTokens(translated);
  const ok =
    missing.length === 0 &&
    unexpected.length === 0 &&
    duplicated.length === 0 &&
    malformed.length === 0 &&
    expected.length === actual.length;

  return { ok, expected, actual, missing, unexpected, duplicated, malformed };
}

const PREAMBLES = [
  "sure",
  "of course",
  "certainly",
  "absolutely",
  "here is",
  "here's",
  "here you go",
  "as an ai",
  "i'm sorry",
  "i am sorry",
  "elbette",
  "tabii ki",
  "memnuniyetle",
  "işte",
  "claro",
  "por supuesto",
  "aquí tienes",
  "aquí está",
];

const FOLLOW_UP_OFFERS: Array<{ pattern: RegExp; sourceHints: string[] }> = [
  { pattern: /\blet me know\b/i, sourceHints: ["let me know", "haber ver", "avísame", "bildir"] },
  { pattern: /\bwould you like\b/i, sourceHints: ["would you like", "ister misin", "quieres", "deseas"] },
  { pattern: /\bdo you want me to\b/i, sourceHints: ["do you want me to", "istiyor musun", "quieres que"] },
  { pattern: /\bshall i\b/i, sourceHints: ["shall i", "edeyim mi", "hago"] },
  { pattern: /\bhope (?:this|that) helps\b/i, sourceHints: ["hope this helps", "umarım yardımcı", "espero que ayude"] },
  { pattern: /\bfeel free to\b/i, sourceHints: ["feel free to", "çekinme", "puedes"] },
  { pattern: /\bif you (?:need|want)\b/i, sourceHints: ["if you need", "if you want", "ihtiyacın olursa", "si necesitas"] },
];

const TERMINATORS = /[.!?…。！？]+|\n+/;

function sentenceCount(text: string): number {
  return Math.max(
    1,
    text
      .split(TERMINATORS)
      .map((part) => part.trim())
      .filter((part) => part.length > 0).length
  );
}

function evidenceOf(text: string, pattern: RegExp): string {
  const match = text.match(pattern);
  const snippet = (match?.[0] ?? "").trim();
  return snippet.length > 80 ? `${snippet.slice(0, 80)}…` : snippet;
}

/**
 * Modelin çıktısını güvenli biçime getirir. Yalnızca biçimsel temizlik yapar;
 * içerik eklemez, çıkarmaz (yer tutucu dışında hiçbir şeyi silmez).
 */
export function sanitizeCandidate(raw: string): SanitizedCandidate {
  const repairs: string[] = [];
  let text = raw.replace(/\r\n?/g, "\n").trim();

  const fenced = text.match(/^```[a-zA-Z0-9_-]*\n([\s\S]*?)\n```$/);
  if (fenced && typeof fenced[1] === "string") {
    text = fenced[1].trim();
    repairs.push("strip_code_fence");
  }

  const labelled = text.match(/^(?:translation|translated text|çeviri|çevirisi|traducción|tradução)\s*[:：]\s*/i);
  if (labelled) {
    text = text.slice(labelled[0].length).trim();
    repairs.push("strip_label");
  }

  return { text, repairs };
}

const PREAMBLE_STRIP = /^[\s"'“”«»(\[]+/;

function openingFragment(value: string): string {
  return normalize(value.toLowerCase()).replace(PREAMBLE_STRIP, "").slice(0, 64);
}

function preambleLeak(source: string, translated: string): string | null {
  const opening = openingFragment(translated);
  if (opening.length === 0) return null;
  const sourceLower = normalize(source.toLowerCase());

  for (const preamble of PREAMBLES) {
    const matches =
      opening === preamble ||
      opening.startsWith(`${preamble} `) ||
      opening.startsWith(`${preamble},`) ||
      opening.startsWith(`${preamble}:`) ||
      opening.startsWith(`${preamble}—`) ||
      opening.startsWith(`${preamble} -`);
    if (!matches) continue;
    if (sourceLower.includes(preamble)) continue;
    return preamble;
  }
  return null;
}

function followUpLeak(source: string, translated: string): string | null {
  const sourceLower = normalize(source.toLowerCase());
  for (const offer of FOLLOW_UP_OFFERS) {
    const match = translated.match(offer.pattern);
    if (!match) continue;
    const sourceHasCounterpart = offer.sourceHints.some((hint) => sourceLower.includes(hint));
    if (!sourceHasCounterpart) return (match[0] ?? "").trim();
  }
  return null;
}

export function conversationalLeakCheck(sourceMasked: string, translated: string): LeakResult {
  const issues: LeakIssue[] = [];
  const source = normalize(sourceMasked);
  const output = normalize(translated);

  if (output.length === 0) {
    return { ok: false, issues: [{ code: "EMPTY_OUTPUT", evidence: "" }] };
  }

  const preamble = preambleLeak(source, output);
  if (preamble !== null) {
    issues.push({ code: "ASSISTANT_PREAMBLE", evidence: preamble });
  }

  const followUp = followUpLeak(source, output);
  if (followUp !== null) {
    issues.push({ code: "FOLLOW_UP_OFFER", evidence: followUp });
  }

  const sourceHasQuestion = source.includes("?") || source.includes("？");
  const outputHasQuestion = output.includes("?") || output.includes("？");
  if (!sourceHasQuestion && outputHasQuestion) {
    issues.push({ code: "ADDED_QUESTION", evidence: evidenceOf(output, /\?|？/) });
  }

  const sourceSentences = sentenceCount(source);
  const outputSentences = sentenceCount(output);

  if (sourceHasQuestion && output.length > source.length * 2.2 + 20 && outputSentences > sourceSentences) {
    issues.push({ code: "ANSWERED_QUESTION", evidence: `${sourceSentences} → ${outputSentences} cümle` });
  }

  if (outputSentences > sourceSentences + 1 && outputSentences >= 3) {
    issues.push({ code: "EXTRA_SENTENCES", evidence: `${sourceSentences} → ${outputSentences} cümle` });
  }

  return { ok: issues.length === 0, issues };
}

/** Guard'ları çalıştırır ve tek bir kabul/ret kararı üretir. */
export function runGroundingGuards(sourceMasked: string, rawCandidate: string): GuardReport {
  const sanitized = sanitizeCandidate(rawCandidate);
  const tokenIntegrity = tokenIntegrityCheck(sourceMasked, sanitized.text);
  const leak = conversationalLeakCheck(sourceMasked, sanitized.text);

  const issues: string[] = [];
  if (!tokenIntegrity.ok) {
    if (tokenIntegrity.missing.length > 0) {
      issues.push(`Eksik yer tutucu: ${tokenIntegrity.missing.join(", ")}`);
    }
    if (tokenIntegrity.unexpected.length > 0) {
      issues.push(`Beklenmeyen yer tutucu: ${tokenIntegrity.unexpected.join(", ")}`);
    }
    if (tokenIntegrity.duplicated.length > 0) {
      issues.push(`Çoğaltılmış yer tutucu: ${tokenIntegrity.duplicated.join(", ")}`);
    }
    if (tokenIntegrity.malformed.length > 0) {
      issues.push(`Bozuk yer tutucu: ${tokenIntegrity.malformed.join(", ")}`);
    }
  }
  for (const issue of leak.issues) {
    issues.push(`${issue.code}: ${issue.evidence}`.trim());
  }

  return {
    accepted: tokenIntegrity.ok && leak.ok,
    candidate: sanitized.text,
    tokenIntegrity,
    leak,
    repairs: sanitized.repairs,
    failureCode: !tokenIntegrity.ok
      ? "TOKEN_INTEGRITY"
      : !leak.ok
        ? "CONVERSATIONAL_LEAK"
        : null,
    issues,
  };
}
