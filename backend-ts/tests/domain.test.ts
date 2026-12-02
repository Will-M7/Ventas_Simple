import test from 'node:test';
import assert from 'node:assert/strict';
import pg from 'pg';
import { createHash, randomUUID } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import sharp from 'sharp';
import {
  add,
  multiply,
  weightedAverage,
  balanced,
  debit,
  credit,
  cashComponent,
} from '../src/domain/money.js';
import { fingerprint } from '../src/services/ledger.js';
import { validateCreateEconomist } from '../src/domain/governance.js';
import { purchaseSchema, groupItems } from '../src/routes/operations.js';
import { safeJson } from '../src/utils/json.js';
import { normalizeImage } from '../src/services/images.js';
import { secureEqual, phone, orderCode } from '../src/services/web-orders.js';
import { RateLimiter } from '../src/middleware/public.js';
import { dates, page } from '../src/utils/validation.js';
import '../src/db/index.js';

test('exact integer cents and checked BigInt intermediates', () => {
  assert.equal(add(100, 20), 120);
  assert.equal(multiply(1550, 3), 4650);
  assert.equal(weightedAverage(2, 101, 2, 102), 102);
  assert.equal(weightedAverage(0, 0, 3, 199), 199);
  assert.equal(
    weightedAverage(2147483646, Number.MAX_SAFE_INTEGER, 1, Number.MAX_SAFE_INTEGER),
    Number.MAX_SAFE_INTEGER,
  );
  assert.throws(() => add(Number.MAX_SAFE_INTEGER, 1));
  assert.throws(() => multiply(Number.MAX_SAFE_INTEGER, 2));
  assert.throws(() => weightedAverage(2147483647, 10, 1, 10));
});
test('int8 and nested jsonb parsers reject unsafe values instead of rounding', () => {
  const int8 = pg.types.getTypeParser(20);
  assert.equal(int8('9007199254740991'), Number.MAX_SAFE_INTEGER);
  assert.throws(() => int8('9007199254740992'));
  assert.throws(() => pg.types.getTypeParser(3802)('{"total_cents":9007199254740993}'));
  assert.throws(() => safeJson('{"total_cents":1.00000000000000001}'));
  assert.throws(() => safeJson('{"total_cents":1e0}'));
  assert.deepEqual(safeJson('{"total_cents":100}'), { total_cents: 100 });
});
test('strict safe monetary JSON validation', () => {
  const id = randomUUID(),
    body = { operation_id: id, items: [{ product_id: id, quantity: 1, unit_cost_cents: 10 }] };
  assert.equal(purchaseSchema.parse(body).notes, null);
  for (const value of [1.1, -1, Number.MAX_SAFE_INTEGER + 1])
    assert.equal(
      purchaseSchema.safeParse({ ...body, items: [{ ...body.items[0], unit_cost_cents: value }] }).success,
      false,
    );
  assert.equal(purchaseSchema.safeParse({ ...body, price: 1 }).success, false);
  assert.equal(
    purchaseSchema.safeParse({ ...body, items: [{ ...body.items[0], extra: true }] }).success,
    false,
  );
});
test('canonical operation hash uses the same ordered serde tuple and normalized items', () => {
  const actor = '11111111-1111-4111-8111-111111111111',
    store = '22222222-2222-4222-8222-222222222222',
    id = '33333333-3333-4333-8333-333333333333';
  const a = purchaseSchema.parse({
    notes: null,
    items: [
      { quantity: 1, unit_cost_cents: 11, product_id: id },
      { quantity: 2, product_id: id, unit_cost_cents: 11 },
    ],
    operation_id: id,
  });
  a.items = groupItems(a.items);
  const b = purchaseSchema.parse({
    operation_id: id,
    items: [{ product_id: id, quantity: 3, unit_cost_cents: 11 }],
  });
  b.items = groupItems(b.items);
  const bytes = `["${actor}","${store}","inventory.purchase",{"operation_id":"${id}","items":[{"product_id":"${id}","quantity":3,"unit_cost_cents":11}],"notes":null}]`;
  assert.equal(
    fingerprint(actor, store, 'inventory.purchase', a),
    createHash('sha256').update(bytes).digest('hex'),
  );
  assert.equal(
    fingerprint(actor, store, 'inventory.purchase', a),
    fingerprint(actor, store, 'inventory.purchase', b),
  );
  assert.throws(() =>
    groupItems([
      { product_id: id, quantity: 1, unit_cost_cents: 1 },
      { product_id: id, quantity: 2, unit_cost_cents: 2 },
    ]),
  );
});
test('governance permits first economist only for super, subsequent only for economists', () => {
  validateCreateEconomist('SUPER_ADMIN', 0);
  validateCreateEconomist('ECONOMISTA', 0);
  validateCreateEconomist('ECONOMISTA', 4);
  assert.throws(() => validateCreateEconomist('SUPER_ADMIN', 1));
  assert.throws(() => validateCreateEconomist('NONE', 0));
});
test('double entry rejects zero, double-sided, imbalance and overflow', () => {
  assert.equal(balanced([debit('101', 'Caja', 100), credit('104', 'Banco', 100)]), 100);
  assert.throws(() => balanced([debit('101', 'Caja', 0), credit('104', 'Banco', 0)]));
  assert.throws(() => balanced([debit('101', 'Caja', 100), credit('104', 'Banco', 99)]));
  assert.throws(() =>
    balanced([
      { account_code: '1', account_name: 'a', debit_cents: 1, credit_cents: 1 },
      credit('2', 'b', 1),
    ]),
  );
});
test('cash split validates every payment method without rounding', () => {
  assert.equal(cashComponent('EFECTIVO', 100, null), 100);
  assert.equal(cashComponent('TARJETA', 100, null), 0);
  assert.equal(cashComponent('MIXTO', 100, 40), 40);
  assert.throws(() => cashComponent('MIXTO', 100, null));
  assert.throws(() => cashComponent('MIXTO', 100, 101));
  assert.throws(() => cashComponent('EFECTIVO', 100, 90));
  assert.throws(() => cashComponent('YAPE_PLIN', 100, 1));
});
test('phone normalization, fixed-size secret comparison and unpredictable order codes', () => {
  assert.equal(phone('(+51) 999-123.456'), '51999123456');
  assert.throws(() => phone('abc999123456'));
  assert.throws(() => phone('123'));
  assert.equal(secureEqual('abc', 'abc'), true);
  assert.equal(secureEqual('abc', 'abcd'), false);
  const codes = new Set(Array.from({ length: 100 }, orderCode));
  assert.equal(codes.size, 100);
  for (const code of codes) assert.match(code, /^WEB-[0-9A-HJKMNP-TV-Z]{26}$/);
});
test('rate limit is bounded per real IP, merges IPv4-mapped addresses and expires', () => {
  const limit = new RateLimiter(2, 2);
  assert.ok(limit.allow('::ffff:127.0.0.1', 0));
  assert.ok(limit.allow('127.0.0.1', 1));
  assert.equal(limit.allow('127.0.0.1', 2), false);
  assert.ok(limit.allow('127.0.0.2', 0));
  assert.equal(limit.allow('127.0.0.3', 0), false);
  assert.ok(limit.allow('127.0.0.3', 60001));
});
test('inclusive Lima dates and bounded pagination', () => {
  assert.deepEqual(dates({ limit: 50, offset: 0, from: '2026-12-02', to: '2026-12-02' }), [
    '2026-12-02T05:00:00.000Z',
    '2026-12-03T05:00:00.000Z',
  ]);
  assert.throws(() => dates({ limit: 50, offset: 0, from: '2026-02-30' }));
  assert.throws(() => dates({ limit: 50, offset: 0, from: '2026-12-02', to: '2026-12-01' }));
  assert.throws(() => page({ limit: '201' }));
});
test('images require real signatures, reject animations, and strip all metadata', async () => {
  const jpeg = await sharp({ create: { width: 4, height: 5, channels: 3, background: '#f00' } })
    .jpeg()
    .withMetadata({ orientation: 6 })
    .toBuffer();
  const clean = await normalizeImage(jpeg, 'image/jpeg'),
    metadata = await sharp(clean).metadata();
  assert.equal(metadata.format, 'png');
  assert.equal(metadata.width, 5);
  assert.equal(metadata.height, 4);
  assert.equal(metadata.exif, undefined);
  assert.equal(metadata.icc, undefined);
  await assert.rejects(normalizeImage(jpeg, 'image/png'));
  await assert.rejects(normalizeImage(Buffer.from('<svg/>'), 'image/png'));
  const animated = Buffer.from('524946461600000057454250565038580a00000002000000000000000000', 'hex');
  await assert.rejects(normalizeImage(animated, 'image/webp'));
});
test('production migrations retain their verified SHA-256 checksums', async () => {
  const baseline = JSON.parse(
    await readFile(new URL('./migration-checksums.json', import.meta.url), 'utf8'),
  ) as Record<string, string>;
  assert.equal(Object.keys(baseline).length, 3);
  for (const [path, digest] of Object.entries(baseline))
    assert.equal(
      createHash('sha256')
        .update(await readFile(new URL('../' + path, import.meta.url)))
        .digest('hex'),
      digest,
      path,
    );
});
