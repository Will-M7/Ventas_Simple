import test from 'node:test';
import assert from 'node:assert/strict';
import { randomBytes, randomUUID } from 'node:crypto';
import { readdir } from 'node:fs/promises';
import { join } from 'node:path';
import sharp from 'sharp';
import { one, rows, scalar, transaction } from '../src/db/index.js';
import { fingerprint } from '../src/services/ledger.js';
import { MAX_UPLOAD_BYTES } from '../src/utils/uploads.js';
import { fixture, pdf, status } from './helpers/retail-fixture.js';

test('v2.4 product codes are independent and configured products accept and serve real multipart JPEGs', async (t) => {
  const f = await fixture(t);
  const product = await f.create('/products', {
    sku: 'SKU-A',
    internal_code: '  INT-ABC  ',
    barcode: '7751234567890',
    name: '  café molido  ',
    brand: 'Andina',
  });
  assert.equal(product.internal_code, 'INT-ABC');
  assert.equal(product.barcode, '7751234567890');
  assert.equal(product.name, 'CAFÉ MOLIDO');
  assert.equal(product.brand, 'Andina');
  const newProduct = status(
    await f.api(
      f.base + '/products/full',
      'POST',
      f.fullInput({ internal_code: 'ALM-555', barcode: '7751234567891' }),
      f.root,
    ),
    201,
  );
  assert.equal(newProduct.internal_code, 'ALM-555');
  for (const code of ['alm-555', '7751234567891']) {
    const catalog = status(await f.api(f.base + '/products?q=' + code, 'GET', undefined, f.root), 200);
    assert.deepEqual(
      catalog.items.map((item: { id: string }) => item.id),
      [newProduct.id],
    );
  }
  const updated = status(
    await f.api('/products/' + product.id, 'PATCH', { internal_code: 'OTH-42' }, f.root),
    200,
  );
  assert.equal(updated.internal_code, 'OTH-42');
  assert.equal(updated.barcode, product.barcode);
  const cleared = status(
    await f.api('/products/' + product.id, 'PATCH', { internal_code: null }, f.root),
    200,
  );
  assert.equal(cleared.internal_code, null);
  assert.equal(cleared.barcode, product.barcode);
  status(await f.api('/products/' + product.id, 'PATCH', { barcode: null }, f.root), 400);
  status(await f.api('/products', 'POST', { ...product, barcode: undefined }, f.root), 400);

  const imagePath = '/products/' + newProduct.id + '/image';
  const form = (bytes: Buffer, key = 'image', type = 'image/jpeg') => {
    const data = new FormData();
    data.append(key, new Blob([new Uint8Array(bytes)], { type }), 'foto.jpg');
    return data;
  };
  const jpeg = await sharp(randomBytes(1500 * 1500 * 3), { raw: { width: 1500, height: 1500, channels: 3 } })
    .jpeg()
    .toBuffer();
  assert.ok(jpeg.length < MAX_UPLOAD_BYTES);
  await assert.rejects(readdir(join(f.upload, 'products')), { code: 'ENOENT' });
  const saved = status(await f.api(imagePath, 'POST', form(jpeg), f.root), 200);
  assert.equal(saved.url, '/api/v2' + imagePath);
  const download = await fetch(f.rootUrl + saved.url, {
    headers: { Authorization: 'Bearer ' + f.root.token },
  });
  assert.equal(download.status, 200);
  assert.equal(download.headers.get('content-type'), 'image/png');
  const png = Buffer.from(await download.arrayBuffer());
  assert.ok(png.length <= MAX_UPLOAD_BYTES);
  assert.equal((await sharp(png).metadata()).format, 'png');
  const boundary = Buffer.concat([jpeg, Buffer.alloc(MAX_UPLOAD_BYTES - jpeg.length)]);
  status(await f.api(imagePath, 'POST', form(boundary, 'file'), f.root), 200);
  const oversized = await f.api(imagePath, 'POST', form(Buffer.concat([boundary, Buffer.from([0])])), f.root);
  assert.match(status(oversized, 413).error.message, /5242880/);
  assert.equal(
    status(await f.api(imagePath, 'POST', form(jpeg, 'image', 'image/png'), f.root), 400).error.code,
    'invalid_request',
  );
  const malformed = await fetch(f.rootUrl + '/api/v2' + imagePath, {
    method: 'POST',
    headers: {
      Authorization: 'Bearer ' + f.root.token,
      'X-Elevation-Token': f.root.elevation!,
      'Content-Type': 'multipart/form-data',
    },
    body: 'archivo',
  });
  assert.equal(malformed.status, 400);
  assert.equal(((await malformed.json()) as { error: { code: string } }).error.code, 'invalid_request');
  assert.equal((await readdir(join(f.upload, 'products'))).length, 1);
});

test('v2.4 POS validates customer types and returns complete seller-scoped list and detail, including zero legacy items', async (t) => {
  const f = await fixture(t);
  const seller = await f.collaborator(['pos']);
  const peer = await f.collaborator(['pos']);
  const product = status(
    await f.api(f.base + '/products/full', 'POST', f.fullInput({ initial_stock: 12 }), f.root),
    201,
  );
  const path = f.base + '/sales';
  const attempt = (fields: Record<string, unknown> = {}) => ({
    operation_id: randomUUID(),
    payment_method: 'TARJETA',
    items: [{ product_id: product.id, quantity: 1 }],
    ...fields,
  });
  const sell = (body: Record<string, unknown>, user = seller) => f.api(path, 'POST', body, user);
  const quickRequest = attempt();
  const quick = status(await sell(quickRequest), 201);
  assert.equal(quick.customer_type, 'RAPIDA');
  assert.equal(quick.customer_name, null);
  assert.equal(quick.customer_doc, null);
  assert.equal(quick.customer_address, null);
  assert.equal(
    await scalar(f.pool, 'SELECT operation_hash FROM sales WHERE id=$1', [quick.id]),
    fingerprint(seller.user.id, f.store.id, 'sales.create', {
      operation_id: quickRequest.operation_id,
      payment_method: 'TARJETA',
      cash_session_id: null,
      cash_amount_cents: null,
      items: quickRequest.items,
    }),
  );
  assert.deepEqual(status(await sell({ ...quickRequest, customer_type: 'RAPIDA' }), 200), quick);

  const person = status(
    await sell(
      attempt({
        customer_type: 'PERSONA',
        customer_name: '  Ana Pérez  ',
        customer_doc: '12345678',
      }),
    ),
    201,
  );
  assert.equal(person.customer_name, 'Ana Pérez');
  assert.equal(person.customer_doc, '12345678');
  assert.equal(person.customer_address, null);
  const companyRequest = attempt({
    customer_type: 'EMPRESA',
    customer_name: 'Comercial Lima SAC',
    customer_doc: '20123456789',
    customer_address: 'Jirón Lima 123',
  });
  const company = status(await sell(companyRequest), 201);
  assert.equal(company.customer_type, 'EMPRESA');
  assert.equal(company.customer_doc, '20123456789');
  assert.equal(company.customer_address, 'Jirón Lima 123');
  assert.deepEqual(status(await sell(companyRequest), 200), company);
  status(await sell({ ...companyRequest, customer_doc: '20123456780' }), 409);
  for (const customer of [
    { customer_type: 'PERSONA' },
    { customer_type: 'PERSONA', customer_name: ' ' },
    { customer_type: 'EMPRESA', customer_doc: '20123456789' },
    { customer_type: 'EMPRESA', customer_name: 'Comercial Lima SAC', customer_doc: '2012345678' },
    { customer_type: 'EMPRESA', customer_name: 'Comercial Lima SAC', customer_doc: '20A23456789' },
  ])
    status(await sell(attempt(customer)), 400);
  const peerSale = status(await sell(attempt(), peer), 201);
  assert.equal((await f.local(product.id)).stock, 8);

  // Fixture for a historical record without line items. Production inserts retain the totals constraint.
  const emptyId = randomUUID();
  await transaction(f.pool, async (tx) => {
    await tx.query('ALTER TABLE sales DISABLE TRIGGER check_sale_totals');
    await tx.query(
      `INSERT INTO sales(id,operation_id,operation_hash,store_id,user_id,channel,payment_method,
      receipt_series,receipt_number,total_cents,total_cost_cents) VALUES($1,$2,$3,$4,$5,'POS','TARJETA','LEGADO',1,0,0)`,
      [emptyId, randomUUID(), 'a'.repeat(64), f.store.id, seller.user.id],
    );
    await tx.query('ALTER TABLE sales ENABLE TRIGGER check_sale_totals');
  });
  const list = status(await f.api(path, 'GET', undefined, seller), 200);
  assert.equal(list.total, 4);
  assert.ok(
    list.items.every(
      (item: { total_cents: unknown; items: unknown; user_id: string }) =>
        typeof item.total_cents === 'number' && Array.isArray(item.items) && item.user_id === seller.user.id,
    ),
  );
  const empty = status(await f.api(path + '/' + emptyId, 'GET', undefined, seller), 200);
  assert.equal(empty.customer_name, null);
  assert.deepEqual(empty.items, []);
  assert.deepEqual(
    list.items.find((item: { id: string }) => item.id === emptyId),
    empty,
  );
  for (const sale of [quick, person, company]) {
    const detail = status(await f.api(path + '/' + sale.id, 'GET', undefined, seller), 200);
    assert.deepEqual(detail, sale);
    assert.equal(detail.items[0].product_id, product.id);
    assert.equal(detail.items[0].subtotal_cents, 251);
  }
  status(await f.api(path + '/' + peerSale.id, 'GET', undefined, seller), 404);
  status(await f.api(path + '/' + company.id, 'GET', undefined, peer), 404);
  const outsider = await f.collaborator(['pos'], [], f.other.id);
  status(await f.api('/stores/' + f.other.id + '/sales/' + company.id, 'GET', undefined, outsider), 404);
});

test('v2.4 expense cart supports JSON and multipart with optional receipt, atomic stock, and balanced cash and journal', async (t) => {
  const f = await fixture(t);
  const actor = await f.collaborator(['gastos'], ['caja.abrir_cerrar']);
  const cash = status(
    await f.api(f.base + '/cash-sessions/open', 'POST', { opening_amount_cents: 10000 }, actor),
    201,
  );
  const first = status(
    await f.api(
      f.base + '/products/full',
      'POST',
      f.fullInput({
        initial_stock: 10,
        purchase_price_cents: 100,
      }),
      f.root,
    ),
    201,
  );
  const second = await f.create('/products', { barcode: 'BAR-CART-02', name: 'Segundo' });
  await f.pool.query('UPDATE store_products SET is_active=FALSE WHERE store_id=$1 AND product_id=$2', [
    f.store.id,
    first.id,
  ]);
  const path = f.base + '/expenses';
  const cart = {
    operation_id: randomUUID(),
    expense_type: 'COMPRA_MERCADERIA',
    payment_source: 'ADMINISTRACION',
    items: [
      { product_id: first.id, quantity: 5, unit_cost_cents: 130 },
      { product_id: second.id, quantity: 2, unit_cost_cents: 200 },
      { product_id: second.id, quantity: 1, unit_cost_cents: 200 },
    ],
  };
  const posted = await Promise.all([f.api(path, 'POST', cart, actor), f.expense(cart, actor, null)]);
  assert.deepEqual(posted.map((result) => result.status).sort(), [200, 201]);
  const purchase = posted[0]!.body;
  assert.deepEqual(posted[1]!.body, purchase);
  assert.equal(purchase.total_cents, 1250);
  assert.equal(purchase.receipt_path, null);
  assert.equal(purchase.receipt_mime, null);
  assert.equal(purchase.receipt_url, null);
  assert.equal(purchase.movements.length, 2);
  assert.equal(
    purchase.items.find((item: { product_id: string }) => item.product_id === second.id).quantity,
    3,
  );
  assert.deepEqual(purchase.items_json, purchase.items);
  const stored = await one(f.pool, 'SELECT items_json,total_cents FROM store_expenses WHERE id=$1', [
    purchase.id,
  ]);
  assert.deepEqual(stored, { items_json: purchase.items, total_cents: 1250 });
  const stock1 = await f.local(first.id);
  const stock2 = await f.local(second.id);
  assert.deepEqual([stock1.stock, stock1.average_cost_cents, stock1.is_active], [15, 110, true]);
  assert.deepEqual([stock2.stock, stock2.average_cost_cents, stock2.is_active], [3, 200, true]);
  status(await f.expense(cart, actor, pdf), 409);
  status(await f.api(path, 'POST', { ...cart, operation_id: randomUUID(), items: [] }, actor), 400);
  status(await f.api(path, 'POST', { ...cart, operation_id: randomUUID(), total_cents: '1250' }, actor), 400);
  status(
    await f.api(
      path,
      'POST',
      {
        ...cart,
        operation_id: randomUUID(),
        items: [...cart.items, { product_id: randomUUID(), quantity: 1, unit_cost_cents: 100 }],
      },
      actor,
    ),
    404,
  );
  assert.deepEqual(await f.local(first.id), stock1);
  assert.deepEqual(await f.local(second.id), stock2);

  const withReceipt = status(
    await f.expense({ ...cart, operation_id: randomUUID(), items: cart.items.slice(0, 2) }, actor),
    201,
  );
  assert.equal(withReceipt.total_cents, 1050);
  assert.equal(withReceipt.receipt_mime, 'application/pdf');
  const operating = {
    expense_type: 'GASTO_OPERATIVO',
    description: 'Comprobante de movilidad',
    total_cents: 250,
  };
  const fares = status(
    await f.api(
      path,
      'POST',
      {
        ...operating,
        operation_id: randomUUID(),
        category: 'Pasajes',
        payment_source: 'CAJA_CHICA',
      },
      actor,
    ),
    201,
  );
  const shipments = status(
    await f.expense(
      {
        ...operating,
        operation_id: randomUUID(),
        category: 'Envíos',
        payment_source: 'ADMINISTRACION',
      },
      actor,
    ),
    201,
  );
  const cleaning = status(
    await f.expense(
      {
        ...operating,
        operation_id: randomUUID(),
        category: 'Limpieza',
        payment_source: 'CAJA_CHICA',
      },
      actor,
      null,
    ),
    201,
  );
  assert.equal(fares.category, 'PASAJES');
  assert.equal(shipments.category, 'ENVIOS');
  assert.equal(cleaning.category, 'LIMPIEZA');
  assert.equal(fares.cash_session_id, cash.id);
  assert.equal(shipments.cash_session_id, null);
  assert.equal(shipments.receipt_mime, 'application/pdf');
  assert.equal(cleaning.receipt_url, null);
  assert.equal(
    await scalar(f.pool, 'SELECT sum(amount_cents)::bigint FROM cash_movements WHERE cash_session_id=$1', [
      cash.id,
    ]),
    500,
  );
  for (const [expense, debitAccount, creditAccount] of [
    [purchase, '201', '104'],
    [withReceipt, '201', '104'],
    [fares, '659', '101'],
    [shipments, '659', '104'],
    [cleaning, '659', '101'],
  ] as const) {
    const lines = await rows(
      f.pool,
      'SELECT account_code,debit_cents,credit_cents FROM journal_lines WHERE entry_id=$1',
      [expense.journal_entry_id],
    );
    assert.equal(lines.length, 2);
    assert.deepEqual(
      lines.find((line) => line.account_code === debitAccount),
      { account_code: debitAccount, debit_cents: expense.total_cents, credit_cents: 0 },
    );
    assert.deepEqual(
      lines.find((line) => line.account_code === creditAccount),
      { account_code: creditAccount, debit_cents: 0, credit_cents: expense.total_cents },
    );
  }
  const history = status(await f.api(path, 'GET', undefined, actor), 200);
  assert.equal(history.total, 5);
  assert.deepEqual(
    history.items.find((item: { id: string }) => item.id === purchase.id).items,
    purchase.items,
  );
  assert.deepEqual(history.items.find((item: { id: string }) => item.id === fares.id).items, []);
  assert.equal(history.items.find((item: { id: string }) => item.id === fares.id).receipt_url, null);
  assert.equal(
    history.items.find((item: { id: string }) => item.id === shipments.id).receipt_url,
    shipments.receipt_url,
  );
  assert.equal((await readdir(join(f.upload, 'receipts'))).length, 2);
});
