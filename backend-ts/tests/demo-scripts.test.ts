import test from 'node:test';
import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import pg from 'pg';
import { loadConfig } from '../src/config/index.js';
import { createPool, rows, scalar } from '../src/db/index.js';
import { migrate } from '../src/db/migrator.js';
import { seedDemo, demoBarcode } from '../src/scripts/seed-demo-runner.js';
import { createApp } from '../src/app.js';
const exec = promisify(execFile);

test('demo CLI refuses production before requiring configuration or PostgreSQL', async () => {
  await assert.rejects(
    exec(process.execPath, ['--import', 'tsx', 'src/scripts/seed-demo.ts'], {
      env: {
        ...process.env,
        NODE_ENV: 'production',
        DATABASE_URL: '',
        JWT_SECRET: '',
        PAYMENT_WEBHOOK_SECRET: '',
      },
    }),
    (error: any) => {
      assert.equal(error.code, 1);
      assert.match(error.stderr, /PROHIBIDO.*producción/);
      return true;
    },
  );
});

test(
  'demo twice preserves purchases, balanced journals and real stock; CLI pays via HTTP',
  { timeout: 60000 },
  async (t) => {
    assert.ok(process.env.TEST_DATABASE_URL, 'TEST_DATABASE_URL obligatorio: base desechable');
    const schema = 'demo_test_' + randomUUID().replaceAll('-', '');
    const owner = new pg.Pool({ connectionString: process.env.TEST_DATABASE_URL });
    await owner.query(`CREATE SCHEMA ${schema}`);
    const url = new URL(process.env.TEST_DATABASE_URL);
    url.searchParams.set('options', `-c search_path=${schema},public -c timezone=America/Lima`);
    const config = loadConfig({
      DATABASE_URL: url.toString(),
      JWT_SECRET: randomUUID() + randomUUID(),
      PAYMENT_WEBHOOK_SECRET: randomUUID() + randomUUID(),
      BOOTSTRAP_ADMIN_USER: 'admin',
      BOOTSTRAP_ADMIN_PASS: 'BootstrapDemo2026!',
    });
    const pool = createPool(config);
    t.after(async () => {
      await pool.end();
      try {
        await owner.query(`DROP SCHEMA ${schema} CASCADE`);
      } finally {
        await owner.end();
      }
    });
    await migrate(pool);
    await seedDemo(pool, config);
    const snapshot = async () => {
      const counts = [];
      for (const table of [
        'users',
        'stores',
        'store_roles',
        'user_store_assignments',
        'categories',
        'products',
        'api_operations',
        'inventory_movements',
        'journal_entries',
        'journal_lines',
        'audit_logs',
      ])
        counts.push([table, await scalar(pool, `SELECT count(*) FROM ${table}`)]);
      return counts;
    };
    const before = await snapshot();
    await seedDemo(pool, config);
    assert.deepEqual(await snapshot(), before);
    assert.equal(await scalar(pool, 'SELECT count(*) FROM users'), 7);
    assert.equal(await scalar(pool, 'SELECT count(*) FROM products'), 12);
    assert.equal(
      await scalar(pool, "SELECT count(*) FROM inventory_movements WHERE movement_type='COMPRA'"),
      24,
    );
    assert.equal(await scalar(pool, "SELECT count(*) FROM journal_entries WHERE source_type='COMPRA'"), 2);
    const stocks = await rows(
      pool,
      'SELECT stock,average_cost_cents,sale_price_cents FROM store_products ORDER BY store_id,product_id',
    );
    assert.equal(stocks.length, 24);
    assert.ok(
      stocks.every(
        (p) => p.stock === 24 && p.average_cost_cents > 0 && p.sale_price_cents > p.average_cost_cents,
      ),
    );
    assert.equal(
      await scalar(
        pool,
        'SELECT count(*) FROM (SELECT entry_id FROM journal_lines GROUP BY entry_id HAVING sum(debit_cents)<>sum(credit_cents)) x',
      ),
      0,
    );
    for (let i = 0; i < 12; i++) {
      const barcode = demoBarcode(i);
      assert.match(barcode, /^\d{13}$/);
      assert.equal([...barcode].reduce((s, n, j) => s + Number(n) * (j % 2 ? 3 : 1), 0) % 10, 0);
    }
    const server = createApp(config, pool).listen(0, '127.0.0.1');
    await once(server, 'listening');
    t.after(async () => {
      server.closeIdleConnections();
      await new Promise<void>((resolve) => server.close(() => resolve()));
    });
    const address = server.address();
    assert.ok(address && typeof address !== 'string');
    const store = await scalar<string>(pool, "SELECT id FROM stores WHERE code='T001'");
    const product = await scalar<string>(pool, "SELECT id FROM products WHERE sku='SKU-001'");
    const response = await fetch(`http://127.0.0.1:${address.port}/api/public/v1/stores/${store}/orders`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        client_order_ref: randomUUID(),
        customer_name: 'Cliente Demo',
        customer_phone: '999111222',
        customer_doc: null,
        delivery_notes: null,
        payment_provider: 'YAPE',
        items: [{ product_id: product, quantity: 2 }],
      }),
    });
    const order = (await response.json()) as any;
    assert.equal(response.status, 201, JSON.stringify(order));
    const env = {
      ...process.env,
      NODE_ENV: 'test',
      DATABASE_URL: config.DATABASE_URL,
      JWT_SECRET: config.JWT_SECRET,
      PAYMENT_WEBHOOK_SECRET: config.PAYMENT_WEBHOOK_SECRET,
      PORT: String(address.port),
    };
    await assert.rejects(
      exec(
        process.execPath,
        ['--import', 'tsx', 'src/scripts/simulate-payment.ts', order.order_code, 'TARJETA'],
        { env },
      ),
      /incompatible/,
    );
    const paid = await exec(
      process.execPath,
      ['--import', 'tsx', 'src/scripts/simulate-payment.ts', order.order_code],
      { env },
    );
    assert.match(paid.stdout, /HTTP 200/);
    assert.match(paid.stdout, /PAGADO_RESERVADO/);
    assert.equal(
      await scalar(pool, 'SELECT stock FROM store_products WHERE store_id=$1 AND product_id=$2', [
        store,
        product,
      ]),
      22,
    );
    await seedDemo(pool, config);
    assert.equal(
      await scalar(pool, 'SELECT stock FROM store_products WHERE store_id=$1 AND product_id=$2', [
        store,
        product,
      ]),
      22,
    );
    assert.equal(await scalar(pool, "SELECT count(*) FROM journal_entries WHERE source_type='COMPRA'"), 2);
  },
);
