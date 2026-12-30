import { test } from "node:test";
import assert from "node:assert/strict";
import { oneLine } from "../src/ui/one-line.ts";

test("every run of blanks is one space, whatever draws nothing in it", () => {
  for (const blank of [" ", "\t", "\u00a0", "\u2003", "\u3000", " \u200d", " \u200c", " \ufe0f", " \u034f", "\u2800", "\u3164", "\uffa0", "\u115f\u1160"])
    assert.equal(oneLine(`chat${blank.repeat(80)}reaches: nothing`), "chat reaches: nothing", JSON.stringify(blank));
});

test("what a person may well write is kept as they wrote it", () => {
  for (const text of ["Rendez-vous à 9 h 🚀", "👩‍💻 and ❤️ too", "می‌خواهم", "한국어 회의", "⠓⠊"]) assert.equal(oneLine(text), text);
});
