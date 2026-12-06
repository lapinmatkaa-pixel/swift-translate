import test from "node:test";
import assert from "node:assert/strict";

import {
  conversationalLeakCheck,
  findMalformedTokens,
  runGroundingGuards,
  tokenIntegrityCheck,
} from "../dist/groundingGuard.js";

test("yer tutucular korunursa bütünlük geçer", () => {
  const source = "Kartım {{CARD_1}}, doğrulama kodu {{OTP_1}}.";
  const translated = "My card is {{CARD_1}}, verification code {{OTP_1}}.";
  const result = tokenIntegrityCheck(source, translated);
  assert.equal(result.ok, true);
  assert.deepEqual(result.missing, []);
});

test("eksik yer tutucu reddedilir", () => {
  const result = tokenIntegrityCheck("IBAN: {{IBAN_1}}", "IBAN: TR12 3456");
  assert.equal(result.ok, false);
  assert.deepEqual(result.missing, ["{{IBAN_1}}"]);
});

test("çoğaltılmış yer tutucu reddedilir", () => {
  const result = tokenIntegrityCheck("{{URL_1}}", "{{URL_1}} ve {{URL_1}}");
  assert.equal(result.ok, false);
  assert.deepEqual(result.duplicated, ["{{URL_1}}"]);
});

test("uydurma yer tutucu reddedilir", () => {
  const result = tokenIntegrityCheck("merhaba", "hello {{OTP_1}}");
  assert.equal(result.ok, false);
  assert.deepEqual(result.unexpected, ["{{OTP_1}}"]);
});

test("bozuk yer tutucu biçimi reddedilir", () => {
  const result = tokenIntegrityCheck("{{IBAN_1}}", "{{iban_1}}");
  assert.equal(result.ok, false);
  assert.deepEqual(findMalformedTokens("{{iban_1}}"), ["{{iban_1}}"]);
});

test("temiz çeviri sızıntı üretmez", () => {
  const source = "Yarın saat 10'da görüşelim.";
  const translated = "Let's meet tomorrow at 10.";
  const result = conversationalLeakCheck(source, translated);
  assert.equal(result.ok, true);
  assert.deepEqual(result.issues, []);
});

test("asistan girişi sızıntı olarak yakalanır", () => {
  const result = conversationalLeakCheck("Merhaba", "Elbette, merhaba!");
  assert.equal(result.ok, false);
  assert.equal(result.issues[0]?.code, "ASSISTANT_PREAMBLE");
});

test("ek soru cümlesi yakalanır", () => {
  const result = conversationalLeakCheck("Toplantı yarın.", "The meeting is tomorrow. Would you like me to remind you?");
  assert.equal(result.ok, false);
  const codes = result.issues.map((issue) => issue.code);
  assert.ok(codes.includes("ADDED_QUESTION") || codes.includes("FOLLOW_UP_OFFER"));
});

test("soruya cevap verme yakalanır", () => {
  const source = "Saat kaçta başlıyor?";
  const translated =
    "What time does it start? It starts at 09:00, and I can send you a calendar invite if you want.";
  const result = conversationalLeakCheck(source, translated);
  assert.equal(result.ok, false);
});

test("runGroundingGuards kod feneri ve etiketi temizler", () => {
  const source = "Kod: {{OTP_1}}";
  const report = runGroundingGuards(source, "```\nTranslation: Code: {{OTP_1}}\n```");
  assert.equal(report.accepted, true);
  assert.equal(report.candidate, "Code: {{OTP_1}}");
  assert.deepEqual(report.repairs, ["strip_code_fence", "strip_label"]);
});

test("runGroundingGuards başarısızlık kodunu doğru seçer", () => {
  const report = runGroundingGuards("{{OTP_1}}", "Elbette, kod burada.");
  assert.equal(report.accepted, false);
  assert.equal(report.failureCode, "TOKEN_INTEGRITY");
});
