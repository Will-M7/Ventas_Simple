import test from 'node:test';
import assert from 'node:assert/strict';
import { randomUUID, createHash } from 'node:crypto';
import { readdir, readFile } from 'node:fs/promises';
import { join } from 'node:path';
import pg from 'pg';
import sharp from 'sharp';
import { loadConfig } from '../src/config/index.js';
import { createPool, scalar, rows, one } from '../src/db/index.js';
import { migrate } from '../src/db/migrator.js';
import { bootstrap } from '../src/services/auth.js';
import { today } from '../src/utils/validation.js';
import { MAX_UPLOAD_BYTES } from '../src/utils/uploads.js';

import { fixture, password, pdf, status } from './helpers/retail-fixture.js';

test('v2.3 products normalize names, require unique barcodes and expose editable brands in all catalogs', async (t) => {
  const f = await fixture(t);
  for (const barcode of [undefined, null, '', 'ab', '   '])
    status(await f.api('/products', 'POST', { name: 'Producto', barcode }, f.root), 400);
  const product = await f.create('/products', {
    name: '  azúcar rubia  ',
    barcode: '  12345  ',
    brand: 'Marca',
    description: 'Texto Normal\nÁrbol',
  });
  assert.equal(product.name, 'AZÚCAR RUBIA');
  assert.equal(product.barcode, '12345');
  assert.equal(product.sku, '12345');
  assert.equal(product.description, 'Texto Normal\nÁrbol');
  status(await f.api('/products', 'POST', { name: 'Duplicado', barcode: '12345' }, f.root), 409);
  status(await f.api(`/products/${product.id}`, 'PATCH', { barcode: null }, f.root), 400);
  const changed = status(
    await f.api(`/products/${product.id}`, 'PATCH', { name: ' café fino ', brand: 'Marca nueva' }, f.root),
    200,
  );
  assert.equal(changed.name, 'CAFÉ FINO');
  assert.equal(changed.description, product.description);
  status(await f.api(f.base + `/products/${product.id}`, 'PATCH', { sale_price_cents: 199 }, f.root), 200);
  for (const path of ['/products?q=nueva', f.base + '/products?q=nueva']) {
    const list = status(await f.api(path, 'GET', undefined, f.root), 200);
    assert.equal(list.items[0].brand, 'Marca nueva');
  }
  const publicList = status(await f.request(`/api/public/v1/stores/${f.store.id}/products?q=nueva`), 200);
  assert.equal(publicList.items[0].brand, 'Marca nueva');
  assert.equal(publicList.items[0].name, 'CAFÉ FINO');
  assert.equal(publicList.items[0].average_cost_cents, undefined);
});

test('v2.3 full product creation is atomic, replay safe, immediately sellable and supports catalog-only roles and aliases', async (t) => {
  const f = await fixture(t);
  const actor = await f.collaborator(['inventario', 'catalogo_precios']);
  assert.deepEqual(actor.role.screens, ['inventario_catalogo']);
  const input = f.fullInput();
  status(await f.api(f.base + '/products/full', 'POST', input, { token: f.root.token }), 403);
  const results = await Promise.all([
    f.api(f.base + '/products/full', 'POST', input, actor),
    f.api(f.base + '/products/full', 'POST', input, actor),
  ]);
  assert.deepEqual(results.map((r) => r.status).sort(), [200, 201]);
  const product = results[0]!.body;
  assert.deepEqual(results[0]!.body, results[1]!.body);
  const local = await f.local(product.id);
  assert.equal(local.stock, 3);
  assert.equal(local.average_cost_cents, 101);
  assert.equal(local.sale_price_cents, 251);
  assert.equal(local.is_active, true);
  assert.equal(local.is_available_web, true);
  assert.equal(await scalar(f.pool, 'SELECT count(*) FROM products'), 1);
  assert.equal(await scalar(f.pool, 'SELECT count(*) FROM inventory_movements'), 1);
  assert.equal(await scalar(f.pool, 'SELECT sum(debit_cents)::bigint FROM journal_lines'), 303);
  status(await f.api(f.base + '/products/full', 'POST', { ...input, initial_stock: 4 }, actor), 409);
  const linked = status(
    await f.api(
      `/stores/${f.other.id}/products/full`,
      'POST',
      { ...input, operation_id: randomUUID(), initial_stock: 0 },
      f.root,
    ),
    201,
  );
  assert.equal(linked.id, product.id);
  assert.equal(await scalar(f.pool, 'SELECT count(*) FROM products'), 1);
  const seller = await f.collaborator(['pos']);
  status(
    await f.api(
      f.base + '/sales',
      'POST',
      {
        operation_id: randomUUID(),
        payment_method: 'TARJETA',
        items: [{ product_id: product.id, quantity: 1 }],
      },
      seller,
    ),
    201,
  );
  assert.equal((await f.local(product.id)).stock, 2);
  const unprivileged = await f.collaborator(['productos']);
  status(await f.api(f.base + '/products/full', 'POST', f.fullInput(), unprivileged), 403);
});

test('v2.3 stock adjustment and local PATCH activate missing or inactive store links without losing prices', async (t) => {
  const f = await fixture(t),
    actor = await f.collaborator(['inventario_catalogo']);
  const product = status(
    await f.api('/products', 'POST', { barcode: 'ADJUST-001', name: 'nuevo' }, actor, f.store.id),
    201,
  );
  const adjustment = {
    operation_id: randomUUID(),
    product_id: product.id,
    quantity_delta: 2,
    notes: 'Conteo inicial',
  };
  status(await f.api(f.base + '/inventory/adjust', 'POST', adjustment, actor), 201);
  status(await f.api(f.base + '/inventory/adjustments', 'POST', adjustment, actor), 200);
  assert.equal((await f.local(product.id)).stock, 2);
  await f.pool.query('UPDATE store_products SET is_active=FALSE,sale_price_cents=399 WHERE product_id=$1', [
    product.id,
  ]);
  status(await f.api(f.base + `/products/${product.id}`, 'PATCH', { min_stock: 5 }, actor), 200);
  assert.equal((await f.local(product.id)).is_active, true);
  assert.equal((await f.local(product.id)).sale_price_cents, 399);
  const another = await f.create('/products', { barcode: 'PATCH-002', name: 'segundo' });
  status(await f.api(f.base + `/products/${another.id}`, 'PATCH', { sale_price_cents: 500 }, actor), 200);
  assert.equal((await f.local(another.id)).stock, 0);
  await f.pool.query('UPDATE store_products SET is_active=FALSE WHERE product_id=$1', [product.id]);
  status(
    await f.api(f.base + '/inventory/adjust', 'POST', { ...adjustment, operation_id: randomUUID() }, actor),
    201,
  );
  assert.equal((await f.local(product.id)).stock, 4);
});

test('v2.3 merchandise receipts activate inventory, preserve weighted cents and replay without duplicate files or postings', async (t) => {
  const f = await fixture(t),
    actor = await f.collaborator(['compras']);
  assert.deepEqual(actor.role.screens, ['gastos']);
  const product = await f.create('/products', { barcode: 'EXP-001', name: 'Mercadería' });
  const input = {
    operation_id: randomUUID(),
    expense_type: 'COMPRA_MERCADERIA',
    description: 'Primera compra',
    payment_source: 'ADMINISTRACION',
    items: [{ product_id: product.id, quantity: 2, unit_cost_cents: 101 }],
  };
  const results = await Promise.all([f.expense(input, actor), f.expense(input, actor)]);
  assert.deepEqual(results.map((r) => r.status).sort(), [200, 201]);
  assert.deepEqual(results[0]!.body, results[1]!.body);
  const expense = results[0]!.body;
  assert.equal(expense.total_cents, 202);
  assert.equal(expense.category, 'MERCADERIA');
  assert.equal((await f.local(product.id)).stock, 2);
  assert.equal((await f.local(product.id)).average_cost_cents, 101);
  assert.equal(await scalar(f.pool, 'SELECT count(*) FROM store_expenses'), 1);
  assert.equal(await scalar(f.pool, 'SELECT count(*) FROM inventory_movements'), 1);
  assert.equal((await readdir(join(f.upload, 'receipts'))).length, 1);
  status(
    await f.expense(
      { ...input, items: [{ product_id: product.id, quantity: 3, unit_cost_cents: 101 }] },
      actor,
    ),
    409,
  );
  status(await f.expense(input, actor, Buffer.from(pdf.toString().replace('Catalog', 'Catalog '))), 409);
  assert.equal((await readdir(join(f.upload, 'receipts'))).length, 1);
  await f.pool.query('UPDATE store_products SET is_active=FALSE WHERE product_id=$1', [product.id]);
  status(
    await f.expense(
      {
        ...input,
        operation_id: randomUUID(),
        items: [{ product_id: product.id, quantity: 1, unit_cost_cents: 102 }],
      },
      actor,
    ),
    201,
  );
  assert.equal((await f.local(product.id)).stock, 3);
  assert.equal((await f.local(product.id)).average_cost_cents, 101);
  assert.equal((await f.local(product.id)).is_active, true);
  const journal = await rows(
    f.pool,
    'SELECT account_code,sum(debit_cents)::bigint AS debit,sum(credit_cents)::bigint AS credit FROM journal_lines GROUP BY account_code ORDER BY account_code',
  );
  assert.deepEqual(journal, [
    { account_code: '104', debit: 0, credit: 304 },
    { account_code: '201', debit: 304, credit: 0 },
  ]);
  const list = status(await f.api(f.base + '/expenses', 'GET', undefined, actor), 200);
  assert.equal(list.total, 2);
  assert.equal(list.items.find((row: any) => row.id === expense.id).receipt_url, expense.receipt_url);
  assert.deepEqual(list.items.find((row: any) => row.id === expense.id).items, input.items);
});

test('v2.3 petty cash expenses and purchases reconcile once with legacy expenses and administration report totals', async (t) => {
  const f = await fixture(t);
  const actor = await f.collaborator(['gastos'], ['caja.abrir_cerrar', 'caja.registrar_gasto']);
  const drawer = status(
    await f.api(f.base + '/cash-sessions/open', 'POST', { opening_amount_cents: 10000 }, actor),
    201,
  );
  const input = f.operational({ payment_source: 'CAJA_CHICA', category: 'alquiler' });
  const first = status(await f.expense(input, actor), 201);
  assert.equal(first.cash_session_id, drawer.id);
  assert.equal(first.category, 'ALQUILER');
  status(await f.expense(input, actor), 200);
  const product = await f.create('/products', { barcode: 'CAJA-001', name: 'Entrada' });
  status(
    await f.expense(
      {
        operation_id: randomUUID(),
        expense_type: 'COMPRA_MERCADERIA',
        description: 'Mercadería en efectivo',
        items: [{ product_id: product.id, quantity: 2, unit_cost_cents: 100 }],
      },
      actor,
    ),
    201,
  );
  status(await f.expense(f.operational({ category: 'Agua', total_cents: '175' }), actor), 201);
  status(
    await f.api(
      f.base + `/cash-sessions/${drawer.id}/expenses`,
      'POST',
      { amount_cents: 25, category: 'Otros', description: 'Gasto anterior' },
      actor,
    ),
    201,
  );
  assert.equal(await scalar(f.pool, 'SELECT count(*) FROM cash_movements'), 2);
  assert.equal(await scalar(f.pool, 'SELECT count(*) FROM cash_expenses'), 1);
  status(await f.expense(f.operational({ payment_source: 'CAJA_CHICA', total_cents: '10000' }), actor), 409);
  assert.equal(await scalar(f.pool, 'SELECT count(*) FROM store_expenses'), 3);
  const dashboard = status(await f.api(f.base + '/dashboard', 'GET', undefined, f.root), 200);
  assert.equal(dashboard.petty_cash_expenses_cents, 275);
  assert.equal(dashboard.administration_expenses_cents, 175);
  assert.equal(dashboard.net_profit_cents, -450);
  assert.equal(dashboard.inventory_valuation_cents, 200);
  const closed = status(
    await f.api(f.base + `/cash-sessions/${drawer.id}/close`, 'POST', { declared_cash_cents: 9525 }, actor),
    200,
  );
  assert.equal(closed.expected_cash_cents, 9525);
  assert.equal(closed.difference_cents, 0);
  // Historical retries still succeed after the drawer closes.
  status(await f.expense(input, actor), 200);
  const withoutDrawer = status(await f.expense(f.operational({ payment_source: 'CAJA_CHICA' }), actor), 201);
  assert.equal(withoutDrawer.cash_session_id, null);
  assert.equal(await scalar(f.pool, 'SELECT count(*) FROM cash_movements'), 2);
  const audit = status(await f.api('/admin/audit-feed?event_type=GASTO', 'GET', undefined, f.root), 200);
  assert.equal(audit.total, 4);
  assert.ok(audit.items.every((row: any) => row.details.receipt_path && row.details.receipt_url));
});

test('v2.3 receipts require authentication and store grants, sanitize image bytes and accept exactly 5 MiB', async (t) => {
  const f = await fixture(t),
    actor = await f.collaborator(['gastos']);
  const first = status(await f.expense(f.operational(), actor), 201);
  const receipt = await f.request(first.receipt_url, 'GET', undefined, actor);
  assert.equal(receipt.status, 200);
  assert.equal(receipt.headers.get('content-type'), 'application/pdf');
  assert.match(receipt.headers.get('content-disposition')!, /^attachment; filename="[a-f0-9-]+\.pdf"$/);
  assert.match(receipt.headers.get('content-security-policy')!, /sandbox/);
  status(await f.request(first.receipt_url), 401);
  const foreign = await f.collaborator(['gastos'], [], f.other.id);
  status(await f.request(first.receipt_url, 'GET', undefined, foreign), 403);
  const noGrant = await f.collaborator(['productos']);
  status(await f.request(first.receipt_url, 'GET', undefined, noGrant), 403);
  status(await f.request(first.receipt_url, 'GET', undefined, actor, f.other.id), 400);
  status(await f.api('/receipts/invalid.pdf', 'GET', undefined, actor), 404);
  const image = sharp({ create: { width: 2, height: 2, channels: 3, background: '#f00' } });
  for (const [bytes, mime] of [
    [await image.clone().png().toBuffer(), 'image/png'],
    [await image.clone().jpeg().toBuffer(), 'image/jpeg'],
    [await image.clone().webp().toBuffer(), 'image/webp'],
  ] as const) {
    const saved = status(await f.expense(f.operational(), actor, bytes, mime), 201);
    assert.equal(saved.receipt_mime, 'image/png');
    assert.match(saved.receipt_url, /\.png$/);
    const normalized = await readFile(join(f.upload, 'receipts', saved.receipt_url.split('/').at(-1)!));
    assert.equal((await sharp(normalized).metadata()).format, 'png');
  }
  const boundary = Buffer.concat([
    pdf.subarray(0, -6),
    Buffer.alloc(MAX_UPLOAD_BYTES - pdf.length, 32),
    pdf.subarray(-6),
  ]);
  assert.equal(boundary.length, MAX_UPLOAD_BYTES);
  status(await f.expense(f.operational(), actor, boundary), 201);
  status(await f.expense(f.operational(), actor, Buffer.concat([boundary, Buffer.from('\n')])), 400);
  const product = await f.create('/products', { barcode: 'UPLOAD-001', name: 'Imagen' });
  const tooBig = Buffer.alloc(MAX_UPLOAD_BYTES + 1);
  const raw = await fetch(f.rootUrl + `/api/v2/products/${product.id}/image`, {
    method: 'POST',
    headers: {
      Authorization: `Bearer ${f.root.token}`,
      'X-Elevation-Token': f.root.elevation!,
      'Content-Type': 'image/png',
    },
    body: tooBig,
  });
  assert.equal(raw.status, 413);
  const form = new FormData();
  form.append('image', new Blob([tooBig], { type: 'image/png' }), 'too-big.png');
  status(await f.api(`/products/${product.id}/image`, 'POST', form, f.root), 413);
});

test('v2.3 invalid receipt, item totals, unsafe cents and closed periods leave no files, cash or stock effects', async (t) => {
  const f = await fixture(t),
    actor = await f.collaborator(['gastos']);
  const input = f.operational();
  status(await f.expense(input, actor, pdf, 'application/pdf', f.store.id, 'file'), 400);
  status(await f.expense(input, actor, Buffer.from('<script>bad</script>'), 'image/png'), 400);
  status(await f.expense(input, actor, pdf, 'text/html'), 400);
  status(await f.expense(input, actor, Buffer.from('%PDF-1.4\ntruncated')), 400);
  for (const total_cents of ['', '1.5', '1e3', '-1', '0', '9007199254740993'])
    status(await f.expense({ ...input, total_cents }, actor), 400);
  status(await f.expense({ ...input, category: 'Desconocida' }, actor), 400);
  const product = await f.create('/products', { name: 'Entrada', barcode: 'INVALID-001' });
  const purchase = {
    ...input,
    expense_type: 'COMPRA_MERCADERIA',
    category: 'MERCADERIA',
    items: [{ product_id: product.id, quantity: 2, unit_cost_cents: 101 }],
  };
  status(await f.expense(purchase, actor), 400); // total 250 != 202
  status(await f.expense({ ...purchase, total_cents: '202', items: 'bad JSON' }, actor), 400);
  status(
    await f.expense(
      {
        ...purchase,
        total_cents: '202',
        items: '[{"product_id":"' + product.id + '","quantity":1,"unit_cost_cents":9007199254740993}]',
      },
      actor,
    ),
    400,
  );
  status(
    await f.expense(
      {
        ...purchase,
        total_cents: '202',
        items: [{ product_id: randomUUID(), quantity: 2, unit_cost_cents: 101 }],
      },
      actor,
    ),
    404,
  );
  assert.equal(await scalar(f.pool, 'SELECT count(*) FROM store_products'), 0);
  assert.equal(await scalar(f.pool, 'SELECT count(*) FROM store_expenses'), 0);
  assert.equal((await readdir(join(f.upload, 'receipts'))).length, 0);
  status(
    await f.api(
      '/accounting/periods/close',
      'POST',
      { store_id: f.store.id, year_month: today().slice(0, 7) },
      f.root,
    ),
    200,
  );
  status(await f.expense({ ...purchase, total_cents: '202' }, actor), 409);
  status(await f.api(f.base + '/products/full', 'POST', f.fullInput(), f.root), 409);
  assert.equal(await scalar(f.pool, 'SELECT count(*) FROM products'), 1);
  assert.equal(await scalar(f.pool, 'SELECT count(*) FROM inventory_movements'), 0);
  assert.equal(await scalar(f.pool, 'SELECT count(*) FROM journal_entries'), 0);
  assert.equal((await readdir(join(f.upload, 'receipts'))).length, 0);
});

test('v2.3 sellers see only their own sales even with store finance grants while global audits retain all authors', async (t) => {
  const f = await fixture(t);
  const product = status(
    await f.api(f.base + '/products/full', 'POST', f.fullInput({ initial_stock: 10 }), f.root),
    201,
  );
  const first = await f.collaborator(['pos', 'finanzas_tienda']);
  const second = await f.collaborator(['pos', 'dashboard']);
  const sale = (actor: typeof first) =>
    f.api(
      f.base + '/sales',
      'POST',
      {
        operation_id: randomUUID(),
        payment_method: 'TARJETA',
        items: [{ product_id: product.id, quantity: 1 }],
      },
      actor,
    );
  const firstSale = status(await sale(first), 201);
  const secondSale = status(await sale(second), 201);
  status(await sale(first), 201);
  const firstPage = status(await f.api(f.base + '/sales?limit=1&offset=0', 'GET', undefined, first), 200);
  assert.equal(firstPage.total, 2);
  assert.equal(firstPage.items.length, 1);
  const secondList = status(await f.api(f.base + '/sales', 'GET', undefined, second), 200);
  assert.equal(secondList.total, 1);
  assert.equal(secondList.items[0].id, secondSale.id);
  assert.ok(firstPage.items.every((row: any) => row.user_id === first.user.id));
  const audit = status(await f.api('/admin/audit-feed?event_type=VENTA', 'GET', undefined, f.root), 200);
  assert.equal(audit.total, 3);
  assert.ok(audit.items.some((row: any) => row.id === firstSale.id));
  assert.ok(audit.items.some((row: any) => row.id === secondSale.id));
  const dashboard = status(await f.api(f.base + '/dashboard', 'GET', undefined, f.root), 200);
  assert.equal(dashboard.sales_count, 3);
  assert.equal(dashboard.net_sales_cents, 753);
});

test('v2.3 global branch administrators can create complete products and expenses with five-minute elevation', async (t) => {
  const f = await fixture(t);
  const user = await f.create('/users', {
    username: 'branch-admin',
    full_name: 'Administrador sucursales',
    password,
    system_role: 'SUPER_ADMIN',
    global_screens: ['sucursales'],
  });
  const administrator = await f.login(user.username);
  const product = status(
    await f.api(f.base + '/products/full', 'POST', f.fullInput({ initial_stock: 0 }), administrator),
    201,
  );
  assert.equal(product.store_product.average_cost_cents, 101);
  const created = status(
    await f.expense(
      {
        operation_id: randomUUID(),
        expense_type: 'COMPRA_MERCADERIA',
        payment_source: 'ADMINISTRACION',
        items: [{ product_id: product.id, quantity: 1, unit_cost_cents: 100 }],
      },
      administrator,
    ),
    201,
  );
  assert.equal(created.description, 'Compra de mercadería');
  assert.equal(created.total_cents, 100);
  status(await f.request(created.receipt_url, 'GET', undefined, administrator), 200);
  status(await f.expense(f.operational(), { token: administrator.token }), 403);
  status(await f.api('/accounting/global-dashboard', 'GET', undefined, administrator), 403);
});

test('upgrades populated 0005 and 0006 history, preserving root credentials, stock, receipts and legacy screens', async (t) => {
  assert.ok(process.env.TEST_DATABASE_URL);
  const owner = new pg.Pool({ connectionString: process.env.TEST_DATABASE_URL });
  const schema = 'v23_upgrade_' + randomUUID().replaceAll('-', '');
  await owner.query(`CREATE SCHEMA ${schema}`);
  const url = new URL(process.env.TEST_DATABASE_URL);
  url.searchParams.set('options', `-c search_path=${schema},public -c timezone=America/Lima`);
  const config = loadConfig({
    DATABASE_URL: url.toString(),
    JWT_SECRET: randomUUID() + randomUUID(),
    PAYMENT_WEBHOOK_SECRET: randomUUID() + randomUUID(),
    BOOTSTRAP_ADMIN_USER: 'root',
    BOOTSTRAP_ADMIN_PASS: password,
  });
  const pool = createPool(config);
  t.after(async () => {
    await pool.end();
    await owner.query(`DROP SCHEMA ${schema} CASCADE`);
    await owner.end();
  });
  await pool.query(
    'CREATE TABLE erp_ts_migrations(version BIGINT PRIMARY KEY,checksum VARCHAR(64) NOT NULL)',
  );
  const files = [
    '0001_init_erp_v2.sql',
    '0002_operational_indexes.sql',
    '0003_web_orders_lifecycle.sql',
    '0004_governance_and_single_store.sql',
    '0005_unified_admin_google_screens.sql',
  ];
  for (const [index, file] of files.entries()) {
    const bytes = await readFile(new URL('../migrations/' + file, import.meta.url));
    await pool.query(bytes.toString('utf8'));
    await pool.query('INSERT INTO erp_ts_migrations VALUES($1,$2)', [
      index + 1,
      createHash('sha256').update(bytes).digest('hex'),
    ]);
  }
  await bootstrap(pool, config);
  const founder = await one(pool, 'SELECT id,password_hash,is_root_admin FROM users');
  const store = randomUUID(),
    product = randomUUID(),
    role = randomUUID();
  await pool.query("INSERT INTO stores(id,code,name,receipt_series) VALUES($1,'OLD','Anterior','B100')", [
    store,
  ]);
  await pool.query("INSERT INTO products(id,sku,name) VALUES($1,'LEGACY','Nombre anterior')", [product]);
  await pool.query(
    'INSERT INTO store_products(store_id,product_id,sale_price_cents,average_cost_cents) VALUES($1,$2,100,51)',
    [store, product],
  );
  await pool.query(
    "INSERT INTO inventory_movements(id,store_id,product_id,user_id,movement_type,quantity_delta,stock_before,stock_after,unit_cost_cents) VALUES($1,$2,$3,$4,'COMPRA',2,0,2,51)",
    [randomUUID(), store, product, founder.id],
  );
  await pool.query(
    'INSERT INTO store_roles(id,store_id,name,screens) VALUES($1,$2,\'Anterior\',\'["inventario","catalogo_precios","compras"]\')',
    [role, store],
  );
  const migration6 = await readFile(
    new URL('../migrations/0006_expenses_brand_and_unified_catalog.sql', import.meta.url),
  );
  await pool.query(migration6.toString('utf8'));
  await pool.query('INSERT INTO erp_ts_migrations VALUES(6,$1)', [
    createHash('sha256').update(migration6).digest('hex'),
  ]);
  const existingBarcode = 'LEGACY-' + product;
  await pool.query(
    "INSERT INTO products(id,sku,name,barcode) VALUES($1,'EXISTING','Producto con código',$2)",
    [randomUUID(), existingBarcode],
  );
  const items = [{ product_id: product, quantity: 2, unit_cost_cents: 51 }];
  const receipt = '/uploads/receipts/' + randomUUID() + '.pdf';
  await pool.query(
    `INSERT INTO store_expenses(id,store_id,operation_id,expense_type,category,description,total_cents,receipt_path,receipt_mime,created_by,items)
      VALUES($1,$2,$3,'COMPRA_MERCADERIA','MERCADERIA','Compra anterior',102,$4,'application/pdf',$5,$6)`,
    [randomUUID(), store, randomUUID(), receipt, founder.id, JSON.stringify(items)],
  );
  await pool.query("UPDATE products SET brand=' Andina ' WHERE sku='EXISTING'");
  await pool.query("INSERT INTO products(id,sku,name,brand) VALUES($1,'LEGACY2','Otro','ANDINA')", [
    randomUUID(),
  ]);
  await migrate(pool);
  await migrate(pool);
  assert.equal(await scalar(pool, 'SELECT count(*) FROM brands'), 1);
  assert.equal(
    await scalar(
      pool,
      "SELECT count(*) FROM products p JOIN brands b ON b.id=p.brand_id WHERE lower(b.name)='andina'",
    ),
    2,
  );
  assert.equal(await scalar(pool, 'SELECT count(*) FROM erp_ts_migrations'), 10);
  assert.deepEqual(await one(pool, 'SELECT id,password_hash,is_root_admin FROM users'), founder);
  assert.deepEqual(
    (await scalar<string[]>(pool, 'SELECT screens FROM store_roles WHERE id=$1', [role])).sort(),
    ['gastos', 'inventario_catalogo'],
  );
  const local = await one(pool, 'SELECT stock,average_cost_cents,is_active FROM store_products');
  assert.deepEqual(local, { stock: 2, average_cost_cents: 51, is_active: true });
  assert.deepEqual(
    await one(pool, 'SELECT brand,internal_code,barcode FROM products WHERE id=$1', [product]),
    {
      brand: null,
      internal_code: 'LEGACY',
      barcode: existingBarcode + '-1',
    },
  );
  assert.equal(await scalar(pool, "SELECT barcode FROM products WHERE sku='EXISTING'"), existingBarcode);
  assert.deepEqual(await one(pool, 'SELECT items,items_json,receipt_path FROM store_expenses'), {
    items,
    items_json: items,
    receipt_path: receipt,
  });
  await assert.rejects(pool.query("UPDATE store_expenses SET description='Modificación'"), /append-only/);
  await assert.rejects(pool.query('UPDATE users SET is_root_admin=FALSE WHERE id=$1', [founder.id]));
});
