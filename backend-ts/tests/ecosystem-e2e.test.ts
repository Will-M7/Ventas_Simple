import test from 'node:test';
import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import pg from 'pg';
import { createApp } from '../src/app.js';
import { loadConfig } from '../src/config/index.js';
import { createPool, scalar, rows } from '../src/db/index.js';
import { migrate } from '../src/db/migrator.js';
import { bootstrap } from '../src/services/auth.js';

/** Real HTTP and real PostgreSQL. Only verification reads use SQL directly. */
test(
  'ecosystem E2E: governance → purchase → public order → payment → pickup → POS → cash close → financial dashboards',
  { timeout: 60000 },
  async (t) => {
    const database = process.env.TEST_DATABASE_URL;
    assert.ok(
      database,
      'TEST_DATABASE_URL es obligatorio y debe apuntar a una base desechable; DATABASE_URL nunca se usa como reemplazo',
    );
    const schema = 'ecosystem_test_' + randomUUID().replaceAll('-', '');
    const owner = new pg.Pool({ connectionString: database, max: 1 });
    await owner.query(`CREATE SCHEMA ${schema}`);
    const url = new URL(database);
    url.searchParams.set('options', `-c search_path=${schema},public -c timezone=America/Lima`);
    const upload = await mkdtemp(join(tmpdir(), 'retail-ecosystem-'));
    const password = randomUUID() + '-test-only';
    const config = loadConfig({
      DATABASE_URL: url.toString(),
      JWT_SECRET: randomUUID() + randomUUID(),
      PAYMENT_WEBHOOK_SECRET: randomUUID() + randomUUID(),
      BOOTSTRAP_ADMIN_USER: 'admin-e2e',
      BOOTSTRAP_ADMIN_PASS: password,
      UPLOAD_DIR: upload,
      PUBLIC_CORS_ALLOWED_ORIGINS: 'http://localhost:3000',
    });
    const pool = createPool(config);
    // Register cleanup before migration/bootstrap so failed assertions leave no fixtures.
    t.after(async () => {
      await pool.end();
      try {
        await owner.query(`DROP SCHEMA ${schema} CASCADE`);
      } finally {
        await owner.end();
        await rm(upload, { recursive: true, force: true });
      }
    });
    await migrate(pool);
    await bootstrap(pool, config);
    assert.equal(await scalar(pool, 'SELECT count(*) FROM erp_ts_migrations'), 10);
    const server = createApp(config, pool).listen(0, '127.0.0.1');
    t.after(async () => {
      server.closeIdleConnections();
      await new Promise<void>((resolve, reject) =>
        server.close((error) => (error ? reject(error) : resolve())),
      );
    });
    await once(server, 'listening');
    const address = server.address();
    assert.ok(address && typeof address !== 'string');
    const root = `http://127.0.0.1:${address.port}`;
    const elevations = new Map<string, string>();
    async function call(
      path: string,
      method = 'GET',
      body?: unknown,
      token?: string,
      store?: string,
      extra: Record<string, string> = {},
    ) {
      const response = await fetch(root + path, {
        method,
        signal: AbortSignal.timeout(15000),
        headers: {
          ...(body === undefined ? {} : { 'Content-Type': 'application/json' }),
          ...(token ? { Authorization: `Bearer ${token}` } : {}),
          ...(token && elevations.has(token) ? { 'X-Elevation-Token': elevations.get(token)! } : {}),
          ...(store ? { 'X-Store-Id': store } : {}),
          ...extra,
        },
        body: body === undefined ? undefined : JSON.stringify(body),
      });
      const result = (await response.json()) as Record<string, any>;
      if (response.ok && result.token && result.user?.system_role !== 'NONE') {
        const proof = await fetch(root + '/api/v2/auth/verify-elevation', {
          method: 'POST',
          headers: { Authorization: `Bearer ${result.token}`, 'Content-Type': 'application/json' },
          body: JSON.stringify({ password }),
        });
        const elevated = (await proof.json()) as any;
        if (proof.ok) elevations.set(result.token, elevated.elevation_token);
      }
      return {
        status: response.status,
        body: result,
        headers: response.headers,
      };
    }
    function status(result: { status: number; body: unknown }, expected: number) {
      assert.equal(result.status, expected, JSON.stringify(result.body));
      return result.body as Record<string, any>;
    }
    const login = async (username: string) =>
      status(await call('/api/v2/auth/login', 'POST', { username, password }), 200);
    const admin = await login('admin-e2e');
    assert.equal(admin.user.system_role, 'SUPER_ADMIN');
    const api = (token: string, path: string, method = 'GET', body?: unknown, store?: string) =>
      call('/api/v2' + path, method, body, token, store);
    const create = async (token: string, path: string, body: unknown, store?: string) =>
      status(await api(token, path, 'POST', body, store), 201);

    await t.test('governance and store-scoped dynamic permissions', async () => {
      const economist = await create(admin.token, '/governance/economistas', {
        username: 'economist-e2e',
        full_name: 'Economista E2E',
        password,
      });
      assert.equal(economist.system_role, 'ECONOMISTA');
    });
    const economist = await login('economist-e2e');
    const store = await create(admin.token, '/stores', {
      code: 'T001',
      name: 'Tienda E2E',
      address: 'Dirección de prueba',
      phone: '999123456',
      receipt_series: 'B001',
    });
    const base = `/stores/${store.id}`;
    const permissions = [
      'productos.ver',
      'inventario.ver',
      'inventario.ver_kardex',
      'inventario.ingresar_compra',
      'tienda.gestionar_precios',
      'pos.vender',
      'pos.ver_pedidos_web',
      'caja.abrir_cerrar',
      'caja.registrar_gasto',
    ];
    const role = await create(
      admin.token,
      base + '/roles',
      { name: 'Cajero', permission_keys: permissions },
      store.id,
    );
    assert.deepEqual([...role.permission_keys].sort(), [...permissions].sort());
    const employee = await create(admin.token, '/users', {
      username: 'cashier-e2e',
      full_name: 'Cajero E2E',
      password,
    });
    await create(admin.token, base + '/assignments', { user_id: employee.id, role_id: role.id }, store.id);
    const cashier = await login('cashier-e2e');
    assert.equal(cashier.user.system_role, 'NONE');
    assert.equal(cashier.accessible_stores.length, 1);
    assert.equal(cashier.accessible_stores[0].id, store.id);
    assert.deepEqual([...cashier.accessible_stores[0].permissions].sort(), [...permissions].sort());
    status(await api(cashier.token, base + '/dashboard', 'GET', undefined, store.id), 403);
    const product = await create(admin.token, '/products', {
      sku: 'E2E-001',
      barcode: 'E2E-001',
      name: 'Producto integral E2E',
    });
    status(
      await api(
        cashier.token,
        base + `/products/${product.id}`,
        'PUT',
        { sale_price_cents: 1550, min_stock: 1, is_available_web: true },
        store.id,
      ),
      200,
    );
    const inventory = async () => {
      const result = status(await api(cashier.token, base + '/products', 'GET', undefined, store.id), 200);
      return result.items.find(
        (p: Record<string, unknown>) => p.product_id === product.id || p.id === product.id,
      );
    };
    await t.test('purchases, exact weighted average and COMPRA ledger', async () => {
      for (const [quantity, cost, average, stock] of [
        [3, 800, 800, 3],
        [2, 1000, 880, 5],
      ]) {
        const purchase = await create(
          cashier.token,
          base + '/inventory/purchases',
          {
            operation_id: randomUUID(),
            items: [{ product_id: product.id, quantity, unit_cost_cents: cost }],
          },
          store.id,
        );
        assert.equal(purchase.movements[0].average_cost_cents, average);
        assert.equal(purchase.movements[0].stock, stock);
      }
      const item = await inventory();
      assert.equal(item.stock, 5);
      assert.equal(item.average_cost_cents, 880);
      const kardex = status(
        await api(cashier.token, base + '/inventory/kardex', 'GET', undefined, store.id),
        200,
      );
      assert.equal(kardex.items.length, 2);
      assert.ok(kardex.items.every((m: Record<string, unknown>) => m.movement_type === 'COMPRA'));
    });
    let order: Record<string, any>;
    await t.test(
      'public checkout does not reserve; payment reserves once and posts a balanced WEB sale',
      async () => {
        const publicStores = status(await call('/api/public/v1/stores'), 200);
        assert.equal(publicStores.items[0].id, store.id);
        const catalog = await call(
          `/api/public/v1/stores/${store.id}/products`,
          'GET',
          undefined,
          undefined,
          undefined,
          { Origin: 'http://localhost:3000' },
        );
        status(catalog, 200);
        assert.equal(catalog.headers.get('access-control-allow-origin'), 'http://localhost:3000');
        assert.equal(catalog.body.items[0].sale_price_cents, 1550);
        assert.equal(catalog.body.items[0].available_stock, 5);
        assert.equal(catalog.body.items[0].average_cost_cents, undefined);
        const body = {
          client_order_ref: randomUUID(),
          customer_name: 'Cliente E2E',
          customer_phone: '999123456',
          customer_doc: null,
          delivery_notes: null,
          payment_provider: 'YAPE',
          items: [{ product_id: product.id, quantity: 2 }],
        };
        order = status(await call(`/api/public/v1/stores/${store.id}/orders`, 'POST', body), 201);
        assert.equal(order.status, 'PENDIENTE_PAGO');
        assert.equal(order.total_cents, 3100);
        assert.equal((await inventory()).stock, 5);
        assert.equal(await scalar(pool, 'SELECT count(*) FROM sales'), 0);
        assert.equal(
          status(await call(`/api/public/v1/stores/${store.id}/orders`, 'POST', body), 200).id,
          order.id,
        );
        const payment = {
          order_code: order.order_code,
          external_payment_ref: randomUUID(),
          paid_amount_cents: 3100,
          payment_method: 'YAPE_PLIN',
          payment_provider: 'YAPE',
        };
        const pay = () =>
          call('/api/public/v1/webhooks/payment-confirmed', 'POST', payment, undefined, undefined, {
            'X-Webhook-Secret': config.PAYMENT_WEBHOOK_SECRET,
          });
        assert.equal(status(await pay(), 200).status, 'PAGADO_RESERVADO');
        assert.equal(status(await pay(), 200).status, 'PAGADO_RESERVADO');
        assert.equal((await inventory()).stock, 3);
        const sales = await rows(
          pool,
          "SELECT id,total_cents,total_cost_cents FROM sales WHERE channel='WEB'",
        );
        assert.equal(sales.length, 1);
        assert.equal(sales[0]!.total_cents, 3100);
        assert.equal(sales[0]!.total_cost_cents, 1760);
        const entry = await rows(
          pool,
          'SELECT e.id,sum(l.debit_cents)::bigint debit,sum(l.credit_cents)::bigint credit FROM journal_entries e JOIN journal_lines l ON l.entry_id=e.id WHERE e.source_id=$1 GROUP BY e.id',
          [sales[0]!.id],
        );
        assert.equal(entry.length, 1);
        assert.equal(entry[0]!.debit, 4860);
        assert.equal(entry[0]!.credit, 4860);
        const movements = await rows(
          pool,
          "SELECT quantity_delta FROM inventory_movements WHERE movement_type='VENTA_WEB'",
        );
        assert.equal(movements.length, 1);
        assert.equal(movements[0]!.quantity_delta, -2);
        for (const next of ['LISTO_RECOJO', 'ENTREGADO']) {
          assert.equal(
            status(
              await api(
                cashier.token,
                base + `/web-orders/${order.id}/status`,
                'POST',
                { status: next },
                store.id,
              ),
              200,
            ).status,
            next,
          );
          assert.equal(
            status(await call(`/api/public/v1/orders/${order.order_code}?phone=999123456`), 200).status,
            next,
          );
        }
      },
    );
    await t.test('cashier opens own cash, sells POS cash, pays an expense and closes exactly', async () => {
      const drawer = await create(
        cashier.token,
        base + '/cash-sessions/open',
        { opening_amount_cents: 10000 },
        store.id,
      );
      assert.equal(drawer.opened_by, employee.id);
      const body = {
        operation_id: randomUUID(),
        payment_method: 'EFECTIVO',
        cash_session_id: drawer.id,
        items: [{ product_id: product.id, quantity: 1 }],
      };
      const sale = await create(cashier.token, base + '/sales', body, store.id);
      assert.equal(sale.channel, 'POS');
      assert.equal(sale.total_cents, 1550);
      assert.equal(sale.total_cost_cents, 880);
      assert.equal(
        status(await api(cashier.token, base + '/sales', 'POST', body, store.id), 200).id,
        sale.id,
      );
      await create(
        cashier.token,
        base + `/cash-sessions/${drawer.id}/expenses`,
        { amount_cents: 210, category: 'Movilidad', description: 'Gasto E2E' },
        store.id,
      );
      const closed = status(
        await api(
          cashier.token,
          base + `/cash-sessions/${drawer.id}/close`,
          'POST',
          { declared_cash_cents: 11340 },
          store.id,
        ),
        200,
      );
      assert.equal(closed.expected_cash_cents, 11340);
      assert.equal(closed.declared_cash_cents, 11340);
      assert.equal(closed.difference_cents, 0);
      assert.equal(closed.status, 'CERRADA');
      assert.equal((await inventory()).stock, 2);
    });
    await t.test(
      'store and global economist dashboards reconcile every cent and all entries balance',
      async () => {
        const expected = {
          net_sales_cents: 4650,
          cogs_cents: 2640,
          gross_profit_cents: 2010,
          petty_cash_expenses_cents: 210,
          staff_payments_cents: 0,
          net_profit_cents: 1800,
          sales_count: 2,
          cash_discrepancy_cents: 0,
          inventory_valuation_cents: 1760,
          active_cash_sessions_count: 0,
        };
        const local = status(
          await api(economist.token, base + '/dashboard', 'GET', undefined, store.id),
          200,
        );
        const global = status(await api(economist.token, '/accounting/global-dashboard'), 200);
        assert.equal(global.by_store.length, 1);
        assert.equal(global.by_store[0].store_id, store.id);
        for (const [key, value] of Object.entries(expected)) {
          assert.equal(local[key], value, `store ${key}`);
          assert.equal(global[key], value, `global ${key}`);
          assert.equal(global.by_store[0][key], value, `by_store ${key}`);
        }
        assert.equal(local.profit_state, 'GANANCIA');
        assert.equal(local.web_orders.paid_cents, 3100);
        assert.equal(global.web_orders.paid_count, 1);
        const unbalanced = await rows(
          pool,
          'SELECT e.id FROM journal_entries e LEFT JOIN journal_lines l ON l.entry_id=e.id GROUP BY e.id HAVING coalesce(sum(l.debit_cents),0)<>coalesce(sum(l.credit_cents),0)',
        );
        assert.equal(unbalanced.length, 0);
        assert.equal(await scalar(pool, 'SELECT count(*) FROM sales'), 2);
        assert.equal(await scalar(pool, "SELECT count(*) FROM web_orders WHERE status='ENTREGADO'"), 1);
        const journal = status(await api(economist.token, '/accounting/journal'), 200);
        assert.equal(journal.items.length, 5);
        t.diagnostic(
          'S/ 46.50 ventas; S/ 26.40 costo; S/ 20.10 utilidad bruta; S/ 2.10 gastos; S/ 18.00 utilidad neta; caja esperada/declarada S/ 113.40, diferencia S/ 0.00.',
        );
      },
    );
  },
);
