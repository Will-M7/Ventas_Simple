import test from 'node:test';
import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import sharp from 'sharp';
import { fixture, status } from './helpers/retail-fixture.js';
import { scalar } from '../src/db/index.js';

test('Norte y Sur: catálogo compartido, POS, anulación, entrega web, arqueo y auditoría', async (t) => {
  const f = await fixture(t, ['Sucursal Norte', 'Sucursal Sur']);
  const north = f.store.id,
    south = f.other.id;
  const base = f.base,
    other = '/stores/' + south;
  const permissions = ['caja.abrir_cerrar', 'pos.anular_venta'];
  const screens = ['pos', 'pedidos_web', 'inventario_catalogo', 'gastos'];
  const cashier = await f.collaborator(screens, permissions);
  const second = await f.collaborator(screens, permissions, south);
  const get = async (path: string) => status(await f.api(path, 'GET', undefined, f.root), 200);
  const post = async (path: string, body: unknown, expected = 200) =>
    status(await f.api(base + path, 'POST', body, cashier, north), expected);
  const dashboard = (branch: string) => get(branch + '/dashboard');
  // Import the same HTTP client and response validators used by the storefront.
  const previous = process.env.NEXT_PUBLIC_API_URL;
  process.env.NEXT_PUBLIC_API_URL = f.rootUrl;
  t.after(() => {
    if (previous === undefined) delete process.env.NEXT_PUBLIC_API_URL;
    else process.env.NEXT_PUBLIC_API_URL = previous;
  });
  const webModule = await import(new URL('../../web-storefront/src/lib/api.ts', import.meta.url).href);
  const web = webModule.api ?? webModule.default.api;
  const catalog = (id: string) => web.products(id, new URLSearchParams({ q: 'NORTE-X' }));
  const input = f.fullInput({
    name: 'Producto X',
    barcode: 'NORTE-X',
    initial_stock: 10,
    purchase_price_cents: 137,
    sale_price_cents: 359,
    min_stock: 5,
  });
  const product = await f.create(base + '/products/full', input);
  const id = product.id;
  const imageEndpoint = '/products/' + id + '/image';
  const upload = async (color: string) => {
    const bytes = await sharp({ create: { width: 22, height: 13, channels: 3, background: color } })
      .jpeg()
      .toBuffer();
    const form = new FormData();
    form.append('image', new Blob([new Uint8Array(bytes)], { type: 'image/jpeg' }), 'producto.jpg');
    const photo = status(await f.api(imageEndpoint, 'POST', form, f.root, north), 200);
    assert.match(photo.image_path, /^\/uploads\/products\/[a-f0-9-]{36}\.png$/);
    assert.equal(photo.url, '/api/v2' + imageEndpoint);
    assert.equal(await scalar(f.pool, 'SELECT image_path FROM products WHERE id=$1', [id]), photo.image_path);
    return photo.image_path;
  };
  const first = await upload('red');
  const northFirst = (await catalog(north)).items[0];
  assert.equal(northFirst.available_stock, 10);
  assert.equal((await catalog(south)).total, 0);
  assert.equal((await get(other + '/products?for_sale=true&q=NORTE-X')).total, 0);
  assert.equal(status(await f.api('/products', 'GET', undefined, second, south), 200).total, 0);
  const digital = {
    operation_id: randomUUID(),
    payment_method: 'TARJETA',
    items: [{ product_id: id, quantity: 1 }],
  };
  status(await f.api(other + '/sales', 'POST', digital, second, south), 400);
  const orderInput = {
    client_order_ref: randomUUID(),
    customer_name: 'Cliente E2E',
    customer_phone: '999123456',
    customer_doc: null,
    delivery_notes: null,
    payment_provider: 'YAPE',
    items: [{ product_id: id, quantity: 3 }],
  };
  await assert.rejects(web.createOrder(south, orderInput), (e: any) => e.status === 400);
  assert.equal((await get(other + '/products/lookup?barcode=NORTE-X')).product.is_configured, false);
  const link = await f.create(other + '/products/full', {
    ...input,
    operation_id: randomUUID(),
    master_product_id: id,
    initial_stock: 19,
    purchase_price_cents: 223,
    sale_price_cents: 547,
    min_stock: 2,
  });
  assert.equal(link.id, id);
  const updated = await upload('blue');
  assert.notEqual(updated, first);
  const version = (await catalog(north)).items[0].image_version;
  assert.ok(version && version !== northFirst.image_version);
  for (const [store, actor, stock, price, cost] of [
    [north, cashier, 10, 359, 137],
    [south, second, 19, 547, 223],
  ] as const) {
    const products = status(
      await f.api('/stores/' + store + '/products?for_sale=true&q=NORTE-X', 'GET', undefined, actor, store),
      200,
    );
    assert.equal(products.total, 1);
    const row = products.items[0];
    assert.deepEqual(
      [row.store_id, row.id, row.stock, row.sale_price_cents, row.average_cost_cents, row.image_path],
      [store, id, stock, price, cost, updated],
    );
    const listed = (await catalog(store)).items[0];
    assert.deepEqual(
      [listed.sale_price_cents, listed.available_stock, listed.image_version],
      [price, stock, version],
    );
    const url = web.image(id, listed.image_version);
    assert.equal(new URL(url).origin, f.rootUrl);
    const [publicFile, privateFile] = await Promise.all([
      fetch(url),
      fetch(f.rootUrl + '/api/v2' + imageEndpoint, {
        headers: { Authorization: 'Bearer ' + actor.token, 'X-Store-Id': store },
      }),
    ]);
    assert.equal(publicFile.status, 200);
    assert.equal(privateFile.status, 200);
    assert.equal(publicFile.headers.get('content-type'), 'image/png');
    assert.deepEqual(
      Buffer.from(await publicFile.arrayBuffer()),
      Buffer.from(await privateFile.arrayBuffer()),
    );
  }
  await assert.rejects(
    f.pool.query('UPDATE products SET image_path=$1 WHERE id=$2', [f.rootUrl + updated, id]),
    { code: '23514' },
  );
  const assertStock = async (expected: number) => {
    const n = await f.local(id),
      s = await f.local(id, south);
    assert.deepEqual([n.stock, n.sale_price_cents, n.average_cost_cents], [expected, 359, 137]);
    assert.deepEqual([s.stock, s.sale_price_cents, s.average_cost_cents], [19, 547, 223]);
  };
  const drawer = await post('/cash-sessions/open', { opening_amount_cents: 5000 }, 201);
  const saleBody = (quantity: number) => ({
    operation_id: randomUUID(),
    payment_method: 'EFECTIVO',
    cash_session_id: drawer.id,
    items: [{ product_id: id, quantity }],
  });
  status(await f.api(other + '/sales', 'POST', saleBody(1), second, south), 404);
  const sale = await post('/sales', saleBody(2), 201);
  assert.equal(sale.total_cents, 718);
  const cancelled = await post('/sales', saleBody(3), 201);
  await assertStock(5);
  assert.equal((await dashboard(base)).low_stock_count, 1);
  assert.equal((await dashboard(other)).low_stock_count, 0);
  const undo = '/sales/' + cancelled.id + '/void';
  status(await f.api(other + undo, 'POST', { notes: 'Otra sucursal' }, second, south), 404);
  for (let retry = 0; retry < 2; retry++)
    assert.equal((await post(undo, { notes: 'Cliente desistió' })).status, 'ANULADA');
  await assertStock(8);
  assert.equal((await dashboard(base)).low_stock_count, 0);

  // South has enough stock. The public checkout must still use Norte's available units.
  await assert.rejects(
    web.createOrder(north, {
      ...orderInput,
      client_order_ref: randomUUID(),
      items: [{ product_id: id, quantity: 9 }],
    }),
    (e: any) => e.status === 409,
  );
  const order = await web.createOrder(north, orderInput);
  assert.equal(order.total_cents, 1077);
  assert.equal(order.status, 'PENDIENTE_PAGO');
  assert.equal(order.items[0].unit_price_cents, 359);
  await assertStock(8);
  const orders = '/web-orders/' + order.id;
  const transition = (value: string) => post(orders + '/status', { status: value });
  await post(orders + '/status', { status: 'ENTREGADO' }, 409);
  const payment = {
    operation_id: randomUUID(),
    external_payment_ref: randomUUID(),
    payment_method: 'YAPE_PLIN',
  };
  status(await f.api(other + orders + '/confirm-payment', 'POST', payment, second, south), 404);
  for (let retry = 0; retry < 2; retry++)
    assert.equal((await post(orders + '/confirm-payment', payment)).status, 'PAGADO_RESERVADO');
  await assertStock(5);
  assert.equal((await transition('LISTO_RECOJO')).status, 'LISTO_RECOJO');
  status(await f.api(other + orders + '/status', 'POST', { status: 'ENTREGADO' }, second, south), 404);
  for (let retry = 0; retry < 2; retry++) assert.equal((await transition('ENTREGADO')).status, 'ENTREGADO');
  assert.equal((await web.order(order.order_code, orderInput.customer_phone)).status, 'ENTREGADO');
  await assertStock(5);
  const movements = async (path: string) =>
    (await get(path + '/inventory/kardex?product_id=' + id)).items.reverse().map((m: any) => {
      assert.equal(m.store_id, path === base ? north : south);
      assert.equal(m.product_id, id);
      return [m.movement_type, m.quantity_delta, m.stock_before, m.stock_after, m.unit_cost_cents];
    });
  assert.deepEqual(await movements(base), [
    ['AJUSTE_POSITIVO', 10, 0, 10, 137],
    ['VENTA_POS', -2, 10, 8, 137],
    ['VENTA_POS', -3, 8, 5, 137],
    ['ANULACION_VENTA', 3, 5, 8, 137],
    ['VENTA_WEB', -3, 8, 5, 137],
  ]);
  assert.deepEqual(await movements(other), [['AJUSTE_POSITIVO', 19, 0, 19, 223]]);
  const petty = status(
    await f.expense(f.operational({ payment_source: 'CAJA_CHICA', total_cents: '215' }), cashier),
    201,
  );
  assert.equal(petty.cash_session_id, drawer.id);
  assert.match(petty.receipt_path, /^\/uploads\/receipts\/[a-f0-9-]{36}\.pdf$/);
  assert.equal(petty.receipt_url, '/api/v2/receipts/' + petty.receipt_path.split('/').pop());
  status(await f.request(petty.receipt_url, 'GET', undefined, cashier, north), 200);
  status(await f.request(petty.receipt_url, 'GET', undefined, second, south), 400);
  status(await f.request(petty.receipt_url, 'GET', undefined, second), 403);
  status(await f.request(petty.receipt_path), 404);
  const closed = await post('/cash-sessions/' + drawer.id + '/close', { declared_cash_cents: 5503 });
  assert.deepEqual(
    [closed.expected_cash_cents, closed.difference_cents, closed.status],
    [5503, 0, 'CERRADA'],
  );
  const local = await dashboard(base),
    global = await get('/accounting/global-dashboard');
  const isolated = await dashboard(other);
  assert.equal(global.by_store.length, 2);
  const branch = global.by_store.find((row: any) => row.store_id === north);
  for (const [key, amount] of Object.entries({
    net_sales_cents: 1795,
    cogs_cents: 685,
    gross_profit_cents: 1110,
    petty_cash_expenses_cents: 215,
    net_profit_cents: 895,
    sales_count: 2,
    active_cash_sessions_count: 0,
    cash_discrepancy_cents: 0,
    low_stock_count: 1,
  })) {
    assert.equal(local[key], amount, 'Norte ' + key);
    assert.equal(isolated[key], 0, 'Sur ' + key);
    assert.equal(global[key], amount, 'Global ' + key);
    assert.equal(branch[key], amount, 'Desglose Norte ' + key);
  }
  assert.equal(local.web_orders.paid_cents, 1077);
  assert.equal(global.web_orders.paid_count, 1);
  assert.equal(isolated.web_orders.paid_count, 0);
  assert.equal(local.inventory_valuation_cents, 685);
  assert.equal(isolated.inventory_valuation_cents, 4237);
  assert.equal(global.inventory_valuation_cents, 4922);
  const events = (await get('/admin/audit-feed?limit=200&store_id=' + north)).items;
  assert.ok(events.every((e: any) => e.store_id === north));
  for (const [type, ref] of [
    ['APERTURA_CAJA', drawer.id],
    ['CIERRE_CAJA', drawer.id],
    ['VENTA', sale.id],
    ['GASTO', petty.id],
    ['PEDIDO_WEB', order.id],
  ]) {
    assert.ok(
      events.some((e: any) => e.event_type === type && e.id === ref),
      type,
    );
  }
  assert.ok(
    events.some((e: any) => e.event_type === 'ANULACION_VENTA' && e.details.target_id === cancelled.id),
  );
  assert.ok(
    events.some(
      (e: any) => e.event_type === 'VENTA' && e.details.channel === 'WEB' && e.details.total_cents === 1077,
    ),
  );
  assert.ok(events.some((e: any) => e.id === order.id && e.details.status === 'ENTREGADO'));
  assert.equal(
    await scalar(
      f.pool,
      'SELECT count(*) FROM (SELECT entry_id FROM journal_lines GROUP BY entry_id HAVING sum(debit_cents)<>sum(credit_cents)) broken',
    ),
    0,
  );
});
