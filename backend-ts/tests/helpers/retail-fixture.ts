import assert from 'node:assert/strict';
import type { TestContext } from 'node:test';
import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { mkdtemp, rm } from 'node:fs/promises';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import pg from 'pg';
import { createApp } from '../../src/app.js';
import { loadConfig } from '../../src/config/index.js';
import { createPool, one } from '../../src/db/index.js';
import { migrate } from '../../src/db/migrator.js';
import { bootstrap } from '../../src/services/auth.js';

export const password = 'test-v23-password';
export const pdf = Buffer.from(
  '%PDF-1.4\n1 0 obj\n<< /Type /Catalog >>\nendobj\ntrailer\n<< /Root 1 0 R >>\n%%EOF\n',
);
export function status(result: { status: number; body: any }, expected: number) {
  assert.equal(result.status, expected, JSON.stringify(result.body));
  return result.body;
}
export async function fixture(t: TestContext, names: [string, string] = ['Centro', 'Norte']) {
  assert.ok(process.env.TEST_DATABASE_URL, 'PostgreSQL real desechable requerido');
  const owner = new pg.Pool({ connectionString: process.env.TEST_DATABASE_URL });
  const schema = 'v23_' + randomUUID().replaceAll('-', '');
  await owner.query(`CREATE SCHEMA ${schema}`);
  const url = new URL(process.env.TEST_DATABASE_URL);
  url.searchParams.set('options', `-c search_path=${schema},public -c timezone=America/Lima`);
  const upload = await mkdtemp(join(tmpdir(), 'retail-v23-'));
  const config = loadConfig({
    DATABASE_URL: url.toString(),
    JWT_SECRET: randomUUID() + randomUUID(),
    PAYMENT_WEBHOOK_SECRET: randomUUID() + randomUUID(),
    BOOTSTRAP_ADMIN_USER: 'root',
    BOOTSTRAP_ADMIN_PASS: password,
    UPLOAD_DIR: upload,
  });
  const pool = createPool(config);
  t.after(async () => {
    await pool.end();
    await owner.query(`DROP SCHEMA ${schema} CASCADE`);
    await owner.end();
    await rm(upload, { recursive: true, force: true });
  });
  await migrate(pool);
  await bootstrap(pool, config);
  const server = createApp(config, pool).listen(0, '127.0.0.1');
  t.after(async () => {
    await new Promise<void>((resolve, reject) => server.close((err) => (err ? reject(err) : resolve())));
  });
  await once(server, 'listening');
  const address = server.address();
  assert.ok(address && typeof address !== 'string');
  const rootUrl = `http://127.0.0.1:${address.port}`;
  type Session = { token: string; elevation?: string; user?: any };
  async function request(path: string, method = 'GET', body?: unknown, session?: Session, store?: string) {
    const response = await fetch(rootUrl + path, {
      method,
      headers: {
        ...(session ? { Authorization: `Bearer ${session.token}` } : {}),
        ...(session?.elevation ? { 'X-Elevation-Token': session.elevation } : {}),
        ...(store ? { 'X-Store-Id': store } : {}),
        ...(body !== undefined && !(body instanceof FormData) ? { 'Content-Type': 'application/json' } : {}),
      },
      body: body === undefined ? undefined : body instanceof FormData ? body : JSON.stringify(body),
    });
    const text = await response.text();
    let parsed: any;
    try {
      parsed = JSON.parse(text);
    } catch {
      parsed = text;
    }
    return { status: response.status, body: parsed, headers: response.headers };
  }
  const api = (path: string, method = 'GET', body?: unknown, session?: Session, store?: string) =>
    request('/api/v2' + path, method, body, session, store);
  async function login(username: string): Promise<Session> {
    const body = status(await api('/auth/login', 'POST', { username, password }), 200);
    if (body.user.system_role === 'SUPER_ADMIN')
      body.elevation = status(
        await api('/auth/verify-elevation', 'POST', { password }, body),
        200,
      ).elevation_token;
    return body;
  }
  const root = await login('root');
  const create = async (path: string, body: unknown) => status(await api(path, 'POST', body, root), 201);
  const store = await create('/stores', { code: 'V23', name: names[0], receipt_series: 'B123' });
  const other = await create('/stores', { code: 'V23B', name: names[1], receipt_series: 'B124' });
  const base = `/stores/${store.id}`;
  async function collaborator(screens: string[], permission_keys: string[] = [], branch = store.id) {
    const username = 'u' + randomUUID().slice(0, 8);
    const user = await create('/users', { username, full_name: username, password });
    const role = await create(`/stores/${branch}/roles`, { name: username, screens, permission_keys });
    await create(`/stores/${branch}/assignments`, { user_id: user.id, role_id: role.id });
    return { ...(await login(username)), role };
  }
  async function expense(
    input: Record<string, unknown>,
    session = root,
    bytes: Buffer | null = pdf,
    mime = 'application/pdf',
    branch = store.id,
    field = 'receipt',
  ) {
    const form = new FormData();
    for (const [key, value] of Object.entries(input))
      form.append(key, typeof value === 'string' ? value : JSON.stringify(value));
    if (bytes) form.append(field, new Blob([new Uint8Array(bytes)], { type: mime }), 'untrusted-name.pdf');
    return api(`/stores/${branch}/expenses`, 'POST', form, session);
  }
  const local = (id: string, branch = store.id) =>
    one(pool, 'SELECT * FROM store_products WHERE store_id=$1 AND product_id=$2', [branch, id]);
  const fullInput = (overrides: Record<string, unknown> = {}) => ({
    operation_id: randomUUID(),
    barcode: randomUUID(),
    name: '  Café con leche  ',
    brand: 'Marca Uno',
    description: 'Conservar Así\nSegunda línea',
    purchase_price_cents: 101,
    sale_price_cents: 251,
    initial_stock: 3,
    min_stock: 1,
    ...overrides,
  });
  const operational = (overrides: Record<string, unknown> = {}) => ({
    operation_id: randomUUID(),
    expense_type: 'GASTO_OPERATIVO',
    category: 'Limpieza',
    description: 'Material de limpieza',
    total_cents: '250',
    payment_source: 'ADMINISTRACION',
    ...overrides,
  });
  return {
    pool,
    upload,
    root,
    rootUrl,
    api,
    request,
    create,
    login,
    store,
    other,
    base,
    collaborator,
    expense,
    local,
    fullInput,
    operational,
  };
}
