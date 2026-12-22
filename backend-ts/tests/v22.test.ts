import test, { type TestContext } from 'node:test';
import assert from 'node:assert/strict';
import { randomUUID, generateKeyPairSync, createHash } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import { once } from 'node:events';
import jwt from 'jsonwebtoken';
import pg from 'pg';
import { createLocalJWKSet } from 'jose';
import { createApp } from '../src/app.js';
import { createPool, scalar, rows } from '../src/db/index.js';
import { migrate } from '../src/db/migrator.js';
import { bootstrap } from '../src/services/auth.js';
import { createGoogleVerifier } from '../src/services/google.js';
import { loadConfig } from '../src/config/index.js';
import { GLOBAL_SCREENS } from '../src/domain/screens.js';
import { password as passwordSchema } from '../src/utils/validation.js';

const password = '12345678';
const keys = generateKeyPairSync('rsa', { modulusLength: 2048 });
const jwks = createLocalJWKSet({
  keys: [{ ...keys.publicKey.export({ format: 'jwk' }), kid: 'test', alg: 'RS256' }],
});
const idToken = (sub: string, overrides: Record<string, unknown> = {}) =>
  jwt.sign(
    {
      sub,
      email: `${sub}@gmail.com`,
      email_verified: true,
      iss: 'https://accounts.google.com',
      aud: 'test-client',
      exp: Math.floor(Date.now() / 1000) + 600,
      ...overrides,
    },
    keys.privateKey,
    { algorithm: 'RS256', keyid: 'test' },
  );

test('v2.2 upgrades populated 0001–0004 databases without changing hashes, identities or legacy finance access', async (t) => {
  assert.ok(process.env.TEST_DATABASE_URL);
  const owner = new pg.Pool({ connectionString: process.env.TEST_DATABASE_URL });
  const schema = 'upgrade_' + randomUUID().replaceAll('-', '');
  await owner.query(`CREATE SCHEMA ${schema}`);
  const url = new URL(process.env.TEST_DATABASE_URL);
  url.searchParams.set('options', `-c search_path=${schema},public -c timezone=America/Lima`);
  const pool = new pg.Pool({ connectionString: url.toString() });
  t.after(async () => {
    await pool.end();
    await owner.query(`DROP SCHEMA ${schema} CASCADE`);
    await owner.end();
  });
  await pool.query(
    'CREATE TABLE erp_ts_migrations(version BIGINT PRIMARY KEY,checksum VARCHAR(64) NOT NULL,applied_at TIMESTAMPTZ NOT NULL DEFAULT now())',
  );
  const files = [
    '0001_init_erp_v2.sql',
    '0002_operational_indexes.sql',
    '0003_web_orders_lifecycle.sql',
    '0004_governance_and_single_store.sql',
  ];
  for (const [index, file] of files.entries()) {
    const bytes = await readFile(new URL('../migrations/' + file, import.meta.url));
    await pool.query(bytes.toString('utf8'));
    await pool.query('INSERT INTO erp_ts_migrations(version,checksum) VALUES($1,$2)', [
      index + 1,
      createHash('sha256').update(bytes).digest('hex'),
    ]);
  }
  const founder = randomUUID(),
    legacy = randomUUID();
  await pool.query(
    "INSERT INTO users(id,username,full_name,password_hash,system_role) VALUES($1,'founder','Fundador','legacy-founder-hash','SUPER_ADMIN')",
    [founder],
  );
  const tx = await pool.connect();
  try {
    await tx.query('BEGIN');
    await tx.query("SELECT set_config('app.actor_user_id',$1,true)", [founder]);
    await tx.query(
      "INSERT INTO users(id,username,full_name,password_hash,system_role) VALUES($1,'legacy','Economista anterior','legacy-economist-hash','ECONOMISTA')",
      [legacy],
    );
    await tx.query('COMMIT');
  } finally {
    tx.release();
  }
  await migrate(pool);
  assert.equal(await scalar(pool, 'SELECT count(*) FROM erp_ts_migrations'), 10);
  assert.equal(await scalar(pool, 'SELECT count(*) FROM users'), 2);
  const users = await rows(
    pool,
    'SELECT id,username,password_hash,is_root_admin,global_screens FROM users ORDER BY username',
  );
  assert.equal(users[0]!.id, founder);
  assert.equal(users[0]!.is_root_admin, true);
  assert.deepEqual(users[0]!.global_screens, GLOBAL_SCREENS);
  assert.equal(users[0]!.password_hash, 'legacy-founder-hash');
  assert.deepEqual(users[1]!.global_screens, ['finanzas_globales']);
  assert.equal(users[1]!.password_hash, 'legacy-economist-hash');
  await migrate(pool);
  await pool.query("UPDATE erp_ts_migrations SET checksum=repeat('0',64) WHERE version=5");
  await assert.rejects(migrate(pool), /Checksum.*0005/);
});

async function fixture(t: TestContext, google = true) {
  assert.ok(process.env.TEST_DATABASE_URL, 'TEST_DATABASE_URL obligatorio: PostgreSQL real desechable');
  const owner = new pg.Pool({ connectionString: process.env.TEST_DATABASE_URL });
  const schema = 'v22_' + randomUUID().replaceAll('-', '');
  await owner.query(`CREATE SCHEMA ${schema}`);
  const url = new URL(process.env.TEST_DATABASE_URL);
  url.searchParams.set('options', `-c search_path=${schema},public`);
  const config = loadConfig({
    DATABASE_URL: url.toString(),
    JWT_SECRET: 'test-secret-'.repeat(4),
    PAYMENT_WEBHOOK_SECRET: 'hook-secret-'.repeat(4),
    BOOTSTRAP_ADMIN_USER: 'root',
    BOOTSTRAP_ADMIN_PASS: password,
    ...(google ? { GOOGLE_CLIENT_ID: 'test-client' } : {}),
  });
  const pool = createPool(config);
  await migrate(pool);
  await bootstrap(pool, config);
  const server = createApp(config, pool, { googleKeys: jwks }).listen(0, '127.0.0.1');
  await once(server, 'listening');
  const address = server.address();
  assert.ok(address && typeof address !== 'string');
  const port = address.port;
  t.after(async () => {
    await new Promise<void>((resolve, reject) =>
      server.close((error) => (error ? reject(error) : resolve())),
    );
    await pool.end();
    await owner.query(`DROP SCHEMA ${schema} CASCADE`);
    await owner.end();
  });
  async function call(path: string, method = 'GET', body?: unknown, token?: string, elevation?: string) {
    const response = await fetch(`http://127.0.0.1:${port}/api/v2${path}`, {
      method,
      headers: {
        'Content-Type': 'application/json',
        ...(token ? { Authorization: `Bearer ${token}` } : {}),
        ...(elevation ? { 'X-Elevation-Token': elevation } : {}),
      },
      ...(body === undefined ? {} : { body: JSON.stringify(body) }),
    });
    return { status: response.status, body: (await response.json()) as any };
  }
  async function login(username = 'root', pass = password) {
    const result = await call('/auth/login', 'POST', { username, password: pass });
    assert.equal(result.status, 200, JSON.stringify(result.body));
    const proof = await call('/auth/verify-elevation', 'POST', { password: pass }, result.body.token);
    return { ...result.body, elevation: proof.body.elevation_token };
  }
  const root = await login();
  const api = (path: string, method = 'GET', body?: unknown) =>
    call(path, method, body, root.token, root.elevation);
  async function create(path: string, body: unknown) {
    const result = await api(path, 'POST', body);
    assert.equal(result.status, 201, JSON.stringify(result.body));
    return result.body;
  }
  return { pool, config, call, login, root, api, create };
}

test('v2.2 clean bootstrap and immutable founder are enforced by API and PostgreSQL', async (t) => {
  const f = await fixture(t);
  assert.equal(await scalar(f.pool, 'SELECT count(*) FROM users'), 1);
  for (const table of ['stores', 'products', 'sales', 'global_admin_roles'])
    assert.equal(await scalar(f.pool, `SELECT count(*) FROM ${table}`), 0);
  assert.equal(f.root.user.is_root_admin, true);
  assert.deepEqual(f.root.user.global_screens, GLOBAL_SCREENS);
  assert.equal(f.root.user.has_google_linked, false);
  assert.equal(f.root.user.google_email, null);
  await bootstrap(f.pool, f.config);
  assert.equal(await scalar(f.pool, 'SELECT count(*) FROM users'), 1);
  const peer = await f.create('/users', {
    username: 'peer',
    full_name: 'Par',
    password,
    system_role: 'SUPER_ADMIN',
  });
  const logged = await f.login(peer.username);
  for (const actor of [f.root, logged]) {
    for (const [path, method, body] of [
      [`/users/${f.root.user.id}/status`, 'PATCH', { is_active: false }],
      [`/users/${f.root.user.id}`, 'DELETE', undefined],
      [`/users/${f.root.user.id}`, 'PATCH', { global_screens: ['usuarios'] }],
      [`/users/${f.root.user.id}`, 'PATCH', { system_role: 'NONE' }],
    ] as const)
      assert.equal((await f.call(path, method, body, actor.token, actor.elevation)).status, 409);
  }
  for (const sql of [
    'DELETE FROM users WHERE is_root_admin',
    'UPDATE users SET is_root_admin=false WHERE is_root_admin',
    "UPDATE users SET global_screens='[]' WHERE is_root_admin",
    'UPDATE users SET is_active=false WHERE is_root_admin',
  ])
    await assert.rejects(f.pool.query(sql), /Principal/);
  assert.equal((await f.api(`/users/${peer.id}/status`, 'PATCH', { is_active: false })).status, 200);
  assert.equal((await f.call('/auth/me', 'GET', undefined, logged.token)).status, 401);
  assert.equal((await f.api(`/users/${peer.id}/status`, 'PATCH', { is_active: true })).status, 200);
});

test('v2.2 global role CRUD requires elevation; screens restrict routes, refresh grants and fail closed on deletion', async (t) => {
  const f = await fixture(t);
  assert.equal((await f.call('/global-roles', 'GET', undefined, f.root.token)).status, 403);
  const role = await f.create('/global-roles', { name: 'Finanzas', screens: ['finanzas_globales'] });
  const user = await f.create('/users', {
    username: 'finance',
    full_name: 'Finanzas',
    password,
    system_role: 'SUPER_ADMIN',
    global_role_id: role.id,
  });
  let finance = await f.login(user.username);
  assert.deepEqual(finance.user.global_screens, ['finanzas_globales']);
  for (const path of ['/accounting/global-dashboard', '/accounting/journal', '/accounting/periods'])
    assert.equal((await f.call(path, 'GET', undefined, finance.token)).status, 200);
  for (const path of ['/users', '/stores', '/products', '/admin/audit-feed', '/global-roles'])
    assert.equal((await f.call(path, 'GET', undefined, finance.token, finance.elevation)).status, 403);
  assert.equal(
    (await f.api('/global-roles/' + role.id, 'PATCH', { name: 'Auditor', screens: ['auditoria'] })).status,
    200,
  );
  assert.equal((await f.call('/auth/me', 'GET', undefined, finance.token)).status, 401);
  finance = await f.login(user.username);
  assert.equal((await f.call('/admin/audit-feed', 'GET', undefined, finance.token)).status, 200);
  assert.equal((await f.call('/accounting/global-dashboard', 'GET', undefined, finance.token)).status, 403);
  assert.equal((await f.api('/global-roles/' + role.id, 'DELETE')).status, 200);
  finance = await f.login(user.username);
  assert.deepEqual(finance.user.global_screens, []);
  assert.equal(finance.user.global_role_id, null);
  assert.equal((await f.api('/users/' + user.id, 'PATCH', { global_screens: GLOBAL_SCREENS })).status, 200);
  assert.deepEqual((await f.login(user.username)).user.global_screens, GLOBAL_SCREENS);
  const direct = await f.create('/global-roles', { name: 'Asignable', screens: ['usuarios'] });
  assert.equal((await f.api('/users/' + user.id, 'PATCH', { global_role_id: direct.id })).status, 200);
  assert.equal(
    (await f.api('/users/' + user.id, 'PATCH', { global_role_id: null, global_screens: [] })).status,
    200,
  );
  assert.deepEqual((await f.login(user.username)).user.global_screens, []);
  assert.equal((await f.api('/global-roles', 'POST', { name: 'Inválido', screens: ['bogus'] })).status, 400);
  assert.equal(
    (await f.api('/global-roles', 'POST', { name: 'Duplicado', screens: ['usuarios', 'usuarios'] })).status,
    400,
  );
  assert.equal((await f.api('/global-roles', 'GET')).body.items.length, 1);
});

test('v2.2 explicit local finance screens and global price propagation preserve cents and branch isolation', async (t) => {
  const f = await fixture(t);
  const a = await f.create('/stores', { code: 'A', name: 'A', receipt_series: 'A001' });
  const b = await f.create('/stores', { code: 'B', name: 'B', receipt_series: 'B001' });
  const p = await f.create('/products', { sku: 'P', barcode: 'TEST-P', name: 'Producto' });
  for (const store of [a, b])
    assert.equal(
      (await f.api(`/stores/${store.id}/products/${p.id}`, 'PUT', { sale_price_cents: 100 })).status,
      200,
    );
  const price = await f.api(`/products/${p.id}/global-price`, 'PATCH', { price_cents: 12345 });
  assert.equal(price.status, 200);
  assert.equal(price.body.updated_stores, 2);
  assert.deepEqual(
    (await rows(f.pool, 'SELECT sale_price_cents FROM store_products ORDER BY store_id')).map(
      (r) => r.sale_price_cents,
    ),
    [12345, 12345],
  );
  assert.equal(
    (await f.call(`/products/${p.id}/global-price`, 'PATCH', { price_cents: 1 }, f.root.token)).status,
    403,
  );
  for (const value of [1.2, -1, Number.MAX_SAFE_INTEGER + 1])
    assert.equal(
      (await f.api(`/products/${p.id}/global-price`, 'PATCH', { price_cents: value })).status,
      400,
    );
  const role = await f.create(`/stores/${a.id}/roles`, {
    name: 'Finanzas tienda',
    screens: ['finanzas_tienda'],
  });
  assert.deepEqual(role.screens, ['finanzas_tienda']);
  const user = await f.create('/users', { username: 'local', full_name: 'Local', password });
  await f.create(`/stores/${a.id}/assignments`, { user_id: user.id, role_id: role.id });
  const local = await f.login(user.username);
  const dashboard = await f.call(`/stores/${a.id}/dashboard`, 'GET', undefined, local.token);
  assert.equal(dashboard.status, 200);
  for (const field of [
    'net_sales_cents',
    'cogs_cents',
    'gross_profit_cents',
    'net_profit_cents',
    'inventory_valuation_cents',
  ])
    assert.equal(dashboard.body[field], 0, field);
  assert.equal((await f.call(`/stores/${b.id}/dashboard`, 'GET', undefined, local.token)).status, 403);
  assert.equal((await f.call('/accounting/global-dashboard', 'GET', undefined, local.token)).status, 403);
  assert.equal((await f.api(`/stores/${a.id}/roles/${role.id}`, 'PATCH', { screens: [] })).status, 200);
  assert.equal((await f.call(`/stores/${a.id}/dashboard`, 'GET', undefined, local.token)).status, 403);
});

test('v2.2 Google signatures, audience, issuer, expiry and verified email are checked', async () => {
  const config = loadConfig({
    DATABASE_URL: 'unused',
    JWT_SECRET: 'x'.repeat(32),
    PAYMENT_WEBHOOK_SECRET: 'y'.repeat(32),
    GOOGLE_CLIENT_ID: 'test-client',
  });
  const verify = createGoogleVerifier(config, jwks);
  assert.deepEqual(await verify(idToken('subject')), { sub: 'subject', email: 'subject@gmail.com' });
  for (const overrides of [
    { aud: 'other' },
    { iss: 'https://evil.example' },
    { email_verified: false },
    { sub: '' },
    { azp: 'other' },
  ])
    await assert.rejects(verify(idToken('subject', overrides)), /inválido/);
  await assert.rejects(verify(idToken('subject', { exp: Math.floor(Date.now() / 1000) - 1 })), /expiró/);
  const parts = idToken('subject').split('.');
  parts[1] = Buffer.from(JSON.stringify({ sub: 'forged' })).toString('base64url');
  await assert.rejects(verify(parts.join('.')), /inválido/);
  await assert.rejects(verify(jwt.sign({ sub: 'fake' }, 'forged-secret')), /inválido/);
  await assert.rejects(
    createGoogleVerifier({ ...config, GOOGLE_CLIENT_ID: undefined }, jwks)(idToken('subject')),
    /GOOGLE_CLIENT_ID/,
  );
});

test('v2.2 Google link, persistent login, password recovery and admin revocation use real database sessions', async (t) => {
  const f = await fixture(t);
  const user = await f.create('/users', { username: 'google-user', full_name: 'Google User', password });
  const plain = await f.login(user.username);
  const google = idToken('linked');
  assert.equal((await f.call('/auth/google/login', 'POST', { id_token: google })).status, 401);
  assert.equal((await f.call('/auth/google/link', 'POST', { id_token: google }, plain.token)).status, 200);
  const logged = await f.call('/auth/google/login', 'POST', { id_token: google });
  assert.equal(logged.status, 200);
  assert.equal(logged.body.expires_in, 604800);
  assert.equal(logged.body.user.id, user.id);
  assert.equal(logged.body.user.has_google_linked, true);
  const claims = jwt.decode(logged.body.token) as jwt.JwtPayload;
  assert.equal(claims.exp! - claims.iat!, 604800);
  const me = await f.call('/auth/me', 'GET', undefined, logged.body.token);
  assert.equal(me.body.user.google_email, 'linked@gmail.com');
  const directory = (await f.api('/users')).body.items.find((u: any) => u.id === user.id);
  assert.equal(directory.has_google_linked, true);
  assert.equal(directory.google_email, 'linked@gmail.com');
  assert.equal(directory.google_sub, undefined);
  assert.equal((await f.call('/auth/google/link', 'POST', { id_token: google }, f.root.token)).status, 409);
  assert.equal(
    (await f.call('/auth/google/recover-password', 'POST', { id_token: google, new_password: '1234567' }))
      .status,
    400,
  );
  const version = await scalar(f.pool, 'SELECT session_version FROM users WHERE id=$1', [user.id]);
  assert.equal(
    (await f.call('/auth/google/recover-password', 'POST', { id_token: google, new_password: 'abcdefgh' }))
      .status,
    200,
  );
  assert.equal(await scalar(f.pool, 'SELECT session_version FROM users WHERE id=$1', [user.id]), version + 1);
  assert.match(
    await scalar(f.pool, 'SELECT password_hash FROM users WHERE id=$1', [user.id]),
    /^\$argon2id\$/,
  );
  assert.equal((await f.call('/auth/me', 'GET', undefined, logged.body.token)).status, 401);
  assert.equal((await f.call('/auth/login', 'POST', { username: user.username, password })).status, 401);
  const recovered = await f.login(user.username, 'abcdefgh');
  assert.equal(
    (await f.call(`/users/${user.id}/google-link`, 'DELETE', undefined, f.root.token)).status,
    403,
  );
  assert.equal((await f.api(`/users/${user.id}/google-link`, 'DELETE')).status, 200);
  assert.equal((await f.call('/auth/google/login', 'POST', { id_token: google })).status, 401);
  assert.equal(
    (await f.call('/auth/google/recover-password', 'POST', { id_token: google, new_password: password }))
      .status,
    401,
  );
  const relogged = await f.login(user.username, 'abcdefgh');
  assert.equal((await f.call('/auth/google/link', 'POST', { id_token: google }, relogged.token)).status, 200);
  const relinked = await f.login(user.username, 'abcdefgh');
  assert.equal((await f.call('/auth/google/link', 'DELETE', undefined, relinked.token)).status, 200);
  assert.equal((await f.call('/auth/google/login', 'POST', { id_token: google })).status, 401);
  assert.equal((await f.call('/auth/me', 'GET', undefined, recovered.token)).status, 401);
  const active = await f.login(user.username, 'abcdefgh');
  assert.equal((await f.call('/auth/google/link', 'POST', { id_token: google }, active.token)).status, 200);
  assert.equal((await f.api(`/users/${user.id}/status`, 'PATCH', { is_active: false })).status, 200);
  assert.equal((await f.call('/auth/google/login', 'POST', { id_token: google })).status, 401);
});

test('v2.2 eight-character passwords apply to bootstrap, creation, own changes and resets', async (t) => {
  assert.equal(passwordSchema.safeParse('1234567').success, false);
  assert.equal(passwordSchema.safeParse(password).success, true);
  assert.equal(passwordSchema.safeParse('😀'.repeat(8)).success, true);
  assert.equal(passwordSchema.safeParse('a'.repeat(1025)).success, false);
  const f = await fixture(t, false);
  assert.equal(
    (await f.call('/auth/google/login', 'POST', { id_token: idToken('unconfigured') })).status,
    503,
  );
  assert.equal(
    (await f.api('/users', 'POST', { username: 'short', full_name: 'Short', password: '1234567' })).status,
    400,
  );
  const u = await f.create('/users', { username: 'eight', full_name: 'Eight', password });
  const logged = await f.login(u.username);
  assert.equal(
    (
      await f.call(
        '/auth/change-password',
        'POST',
        { current_password: password, new_password: 'abcdefgh' },
        logged.token,
      )
    ).status,
    200,
  );
  assert.equal(
    (await f.api(`/users/${u.id}/reset-password`, 'POST', { new_password: password })).status,
    200,
  );
  assert.equal((await f.login(u.username)).user.id, u.id);
});

test('administrator configures Google by password and links, authenticates and unlinks with the new audience', async (t) => {
  const f = await fixture(t, false);
  const settings = {
    enabled: true,
    client_id: 'web.apps.googleusercontent.com',
    android_client_id: 'android.apps.googleusercontent.com',
  };
  assert.deepEqual((await f.call('/auth/google/config', 'GET')).body, {
    googleEnabled: false,
    enabled: false,
    reason: 'missing_client_id',
    client_id: null,
  });
  assert.equal((await f.call('/settings/google', 'PUT', settings, f.root.token)).status, 403);
  assert.equal((await f.api('/settings/google', 'PUT', settings)).status, 200);
  assert.deepEqual((await f.call('/auth/google/config', 'GET')).body, {
    googleEnabled: true,
    reason: null,
    enabled: true,
    client_id: settings.client_id,
  });
  const token = idToken('admin', { aud: settings.client_id, azp: settings.android_client_id });
  assert.equal(
    (await f.call('/auth/google/link', 'POST', { id_token: idToken('wrong') }, f.root.token)).status,
    401,
  );
  assert.equal((await f.call('/auth/google/link', 'POST', { id_token: token }, f.root.token)).status, 200);
  const login = await f.call('/auth/google/login', 'POST', { id_token: token });
  assert.equal(login.status, 200);
  assert.equal(login.body.user.id, f.root.user.id);
  assert.equal((await f.call('/auth/google/link', 'DELETE', undefined, login.body.token)).status, 200);
  assert.equal((await f.call('/auth/google/login', 'POST', { id_token: token })).status, 401);
  const root = await f.login('root');
  assert.equal(
    (await f.call('/settings/google', 'PUT', { ...settings, enabled: false }, root.token, root.elevation))
      .status,
    200,
  );
  assert.equal((await f.call('/auth/google/login', 'POST', { id_token: token })).status, 503);
  assert.deepEqual((await f.call('/auth/google/config', 'GET')).body, {
    googleEnabled: false,
    enabled: false,
    reason: 'disabled_by_admin',
    client_id: null,
  });
});
