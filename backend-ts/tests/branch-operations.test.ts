import test from 'node:test';
import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import sharp from 'sharp';
import { fixture, password, status } from './helpers/retail-fixture.js';
import { one, scalar } from '../src/db/index.js';
import { migrate } from '../src/db/migrator.js';
import { isWithinInitialSetupWindow } from '../src/services/initial-setup.js';

test('a late journal failure rolls back the receipt counter, header, items, stock, cash and Kardex', async (t) => {
  const f = await fixture(t);
  const seller = await f.collaborator(['pos'], ['caja.abrir_cerrar']);
  const p = await f.create(f.base + '/products/full', f.fullInput());
  const drawer = status(
    await f.api(f.base + '/cash-sessions/open', 'POST', { opening_amount_cents: 500 }, seller),
    201,
  );
  const sale = {
    operation_id: randomUUID(),
    payment_method: 'EFECTIVO',
    cash_session_id: drawer.id,
    items: [{ product_id: p.id, quantity: 2 }],
  };
  await f.pool.query(`CREATE FUNCTION fail_sale() RETURNS TRIGGER LANGUAGE plpgsql AS $$
  BEGIN IF NEW.source_type='VENTA' THEN RAISE EXCEPTION 'fallo intencional'; END IF; RETURN NEW; END $$;
  CREATE TRIGGER fail_sale BEFORE INSERT ON journal_entries FOR EACH ROW EXECUTE FUNCTION fail_sale();`);
  status(await f.api(f.base + '/sales', 'POST', sale, seller), 409);
  for (const table of ['sales', 'sale_items', 'cash_movements'])
    assert.equal(await scalar(f.pool, 'SELECT count(*) FROM ' + table), 0);
  assert.equal(
    await scalar(f.pool, "SELECT count(*) FROM inventory_movements WHERE movement_type='VENTA_POS'"),
    0,
  );
  assert.equal(
    await scalar(f.pool, 'SELECT count(*) FROM api_operations WHERE operation_id=$1', [sale.operation_id]),
    0,
  );
  assert.equal((await f.local(p.id)).stock, 3);
  assert.equal(await scalar(f.pool, 'SELECT next_receipt_number FROM stores WHERE id=$1', [f.store.id]), 1);
  await f.pool.query(
    "DROP TRIGGER fail_sale ON journal_entries; ALTER TABLE sales ALTER COLUMN created_at SET DEFAULT '2026-12-12 11:12:13.123456-05'::timestamptz",
  );
  const saved = status(await f.api(f.base + '/sales', 'POST', sale, seller), 201);
  const detail = status(await f.api(f.base + '/sales/' + saved.id, 'GET', undefined, seller), 200);
  assert.deepEqual(detail, saved);
  assert.match(detail.created_at, /\.123456[+-]/);
  assert.equal(detail.cashier.full_name, seller.user.full_name);
  assert.equal(detail.store.name, f.store.name);
  assert.equal(detail.items[0].quantity, 2);
  assert.equal(detail.receipt_number, 1);
  assert.deepEqual(detail.payment_breakdown, [{ method: 'EFECTIVO', amount_cents: 502 }]);
  assert.equal((await f.local(p.id)).stock, 1);
  const closed = status(
    await f.api(
      f.base + '/cash-sessions/' + drawer.id + '/close',
      'POST',
      { declared_cash_cents: 1002 },
      seller,
    ),
    200,
  );
  assert.equal(closed.difference_cents, 0);
});

test('assignment removal preserves the account, and administrators cannot assign or demote themselves', async (t) => {
  const f = await fixture(t);
  const role = await f.create(f.base + '/roles', { name: 'Tienda', screens: ['pos'] });
  const admin = await f.create('/users', {
    username: 'peer',
    full_name: 'Par',
    password,
    system_role: 'SUPER_ADMIN',
  });
  const peer = await f.login('peer');
  status(
    await f.api(
      '/users',
      'POST',
      { username: 'bad', full_name: 'Par', password, system_role: 'SUPER_ADMIN', role_id: role.id },
      f.root,
      f.store.id,
    ),
    400,
  );
  status(await f.api(f.base + '/assignments', 'POST', { user_id: admin.id, role_id: role.id }, f.root), 403);
  const path = '/users/' + admin.id;
  status(await f.api(path, 'DELETE', undefined, peer), 409);
  status(await f.api(path + '/status', 'PATCH', { is_active: false }, peer), 409);
  status(await f.api(path, 'PATCH', { system_role: 'NONE' }, peer), 409);
  const user = await f.create('/users', { username: 'person', full_name: 'Colaborador', password });
  const assigned = await f.create(f.base + '/assignments', { user_id: user.id, role_id: role.id });
  status(await f.api('/users/' + user.id, 'PATCH', { system_role: 'SUPER_ADMIN' }, f.root), 409);
  status(
    await f.api('/stores/' + f.other.id + '/assignments/' + assigned.id, 'DELETE', undefined, f.root),
    404,
  );
  status(await f.api(f.base + '/assignments/' + assigned.id, 'DELETE', undefined, f.root), 200);
  assert.equal(status(await f.api(f.base + '/staff', 'GET', undefined, f.root), 200).total, 0);
  const logged = await f.login('person');
  assert.equal(logged.user.id, user.id);
  status(await f.api('/users/' + user.id, 'DELETE', undefined, f.root), 200);
  assert.equal(await scalar(f.pool, 'SELECT is_active FROM users WHERE id=$1', [user.id]), false);
  status(await f.api('/auth/me', 'GET', undefined, logged), 401);
  assert.equal(
    await scalar(
      f.pool,
      "SELECT count(*) FROM audit_logs WHERE action IN ('assignments.remove','users.delete')",
    ),
    2,
  );
});

test('branch lists and counts stay local, lookup reads the master, shared photos propagate only to linked stores', async (t) => {
  const f = await fixture(t);
  const other = '/stores/' + f.other.id;
  const input = f.fullInput({ barcode: 'LINK-A' });
  const p = await f.create(f.base + '/products/full', input);
  const list = async (path: string) => status(await f.api(path + '/products', 'GET', undefined, f.root), 200);
  const web = async (path: string) => status(await f.request('/api/public/v1' + path + '/products'), 200);
  assert.equal((await list(other)).total, 0);
  assert.equal((await list(other)).items.length, 0);
  assert.equal((await web(other)).total, 0);
  const lookup = status(
    await f.api(other + '/products/lookup?barcode=LINK-A', 'GET', undefined, f.root),
    200,
  );
  assert.equal(lookup.product.id, p.id);
  assert.equal(lookup.product.sale_price_cents, null);
  assert.equal(lookup.product.is_configured, false);
  await f.create(other + '/products/full', {
    ...input,
    operation_id: randomUUID(),
    master_product_id: p.id,
    name: 'Compartido',
    sale_price_cents: 432,
    initial_stock: 5,
    is_available_web: false,
  });
  assert.equal((await list(f.base)).items[0].name, 'COMPARTIDO');
  assert.equal((await web(f.base)).total, 1);
  assert.equal((await web(other)).total, 0);
  const form = new FormData();
  const photo = await sharp({ create: { width: 12, height: 10, channels: 3, background: 'red' } })
    .jpeg()
    .toBuffer();
  form.append('image', new Blob([new Uint8Array(photo)], { type: 'image/jpeg' }), 'a.jpg');
  status(await f.api('/products/' + p.id + '/image', 'POST', form, f.root), 200);
  const a = (await list(f.base)).items[0],
    b = (await list(other)).items[0];
  assert.ok(a.image_path);
  assert.equal(a.image_path, b.image_path);
  assert.deepEqual([a.sale_price_cents, a.stock, b.sale_price_cents, b.stock], [251, 3, 432, 5]);
  status(await f.api(other + '/products/' + p.id, 'PATCH', { is_available_web: true }, f.root), 200);
  assert.equal((await web(other)).items[0].sale_price_cents, 432);
});

test('seven days inclusive, opening equity, expiration, purchase creation, photo, price edits and safe replay', async (t) => {
  const branch = { created_at: '2026-01-01T00:00:00.000Z' };
  assert.equal(isWithinInitialSetupWindow(branch, new Date('2026-01-08T00:00:00Z')), true);
  assert.equal(isWithinInitialSetupWindow(branch, new Date('2026-01-08T00:00:00.001Z')), false);
  const f = await fixture(t);
  const input = f.fullInput();
  const p = await f.create(f.base + '/products/full', input);
  const journal = await one(
    f.pool,
    'SELECT source_type,account_code FROM journal_entries e JOIN journal_lines l ON l.entry_id=e.id WHERE l.credit_cents>0',
  );
  assert.deepEqual(journal, { source_type: 'AJUSTE_INVENTARIO', account_code: '501' });
  assert.equal(await scalar(f.pool, 'SELECT movement_type FROM inventory_movements'), 'AJUSTE_POSITIVO');
  const next = f.base + '/products/next-barcode';
  assert.match(status(await f.api(next, 'GET', undefined, f.root), 200).barcode, /^2\d{12}$/);
  await f.pool.query("UPDATE stores SET created_at=now()-interval '8 days' WHERE id=$1", [f.store.id]);
  const clerk = await f.collaborator(['inventario_catalogo', 'gastos']);
  const foreign = await f.create(
    '/stores/' + f.other.id + '/products/full',
    f.fullInput({ barcode: 'FOREIGN' }),
  );
  const setup = status(await f.api(f.base + '/products/setup', 'GET', undefined, clerk), 200);
  assert.equal(setup.within_initial_setup, false);
  assert.ok(setup.server_time);
  for (const actor of [f.root, clerk]) {
    status(await f.api(next, 'GET', undefined, actor), 403);
    status(await f.api(f.base + '/products/full', 'POST', f.fullInput(), actor), 403);
    status(await f.api(f.base + '/products/full', 'POST', f.fullInput({ initial_stock: 0 }), actor), 403);
    status(await f.api(f.base + '/products/' + foreign.id, 'PATCH', { sale_price_cents: 350 }, actor), 403);
    status(
      await f.api(
        f.base + '/inventory/adjust',
        'POST',
        { operation_id: randomUUID(), product_id: foreign.id, quantity_delta: 1, notes: 'Conteo' },
        actor,
      ),
      403,
    );
    status(
      await f.api(
        f.base + '/inventory/adjust',
        'POST',
        { operation_id: randomUUID(), product_id: p.id, quantity_delta: 1 },
        actor,
      ),
      400,
    );
  }
  status(await f.api(f.base + '/products/full', 'POST', input, f.root), 200);
  status(await f.api(f.base + '/products/' + p.id, 'PATCH', { sale_price_cents: 490 }, f.root), 200);
  status(
    await f.api(
      f.base + '/inventory/adjust',
      'POST',
      { operation_id: randomUUID(), quantity_delta: -1, product_id: p.id, notes: 'Merma' },
      clerk,
    ),
    201,
  );
  const barcode = status(
    await f.api(f.base + '/expenses/next-barcode', 'GET', undefined, clerk),
    200,
  ).barcode;
  const photo = await sharp({ create: { width: 10, height: 10, channels: 3, background: 'blue' } })
    .jpeg()
    .toBuffer();
  const cart = {
    operation_id: randomUUID(),
    expense_type: 'COMPRA_MERCADERIA',
    payment_source: 'ADMINISTRACION',
    items: [
      {
        product: { name: 'Nuevo', barcode, image_base64: photo.toString('base64') },
        quantity: 2,
        unit_cost_cents: 180,
        sale_price_cents: 260,
      },
      { product_id: p.id, quantity: 1, unit_cost_cents: 110, sale_price_cents: 300 },
    ],
  };
  const post = () => f.api(f.base + '/expenses', 'POST', cart, clerk);
  const first = status(await post(), 201);
  assert.deepEqual(status(await post(), 200), first);
  const master = await one(f.pool, 'SELECT id,image_path FROM products WHERE barcode=$1', [barcode]);
  assert.ok(master.image_path);
  const local = await f.local(master.id);
  assert.deepEqual([local.stock, local.sale_price_cents, local.average_cost_cents], [2, 260, 180]);
  assert.equal((await f.local(p.id)).sale_price_cents, 300);
  assert.equal(first.total_cents, 470);
  assert.equal(await scalar(f.pool, "SELECT count(*) FROM journal_entries WHERE source_type='COMPRA'"), 1);
  assert.equal(
    await scalar(f.pool, 'SELECT count(*) FROM store_products WHERE store_id=$1 AND product_id=$2', [
      f.other.id,
      master.id,
    ]),
    0,
  );
  const fromMaster = status(
    await f.api(
      f.base + '/expenses',
      'POST',
      {
        ...cart,
        operation_id: randomUUID(),
        items: [{ product_id: foreign.id, quantity: 4, unit_cost_cents: 105, sale_price_cents: 270 }],
      },
      clerk,
    ),
    201,
  );
  assert.equal(fromMaster.total_cents, 420);
  assert.equal((await f.local(foreign.id)).stock, 4);
  assert.equal((await f.local(foreign.id)).sale_price_cents, 270);
  assert.equal((await f.local(foreign.id, f.other.id)).sale_price_cents, 251);
  const rejected = {
    ...cart,
    operation_id: randomUUID(),
    total_cents: 999,
    items: [
      {
        product: { name: 'Revertido', barcode: 'ROLLBACK-TEST' },
        quantity: 1,
        unit_cost_cents: 150,
        sale_price_cents: 190,
      },
    ],
  };
  status(await f.api(f.base + '/expenses', 'POST', rejected, clerk), 400);
  assert.equal(await scalar(f.pool, "SELECT count(*) FROM products WHERE barcode='ROLLBACK-TEST'"), 0);
});

test('purchase photo and private receipt are relative, legacy LAN photo origins are normalized on upgrade', async (t) => {
  const f = await fixture(t);
  const photo = await sharp({ create: { width: 12, height: 10, channels: 3, background: 'green' } })
    .jpeg()
    .toBuffer();
  const input = {
    operation_id: randomUUID(),
    expense_type: 'COMPRA_MERCADERIA',
    payment_source: 'ADMINISTRACION',
    items: [
      {
        product: { barcode: 'LAN-ONLY', name: 'Foto', image_base64: photo.toString('base64') },
        quantity: 1,
        unit_cost_cents: 101,
        sale_price_cents: 250,
      },
    ],
  };
  const expense = status(await f.expense(input, f.root, photo, 'image/jpeg'), 201);
  const id = expense.items[0].product_id;
  const paths = await one(
    f.pool,
    'SELECT image_path,receipt_path FROM products p JOIN store_expenses e ON e.id=$1 WHERE p.id=$2',
    [expense.id, id],
  );
  assert.match(paths.image_path, /^\/uploads\/products\/[0-9a-f-]{36}\.png$/);
  assert.match(paths.receipt_path, /^\/uploads\/receipts\/[0-9a-f-]{36}\.png$/);
  assert.equal(expense.receipt_url, paths.receipt_path.replace('/uploads/', '/api/v2/'));
  assert.equal(
    status(await f.api(f.base + '/expenses', 'GET', undefined, f.root), 200).items[0].receipt_url,
    expense.receipt_url,
  );
  assert.equal(JSON.stringify(expense).includes('image_base64'), false);
  assert.equal(
    (await f.request(expense.receipt_url, 'GET', undefined, f.root)).headers.get('content-type'),
    'image/png',
  );
  // Recreate the schema just before 0009 in this test's disposable namespace.
  await f.pool.query(
    'ALTER TABLE products DROP CONSTRAINT product_image_relative_path; DELETE FROM erp_ts_migrations WHERE version=9; DELETE FROM _sqlx_migrations WHERE version=9',
  );
  await f.pool.query('UPDATE products SET image_path=$1 WHERE id=$2', [
    'http://192.168.0.100:3001' + paths.image_path,
    id,
  ]);
  await migrate(f.pool);
  await migrate(f.pool);
  assert.equal(await scalar(f.pool, 'SELECT image_path FROM products WHERE id=$1', [id]), paths.image_path);
  assert.equal((await f.api('/products/' + id + '/image', 'GET', undefined, f.root)).status, 200);
  await assert.rejects(
    f.pool.query('UPDATE products SET image_path=$1 WHERE id=$2', [
      'http://localhost:3001' + paths.image_path,
      id,
    ]),
    { code: '23514' },
  );
});

test('an inactive branch link never inflates low stock or appears as sellable', async (t) => {
  const f = await fixture(t);
  const item = await f.create(f.base + '/products/full', f.fullInput({ initial_stock: 0, min_stock: 1 }));
  const dashboard = async () => status(await f.api(f.base + '/dashboard', 'GET', undefined, f.root), 200);
  assert.equal((await dashboard()).low_stock_count, 1);
  await f.pool.query('UPDATE store_products SET is_active=false WHERE product_id=$1 AND store_id=$2', [
    item.id,
    f.store.id,
  ]);
  assert.equal((await dashboard()).low_stock_count, 0);
  assert.equal(
    status(await f.api(f.base + '/products?for_sale=true', 'GET', undefined, f.root), 200).total,
    0,
  );
});
