// Tests for the Safari page's pure logic (spec sections 2 and 4): the player's timing and the level
// stage. They load the code between "@testable-start" and "@testable-end" in assets/web/index.html,
// so they test exactly what ships. Run: node --test app/src/test/web/page-logic.test.js
const { test } = require('node:test');
const assert = require('node:assert');
const fs = require('node:fs');
const path = require('node:path');

const html = fs.readFileSync(path.join(__dirname, '../../main/assets/web/index.html'), 'utf8');
const code = html.slice(html.indexOf('// @testable-start'), html.indexOf('// @testable-end'));
const { makePlayerClock, makeVoiceLevel } = new Function(code + '; return { makePlayerClock, makeVoiceLevel };')();

const FRAME = 0.02;

test('steady arrivals play 20 ms apart after a 40 ms fill, with nothing late', () => {
  const p = makePlayerClock();
  const starts = [];
  for (let k = 0; k < 50; k++) starts.push(p.schedule(1 + k * FRAME).at);
  assert.ok(Math.abs(starts[0] - 1.04) < 1e-9, 'first frame after the 40 ms minimum');
  for (let k = 1; k < 50; k++) assert.ok(Math.abs(starts[k] - starts[k - 1] - FRAME) < 1e-9);
  assert.strictEqual(p.stats.late, 0);
  assert.strictEqual(p.stats.spurts, 1);
});

test('a burst raises the target for the next talkspurt, never past 180 ms', () => {
  const p = makePlayerClock();
  // 8 frames sent 20 ms apart arrive together at t = 1.16 s, after the first arrived at 1.0 s.
  p.schedule(1.0);
  for (let k = 1; k < 8; k++) p.schedule(1.16);
  // The talkspurt ends (a 2 s pause), the next one starts: its fill covers the 140 ms spread.
  const { at } = p.schedule(3.2);
  assert.ok(at - 3.2 >= 0.16 - 1e-9, 'target ' + (at - 3.2));
  assert.ok(at - 3.2 <= 0.18 + 1e-9);
});

test('a frame late inside a talkspurt plays at once, and the delay grows', () => {
  const p = makePlayerClock();
  p.schedule(1.0); // plays 1.04
  p.schedule(1.02); // 1.06
  const late = p.schedule(1.10); // should have played at 1.08: 20 ms late
  assert.strictEqual(p.stats.late, 1);
  assert.ok(late.at >= 1.10, 'not in the past');
  assert.strictEqual(p.stats.spurts, 1, 'still the same talkspurt');
});

test('a gap of more than 5 frames starts a new talkspurt at the current target', () => {
  const p = makePlayerClock();
  for (let k = 0; k < 5; k++) p.schedule(1 + k * FRAME);
  p.schedule(2.0);
  assert.strictEqual(p.stats.spurts, 2);
});

test('a burst past 180 ms drops only the overflow; what is queued keeps playing in order', () => {
  const p = makePlayerClock();
  const starts = [];
  let drops = 0;
  for (let k = 0; k < 15; k++) {
    const r = p.schedule(1.0);
    if (r.drop) drops++; else starts.push(r.at);
  }
  assert.ok(drops >= 1, 'some frames dropped');
  assert.strictEqual(p.stats.dropped, drops);
  for (let k = 1; k < starts.length; k++) assert.ok(Math.abs(starts[k] - starts[k - 1] - FRAME) < 1e-9, 'contiguous');
  assert.ok(starts[starts.length - 1] - 1.0 <= 0.18 + FRAME + 1e-9, 'never more than the max queued');
});

test('a long burst never stops what is already queued (road test: 1,560 cuts in 12 min)', () => {
  const p = makePlayerClock();
  for (let k = 0; k < 50; k++) p.schedule(1 + k * FRAME); // a steady talkspurt
  // 30 frames arrive together after a stall, then the stream is steady again.
  let lastAt = 0;
  for (let k = 0; k < 30; k++) { const r = p.schedule(2.5); if (!r.drop) lastAt = r.at; }
  for (let k = 1; k <= 20; k++) { const r = p.schedule(2.5 + k * FRAME); if (!r.drop) assert.ok(r.at >= lastAt, 'in order'); }
  assert.ok(p.stats.dropped < 30, 'only the overflow went');
});

function tone(rmsDb, n = 320) {
  const amp = 32768 * Math.pow(10, rmsDb / 20) * Math.SQRT2;
  return Int16Array.from({ length: n }, (_, i) => Math.round(amp * Math.sin(2 * Math.PI * 300 * i / 16000)));
}

test('the level stage brings a quiet voice up slowly, at most +20 dB', () => {
  const l = makeVoiceLevel();
  for (let k = 0; k < 50; k++) l.process(tone(-30), true);
  assert.ok(l.gainDb > 2.5 && l.gainDb < 3.5, 'about 3 dB in a second: ' + l.gainDb);
  for (let k = 0; k < 2000; k++) l.process(tone(-50), true);
  assert.ok(Math.abs(l.gainDb - 20) < 1e-6);
});

test('the level stage turns a loud voice down fast, and is frozen when not speaking', () => {
  const l = makeVoiceLevel();
  for (let k = 0; k < 10; k++) l.process(tone(-6), true);
  assert.ok(Math.abs(l.gainDb + 12) < 0.1, 'down 12 dB in 0.2 s: ' + l.gainDb);
  const before = l.gainDb;
  for (let k = 0; k < 100; k++) l.process(tone(-40), false);
  assert.strictEqual(l.gainDb, before);
});

test('the limiter keeps everything below full scale at the maximum boost', () => {
  const l = makeVoiceLevel();
  for (let k = 0; k < 2000; k++) l.process(tone(-50), true);
  const loud = Int16Array.from({ length: 320 }, (_, i) => (i % 2 ? -20000 : 20000));
  l.process(loud, false);
  assert.ok(loud.every((v) => Math.abs(v) <= 32767 && Math.abs(v) > 24000));
});
