import test, { type TestContext } from 'node:test';
import assert from 'node:assert/strict';
import pg from 'pg';
import { randomUUID, createHash } from 'node:crypto';
import { readFile, mkdir, rm } from 'node:fs/promises';
import { resolve } from 'node:path';
import { once } from 'node:events';
import type { Server } from 'node:http';
import sharp from 'sharp';
import jwt from 'jsonwebtoken';
import { createApp } from '../src/app.js';
import { createPool, scalar, rows } from '../src/db/index.js';
import { migrate } from '../src/db/migrator.js';
import { bootstrap } from '../src/services/auth.js';
import { loadConfig } from '../src/config/index.js';

const dbUrl = process.env.TEST_DATABASE_URL;
const password = 'test-password-1234';
async function fixture(t: TestContext) {
  assert.ok(
    dbUrl,
    'TEST_DATABASE_URL es obligatorio para integración real; nunca se usa DATABASE_URL como sustituto',
  );
  const schema = 'ts_test_' + randomUUID().replaceAll('-', ''),
    admin = new pg.Pool({ connectionString: dbUrl, max: 2 });
  await admin.query(`CREATE SCHEMA ${schema}`);
  const url = new URL(dbUrl);
  url.searchParams.set('options', `-c search_path=${schema},public -c timezone=America/Lima`);
  const upload = resolve('.test-data', schema);
  await mkdir(upload, { recursive: true });
  const config = loadConfig({
    DATABASE_URL: url.toString(),
    JWT_SECRET: 'test-jwt-secret-'.repeat(4),
    PAYMENT_WEBHOOK_SECRET: 'test-hook-secret-'.repeat(4),
    BOOTSTRAP_ADMIN_USER: 'admin',
    BOOTSTRAP_ADMIN_PASS: password,
    UPLOAD_DIR: upload,
    CORS_ALLOWED_ORIGINS: 'https://internal.example',
    PUBLIC_CORS_ALLOWED_ORIGINS: 'https://shop.example',
  });
  const pool = createPool(config);
  const servers: Server[] = [];
  t.after(async () => {
    for (const server of servers) {
      await new Promise<void>((resolve, reject) =>
        server.close((error) => (error ? reject(error) : resolve())),
      );
    }
    await pool.end();
    await admin.query(`DROP SCHEMA ${schema} CASCADE`);
    await admin.end();
    await rm(upload, { recursive: true, force: true });
  });
  await migrate(pool);
  await bootstrap(pool, config);
  const server = createApp(config, pool).listen(0, '127.0.0.1');
  servers.push(server);
  await once(server, 'listening');
  const address = server.address();
  assert.ok(address && typeof address !== 'string');
  const root = `http://127.0.0.1:${address.port}`;
  async function call(
    path: string,
    method = 'GET',
    body?: unknown,
    token?: string,
    store?: string,
    headers: Record<string, string> = {},
  ) {
    const response = await fetch(root + path, {
      method,
      headers: {
        ...(body === undefined ? {} : { 'Content-Type': 'application/json' }),
        ...(token ? { Authorization: `Bearer ${token}` } : {}),
        ...(store ? { 'X-Store-Id': store } : {}),
        ...headers,
      },
      body: body === undefined ? undefined : JSON.stringify(body),
    });
    const result = await response.text();
    let json: any;
    try {
      json = JSON.parse(result);
    } catch {
      json = result;
    }
    return { status: response.status, body: json, headers: response.headers };
  }
  const login = await call('/api/v2/auth/login', 'POST', { username: 'admin', password });
  assert.equal(login.status, 200, JSON.stringify(login.body));
  const token = login.body.token as string;
  const api = async (path: string, method = 'GET', body?: unknown, store?: string, using = token) =>
    call('/api/v2' + path, method, body, using, store);
  const create = async (path: string, body: unknown, store?: string) => {
    const result = await api(path, 'POST', body, store);
    assert.equal(result.status, 201, JSON.stringify(result.body));
    return result.body;
  };
  const store = await create('/stores', { code: 'A', name: 'Centro', receipt_series: 'B001' }),
    other = await create('/stores', { code: 'B', name: 'Norte', receipt_series: 'B002' });
  const product = await create('/products', { sku: 'SKU', name: 'Producto' });
  const configured = await api(
    `/stores/${store.id}/products/${product.id}`,
    'PUT',
    { sale_price_cents: 1550, min_stock: 2, is_available_web: true },
    store.id,
  );
  assert.equal(configured.status, 200, JSON.stringify(configured.body));
  const purchase = async (quantity: number, cost: number, operation_id = randomUUID()) =>
    api(
      `/stores/${store.id}/inventory/purchases`,
      'POST',
      { operation_id, items: [{ product_id: product.id, quantity, unit_cost_cents: cost }] },
      store.id,
    );
  const stock = async () =>
    scalar<number>(pool, 'SELECT stock FROM store_products WHERE store_id=$1 AND product_id=$2', [
      store.id,
      product.id,
    ]);
  const economist = async () => {
    const user = await create('/governance/economistas', {
        username: 'economist',
        full_name: 'Economista',
        password,
      }),
      session = await call('/api/v2/auth/login', 'POST', { username: 'economist', password });
    assert.equal(session.status, 200);
    return { user, token: session.body.token as string };
  };
  const collaborator = async (name: string, keys: string[], assigned = store.id) => {
    const user = await create('/users', { username: name, full_name: name, password }),
      role = await create(`/stores/${assigned}/roles`, { name, permission_keys: keys }, assigned);
    const assignment = await create(
      `/stores/${assigned}/assignments`,
      { user_id: user.id, role_id: role.id },
      assigned,
    );
    const session = await call('/api/v2/auth/login', 'POST', { username: name, password });
    assert.equal(session.status, 200);
    return { user, role, assignment, token: session.body.token as string, session: session.body };
  };
  const order = async (ref = randomUUID(), quantity = 1) => {
    const result = await call(`/api/public/v1/stores/${store.id}/orders`, 'POST', {
      client_order_ref: ref,
      customer_name: 'Cliente',
      customer_phone: '999-123-456',
      payment_provider: 'YAPE',
      items: [{ product_id: product.id, quantity }],
    });
    assert.equal(result.status, 201, JSON.stringify(result.body));
    return result.body;
  };
  const pay = (
    order: any,
    reference = randomUUID(),
    amount = order.total_cents,
    secret = config.PAYMENT_WEBHOOK_SECRET,
  ) =>
    call(
      '/api/public/v1/webhooks/payment-confirmed',
      'POST',
      {
        order_code: order.order_code,
        external_payment_ref: reference,
        paid_amount_cents: amount,
        payment_method: 'YAPE_PLIN',
        payment_provider: 'YAPE',
      },
      undefined,
      undefined,
      { 'X-Webhook-Secret': secret },
    );
  return {
    pool,
    admin,
    schema,
    config,
    root,
    servers,
    call,
    api,
    create,
    token,
    store,
    other,
    product,
    purchase,
    stock,
    economist,
    collaborator,
    order,
    pay,
    login,
  };
}

test('migrations adopt verified SQLx history, repeat safely, reject checksum changes, and preserve triggers', async (t) => {
  const f = await fixture(t);
  await migrate(f.pool);
  assert.equal(await scalar(f.pool, 'SELECT count(*) FROM erp_ts_migrations'), 3);
  await f.pool.query('DELETE FROM erp_ts_migrations');
  await migrate(f.pool);
  assert.equal(await scalar(f.pool, 'SELECT count(*) FROM erp_ts_migrations'), 3);
  await f.pool.query("UPDATE erp_ts_migrations SET checksum=repeat('0',64) WHERE version=1");
  await assert.rejects(migrate(f.pool), /Checksum/);
  const constraints = await rows(
    f.pool,
    "SELECT tgname FROM pg_trigger WHERE tgrelid='sales'::regclass AND NOT tgisinternal",
  );
  assert.ok(constraints.some((r) => r.tgname === 'guard_sale'));
});
test('real health, exact login response, strict input, revocation and forged JWT validation', async (t) => {
  const f = await fixture(t),
    health = await f.call('/health');
  assert.equal(health.status, 200);
  assert.equal(health.body.timezone, 'America/Lima');
  assert.ok(health.body.version.includes('PostgreSQL'));
  const session = await f.call('/api/v2/auth/login', 'POST', { username: 'admin', password });
  assert.ok(
    session.body.accessible_stores.some(
      (s: any) => s.id === f.store.id && s.code === 'A' && Array.isArray(s.permissions),
    ),
  );
  assert.equal(session.body.user.password_hash, undefined);
  assert.equal((await f.api('/categories', 'POST', { name: 'bad', unexpected: true })).status, 400);
  const malformed = jwt.sign(
    { sub: '------------------------------------', session_version: 1, system_role: 'SUPER_ADMIN' },
    f.config.JWT_SECRET,
    { algorithm: 'HS256', issuer: f.config.JWT_ISSUER, audience: f.config.JWT_AUDIENCE, expiresIn: 3600 },
  );
  assert.equal((await f.api('/stores', 'GET', undefined, undefined, malformed)).status, 401);
  const changed = await f.api('/auth/change-password', 'POST', {
    current_password: password,
    new_password: 'new-test-password-123',
  });
  assert.equal(changed.status, 200);
  assert.equal(changed.body.user.session_version, f.login.body.user.session_version + 1);
  assert.equal((await f.api('/stores')).status, 401);
  assert.equal((await f.api('/stores', 'GET', undefined, undefined, changed.body.token)).status, 200);
});
test('multi-store isolation, role limits, missing context and transactional session revalidation', async (t) => {
  const f = await fixture(t),
    u = await f.collaborator('cashier', ['productos.ver', 'pos.vender', 'caja.abrir_cerrar']);
  assert.equal(u.session.accessible_stores.length, 1);
  assert.equal((await f.api('/products', 'GET', undefined, undefined, u.token)).status, 403);
  assert.equal(
    (await f.api(`/stores/${f.other.id}/products`, 'GET', undefined, undefined, u.token)).status,
    403,
  );
  assert.equal(
    (await f.api(`/stores/${f.store.id}/products`, 'GET', undefined, f.other.id, u.token)).status,
    400,
  );
  assert.equal((await f.api('/products', 'GET', undefined, f.store.id, u.token)).status, 200);
  const reset = await f.api(
    `/users/${u.user.id}/reset-password`,
    'POST',
    { new_password: 'different-password-123' },
    f.store.id,
  );
  assert.equal(reset.status, 200);
  assert.equal((await f.api('/products', 'GET', undefined, f.store.id, u.token)).status, 401);
  const last = await f.api(`/users/${f.login.body.user.id}/status`, 'PATCH', { is_active: false });
  assert.equal(last.status, 409);
});
test('economist governance, protection and dynamic grants/assignment overrides', async (t) => {
  const f = await fixture(t),
    econ = await f.economist();
  assert.equal(
    (await f.api('/governance/economistas', 'POST', { username: 'second', full_name: 'Second', password }))
      .status,
    403,
  );
  assert.equal((await f.api(`/users/${econ.user.id}/status`, 'PATCH', { is_active: false })).status, 403);
  assert.equal(
    (await f.api(`/users/${econ.user.id}/reset-password`, 'POST', { new_password: password })).status,
    403,
  );
  assert.equal(
    (
      await f.api(
        `/stores/${f.store.id}/roles`,
        'POST',
        { name: 'bad', permission_keys: [] },
        f.store.id,
        econ.token,
      )
    ).status,
    403,
  );
  const manager = await f.collaborator('manager', [
    'tienda.gestionar_roles',
    'tienda.gestionar_usuarios',
    'productos.ver',
  ]);
  assert.equal(
    (
      await f.api(
        `/stores/${f.store.id}/roles`,
        'POST',
        { name: 'overgrant', permission_keys: ['pos.vender'] },
        f.store.id,
        manager.token,
      )
    ).status,
    403,
  );
  const update = await f.api(
    `/stores/${f.store.id}/assignments/${manager.assignment.id}`,
    'PATCH',
    { custom_pay_amount_cents: 12345, pay_frequency: 'SEMANAL' },
    f.store.id,
  );
  assert.equal(update.status, 200);
  const reset = await f.api(
    `/stores/${f.store.id}/assignments/${manager.assignment.id}`,
    'PATCH',
    { custom_pay_amount_cents: null, pay_frequency: null },
    f.store.id,
  );
  assert.equal(reset.status, 200);
  assert.equal(reset.body.custom_pay_amount_cents, null);
});
test('purchases weighted average, normalized operation hashes and transactional rollback', async (t) => {
  const f = await fixture(t),
    operation = randomUUID();
  let result = await f.purchase(2, 101, operation);
  assert.equal(result.status, 201, JSON.stringify(result.body));
  assert.equal((await f.purchase(2, 101, operation)).status, 200);
  assert.equal((await f.purchase(3, 101, operation)).status, 409);
  result = await f.purchase(2, 102);
  assert.equal(result.status, 201);
  assert.equal(result.body.movements[0].average_cost_cents, 102);
  assert.equal(await f.stock(), 4);
  const negative = await f.api(
    `/stores/${f.store.id}/inventory/adjustments`,
    'POST',
    { operation_id: randomUUID(), product_id: f.product.id, quantity_delta: -5, notes: 'Merma' },
    f.store.id,
  );
  assert.equal(negative.status, 409);
  assert.equal(await f.stock(), 4);
  const kardex = await f.api(
    `/stores/${f.store.id}/inventory/kardex?limit=1&offset=1`,
    'GET',
    undefined,
    f.store.id,
  );
  assert.equal(kardex.status, 200);
  assert.equal(kardex.body.total, 2);
  assert.equal(kardex.body.items.length, 1);
});
test('simultaneous drawers, mixed sale replays, immutable snapshots, void and exact cash reconciliation', async (t) => {
  const f = await fixture(t);
  assert.equal((await f.purchase(10, 800)).status, 201);
  const u = await f.collaborator('cashier', [
    'pos.vender',
    'caja.abrir_cerrar',
    'caja.registrar_gasto',
    'productos.ver',
  ]);
  const drawer = await f.create(
      `/stores/${f.store.id}/cash-sessions/open`,
      { opening_amount_cents: 10000 },
      f.store.id,
    ),
    own = await f.api(
      `/stores/${f.store.id}/cash-sessions/open`,
      'POST',
      { opening_amount_cents: 5000 },
      f.store.id,
      u.token,
    );
  assert.equal(own.status, 201);
  assert.equal(
    (
      await f.api(
        `/stores/${f.store.id}/cash-sessions/${drawer.id}/expenses`,
        'POST',
        { amount_cents: 1, category: 'x', description: 'x' },
        f.store.id,
        u.token,
      )
    ).status,
    403,
  );
  const saleBody = {
    operation_id: randomUUID(),
    payment_method: 'MIXTO',
    cash_session_id: drawer.id,
    cash_amount_cents: 1000,
    items: [{ product_id: f.product.id, quantity: 2 }],
  };
  const sales = await Promise.all([
    f.api(`/stores/${f.store.id}/sales`, 'POST', saleBody, f.store.id),
    f.api(`/stores/${f.store.id}/sales`, 'POST', saleBody, f.store.id),
  ]);
  assert.deepEqual(sales.map((s) => s.status).sort(), [200, 201]);
  const sale = sales[0]!.body;
  assert.equal(sale.total_cents, 3100);
  assert.equal(sale.total_cost_cents, 1600);
  assert.equal(await f.stock(), 8);
  await f.api(
    `/stores/${f.store.id}/products/${f.product.id}`,
    'PUT',
    { sale_price_cents: 2000 },
    f.store.id,
  );
  const replay = await f.api(`/stores/${f.store.id}/sales`, 'POST', saleBody, f.store.id);
  assert.deepEqual(replay.body, sale);
  assert.equal(
    (await f.api(`/stores/${f.store.id}/sales`, 'POST', { ...saleBody, cash_amount_cents: 999 }, f.store.id))
      .status,
    409,
  );
  const expense = await f.create(
    `/stores/${f.store.id}/cash-sessions/${drawer.id}/expenses`,
    { amount_cents: 200, category: 'Movilidad', description: 'Entrega' },
    f.store.id,
  );
  assert.equal(expense.amount_cents, 200);
  const voided = await f.api(
    `/stores/${f.store.id}/sales/${sale.id}/void`,
    'POST',
    { notes: 'Devolución' },
    f.store.id,
  );
  assert.equal(voided.status, 200, JSON.stringify(voided.body));
  assert.equal(voided.body.status, 'ANULADA');
  assert.equal(await f.stock(), 10);
  assert.equal(
    (await f.api(`/stores/${f.store.id}/sales/${sale.id}/void`, 'POST', {}, f.store.id)).status,
    200,
  );
  const closed = await f.api(
    `/stores/${f.store.id}/cash-sessions/${drawer.id}/close`,
    'POST',
    { declared_cash_cents: 9790 },
    f.store.id,
  );
  assert.equal(closed.status, 200);
  assert.equal(closed.body.expected_cash_cents, 9800);
  assert.equal(closed.body.difference_cents, -10);
  const current = await f.api(
    `/stores/${f.store.id}/cash-sessions/active`,
    'GET',
    undefined,
    f.store.id,
    u.token,
  );
  assert.equal(current.body.session.id, own.body.id);
});
test('staff payments and finance-redacted dashboards, accounting journal and closed periods', async (t) => {
  const f = await fixture(t);
  await f.purchase(3, 800);
  const u = await f.collaborator('reader', ['dashboard.operativo_tienda', 'personal.ver']);
  const body = {
    operation_id: randomUUID(),
    user_id: u.user.id,
    amount_cents: 1000,
    period_label: 'Semana 1',
    payment_method: 'MIXTO',
    cash_amount_cents: 200,
  };
  const paid = await f.create(`/stores/${f.store.id}/staff-payments`, body, f.store.id);
  assert.equal(paid.amount_cents, 1000);
  assert.equal((await f.api(`/stores/${f.store.id}/staff-payments`, 'POST', body, f.store.id)).status, 200);
  const operational = await f.api(`/stores/${f.store.id}/dashboard`, 'GET', undefined, f.store.id, u.token);
  assert.equal(operational.status, 200);
  assert.equal(operational.body.cogs_cents, undefined);
  assert.equal(operational.body.inventory_valuation_cents, undefined);
  const global = await f.api('/accounting/global-dashboard');
  assert.equal(global.status, 200, JSON.stringify(global.body));
  assert.equal(global.body.by_store.length, 2);
  assert.equal(global.body.staff_payments_cents, 1000);
  assert.equal(
    (await f.api('/accounting/adjustments', 'POST', { store_id: f.store.id, description: 'x', lines: [] }))
      .status,
    403,
  );
  const econ = await f.economist(),
    adjustment = {
      operation_id: randomUUID(),
      store_id: f.store.id,
      description: 'Regularización',
      lines: [
        { account_code: '101', account_name: 'Caja', debit_cents: 100 },
        { account_code: '104', account_name: 'Banco', credit_cents: 100 },
      ],
    };
  const entry = await f.api('/accounting/adjustments', 'POST', adjustment, undefined, econ.token);
  assert.equal(entry.status, 201, JSON.stringify(entry.body));
  assert.equal(
    (await f.api('/accounting/adjustments', 'POST', adjustment, undefined, econ.token)).status,
    200,
  );
  const journal = await f.api('/accounting/journal');
  assert.equal(journal.status, 200);
  assert.ok(journal.body.items.some((e: any) => e.id === entry.body.id && e.lines.length === 2));
  const month = new Intl.DateTimeFormat('en-CA', {
    timeZone: 'America/Lima',
    year: 'numeric',
    month: '2-digit',
  }).format(new Date());
  const year_month = entry.body.entry_date.slice(0, 7);
  const close = await f.api(
    '/accounting/periods/close',
    'POST',
    { store_id: f.store.id, year_month },
    undefined,
    econ.token,
  );
  assert.equal(close.status, 200, JSON.stringify(close.body));
  assert.equal((await f.purchase(1, 1)).status, 409);
  assert.equal((await f.api('/accounting/periods', 'GET', undefined, undefined, econ.token)).status, 200);
});
test('private images use real decoding, multipart field validation and public allowlists', async (t) => {
  const f = await fixture(t),
    png = await sharp({ create: { width: 3, height: 3, channels: 4, background: '#00f' } })
      .png()
      .toBuffer();
  const upload = await fetch(f.root + `/api/v2/products/${f.product.id}/image`, {
    method: 'POST',
    headers: { Authorization: `Bearer ${f.token}`, 'X-Store-Id': f.store.id, 'Content-Type': 'image/png' },
    body: new Uint8Array(png),
  });
  assert.equal(upload.status, 200, await upload.clone().text());
  const image = await fetch(f.root + `/api/v2/products/${f.product.id}/image`, {
    headers: { Authorization: `Bearer ${f.token}`, 'X-Store-Id': f.store.id },
  });
  assert.equal(image.status, 200);
  assert.equal(image.headers.get('content-type'), 'image/png');
  assert.equal((await fetch(f.root + `/api/v2/products/${f.product.id}/image`)).status, 401);
  const form = new FormData();
  form.append('foto', new Blob([new Uint8Array(png)], { type: 'image/png' }), 'a.png');
  assert.equal(
    (
      await fetch(f.root + `/api/v2/products/${f.product.id}/image`, {
        method: 'POST',
        headers: { Authorization: `Bearer ${f.token}` },
        body: form,
      })
    ).status,
    400,
  );
  const catalog = await f.call(`/api/public/v1/stores/${f.store.id}/products`);
  assert.equal(catalog.status, 200);
  const product = catalog.body.items[0];
  assert.equal(product.product_id, f.product.id);
  for (const key of ['average_cost_cents', 'min_stock', 'image_path', 'store_id'])
    assert.equal(product[key], undefined);
  const publicImage = await fetch(f.root + `/api/public/v1/products/${f.product.id}/image`);
  assert.equal(publicImage.status, 200);
  assert.equal(publicImage.headers.get('cache-control'), 'no-store');
});
test('checkout has no stock effects, tracking protects customer data, webhook is atomic and replay-safe', async (t) => {
  const f = await fixture(t);
  await f.purchase(4, 800);
  const ref = randomUUID(),
    order = await f.order(ref, 2);
  assert.equal(await f.stock(), 4);
  const replay = await f.call(`/api/public/v1/stores/${f.store.id}/orders`, 'POST', {
    client_order_ref: ref,
    customer_name: ' Cliente ',
    customer_phone: '999123456',
    payment_provider: 'YAPE',
    items: [
      { product_id: f.product.id, quantity: 1 },
      { product_id: f.product.id, quantity: 1 },
    ],
  });
  assert.equal(replay.status, 200);
  assert.equal(replay.body.id, order.id);
  assert.equal((await f.call(`/api/public/v1/orders/${order.order_code}?phone=000000000`)).status, 404);
  const lookup = await f.call(`/api/public/v1/orders/${order.order_code}?phone=999123456`);
  assert.equal(lookup.status, 200);
  for (const key of ['customer_name', 'customer_phone', 'external_payment_ref', 'sale_id'])
    assert.equal(lookup.body[key], undefined);
  assert.equal((await f.pay(order, randomUUID(), order.total_cents, 'invalid')).status, 401);
  assert.equal(await f.stock(), 4);
  const reference = randomUUID(),
    paid = await f.pay(order, reference);
  assert.equal(paid.status, 200, JSON.stringify(paid.body));
  assert.equal(paid.body.status, 'PAGADO_RESERVADO');
  assert.equal(await f.stock(), 2);
  assert.equal((await f.pay(order, reference)).status, 200);
  assert.equal(await f.stock(), 2);
  const internal = await f.api(`/stores/${f.store.id}/web-orders`, 'GET', undefined, f.store.id),
    row = internal.body.items[0];
  assert.ok(row.sale_id);
  assert.equal(row.client_order_hash, undefined);
  assert.equal(
    (
      await f.api(
        `/stores/${f.store.id}/web-orders/${order.id}/status`,
        'POST',
        { status: 'LISTO_RECOJO' },
        f.store.id,
      )
    ).status,
    200,
  );
  assert.equal(
    (
      await f.api(
        `/stores/${f.store.id}/web-orders/${order.id}/status`,
        'POST',
        { status: 'ENTREGADO' },
        f.store.id,
      )
    ).status,
    200,
  );
  assert.equal(
    (await f.api(`/stores/${f.store.id}/sales/${row.sale_id}/void`, 'POST', {}, f.store.id)).status,
    200,
  );
  assert.equal(await f.stock(), 4);
  assert.equal((await f.pay(order, reference)).body.status, 'CANCELADO');
});
test('payment rejections persist alerts without partial effects, including POS vs web contention', async (t) => {
  const f = await fixture(t);
  await f.purchase(1, 800);
  const order = await f.order(),
    wrong = await f.pay(order, randomUUID(), 1);
  assert.equal(wrong.status, 422);
  assert.equal(wrong.body.error.code, 'MONTO_INCORRECTO_AL_CONFIRMAR_PAGO_WEB');
  assert.equal(await f.stock(), 1);
  const pos = {
    operation_id: randomUUID(),
    payment_method: 'TARJETA',
    items: [{ product_id: f.product.id, quantity: 1 }],
  };
  const posResult = await f.api(`/stores/${f.store.id}/sales`, 'POST', pos, f.store.id);
  assert.equal(posResult.status, 201);
  const rejected = await f.pay(order);
  assert.equal(rejected.status, 409);
  assert.equal(rejected.body.error.code, 'SIN_STOCK_AL_CONFIRMAR_PAGO_WEB');
  assert.equal(await f.stock(), 0);
  assert.equal(await scalar(f.pool, "SELECT count(*) FROM sales WHERE channel='WEB'"), 0);
  assert.equal(
    await scalar(f.pool, "SELECT count(*) FROM audit_logs WHERE action='SIN_STOCK_AL_CONFIRMAR_PAGO_WEB'"),
    1,
  );
  await f.purchase(1, 800);
  const racing = await f.order();
  const results = await Promise.all([
    f.api(`/stores/${f.store.id}/sales`, 'POST', { ...pos, operation_id: randomUUID() }, f.store.id),
    f.pay(racing),
  ]);
  assert.equal(results.filter((r) => r.status === 409).length, 1);
  assert.equal(await f.stock(), 0);
});
test('manual web payment shares idempotency, pending cancellation and expiry remain nonfinancial', async (t) => {
  const f = await fixture(t);
  await f.purchase(2, 800);
  const order = await f.order(),
    body = { operation_id: randomUUID(), external_payment_ref: randomUUID(), payment_method: 'YAPE_PLIN' };
  const paid = await f.api(
    `/stores/${f.store.id}/web-orders/${order.id}/confirm-payment`,
    'POST',
    body,
    f.store.id,
  );
  assert.equal(paid.status, 200, JSON.stringify(paid.body));
  assert.deepEqual(
    (await f.api(`/stores/${f.store.id}/web-orders/${order.id}/confirm-payment`, 'POST', body, f.store.id))
      .body,
    paid.body,
  );
  assert.equal(await f.stock(), 1);
  const other = await f.order();
  assert.equal(
    (
      await f.api(
        `/stores/${f.store.id}/web-orders/${other.id}/status`,
        'POST',
        { status: 'CANCELADO' },
        f.store.id,
      )
    ).status,
    200,
  );
  assert.equal((await f.pay(other)).status, 409);
  assert.equal(
    (await f.api(`/stores/${f.store.id}/web-orders/expire-stale`, 'POST', {}, f.store.id)).status,
    200,
  );
});
test('CORS channels are separate, real socket IP limits ignore forwarded headers, numeric overflow is explicit', async (t) => {
  const f = await fixture(t);
  const s = createApp({ ...f.config, PUBLIC_RATE_LIMIT_PER_MINUTE: 1 }, f.pool).listen(0, '127.0.0.1');
  f.servers.push(s);
  await once(s, 'listening');
  const address = s.address();
  assert.ok(address && typeof address !== 'string');
  const url = `http://127.0.0.1:${address.port}`;
  const first = await fetch(url + '/api/public/v1/stores', {
    headers: { Origin: 'https://shop.example', 'X-Forwarded-For': '1.1.1.1' },
  });
  assert.equal(first.status, 200);
  assert.equal(first.headers.get('access-control-allow-origin'), 'https://shop.example');
  const second = await fetch(url + '/api/public/v1/stores', {
    headers: { Origin: 'https://shop.example', 'X-Forwarded-For': '2.2.2.2' },
  });
  assert.equal(second.status, 429);
  assert.equal(second.headers.get('retry-after'), '60');
  assert.equal(second.headers.get('access-control-allow-origin'), 'https://shop.example');
  const preflight = await fetch(url + '/api/public/v1/webhooks/payment-confirmed', {
    method: 'OPTIONS',
    headers: {
      Origin: 'https://shop.example',
      'Access-Control-Request-Method': 'POST',
      'Access-Control-Request-Headers': 'X-Webhook-Secret',
    },
  });
  assert.equal(preflight.headers.get('access-control-allow-headers'), 'Content-Type');
  assert.equal(
    (
      await f.call('/api/v2/stores', 'GET', undefined, f.token, undefined, { Origin: 'https://shop.example' })
    ).headers.get('access-control-allow-origin'),
    null,
  );
  const fraction = await fetch(f.root + `/api/v2/stores/${f.store.id}/cash-sessions/open`, {
    method: 'POST',
    headers: { Authorization: `Bearer ${f.token}`, 'Content-Type': 'application/json' },
    body: '{"opening_amount_cents":1.00000000000000001}',
  });
  assert.equal(fraction.status, 400);
  await f.pool.query(
    'UPDATE store_products SET sale_price_cents=9007199254740992 WHERE store_id=$1 AND product_id=$2',
    [f.store.id, f.product.id],
  );
  const overflow = await f.api(`/stores/${f.store.id}/products`, 'GET', undefined, f.store.id);
  assert.equal(overflow.status, 500);
  assert.equal(overflow.body.error.code, 'unsafe_integer');
});

test('session revocation between middleware and the transaction prevents all sale effects', async (t) => {
  const f = await fixture(t);
  await f.purchase(2, 100);
  const user = await f.collaborator('blocked', ['pos.vender']);
  const blocker = await f.pool.connect();
  await blocker.query('BEGIN');
  await blocker.query('SELECT pg_advisory_xact_lock(72026001)');
  try {
    const pending = f.api(
      `/stores/${f.store.id}/sales`,
      'POST',
      {
        operation_id: randomUUID(),
        payment_method: 'TARJETA',
        items: [{ product_id: f.product.id, quantity: 1 }],
      },
      f.store.id,
      user.token,
    );
    let waiting = false;
    for (let i = 0; i < 100; i++) {
      waiting = await scalar<boolean>(
        f.pool,
        "SELECT EXISTS(SELECT 1 FROM pg_stat_activity WHERE pid<>pg_backend_pid() AND wait_event='advisory' AND query LIKE '%pg_advisory_xact_lock(72026001)%')",
      );
      if (waiting) break;
      await new Promise((resolve) => setTimeout(resolve, 10));
    }
    assert.ok(waiting, 'HTTP writer should be waiting after middleware authentication');
    await f.pool.query('UPDATE users SET is_active=false WHERE id=$1', [user.user.id]);
    await blocker.query('COMMIT');
    const result = await pending;
    assert.equal(result.status, 401);
    assert.equal(await f.stock(), 2);
    assert.equal(await scalar(f.pool, 'SELECT count(*) FROM sales'), 0);
  } finally {
    await blocker.query('ROLLBACK');
    blocker.release();
  }
});
test('expired payment and expire-stale persist lifecycle changes and alerts without sales', async (t) => {
  const f = await fixture(t);
  await f.purchase(3, 100);
  const original = await f.order();
  async function expired() {
    const id = randomUUID(),
      code = 'WEB-' + randomUUID().replaceAll('-', '').slice(0, 26);
    await f.pool.query(
      "INSERT INTO web_orders(id,order_code,store_id,customer_name,customer_phone,payment_provider,total_cents,expires_at) SELECT $1,$2,store_id,customer_name,customer_phone,payment_provider,total_cents,clock_timestamp()-interval '1 minute' FROM web_orders WHERE id=$3",
      [id, code, original.id],
    );
    await f.pool.query(
      'INSERT INTO web_order_items(id,web_order_id,product_id,product_name_snapshot,quantity,unit_price_cents,subtotal_cents) SELECT $1,$2,product_id,product_name_snapshot,quantity,unit_price_cents,subtotal_cents FROM web_order_items WHERE web_order_id=$3',
      [randomUUID(), id, original.id],
    );
    return { ...original, id, order_code: code };
  }
  const first = await expired(),
    rejected = await f.pay(first);
  assert.equal(rejected.status, 409);
  assert.equal(rejected.body.error.code, 'PAGO_SOBRE_PEDIDO_EXPIRADO_O_CANCELADO');
  assert.equal(await scalar(f.pool, 'SELECT status FROM web_orders WHERE id=$1', [first.id]), 'EXPIRADO');
  const second = await expired(),
    sweep = await f.api(`/stores/${f.store.id}/web-orders/expire-stale`, 'POST', {}, f.store.id);
  assert.equal(sweep.status, 200);
  assert.equal(sweep.body.expired_count, 1);
  assert.equal(await scalar(f.pool, 'SELECT status FROM web_orders WHERE id=$1', [second.id]), 'EXPIRADO');
  assert.equal(await f.stock(), 3);
  assert.equal(await scalar(f.pool, 'SELECT count(*) FROM sales'), 0);
});
