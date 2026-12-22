import { test } from 'node:test';
import assert from 'node:assert/strict';
import { inflateSync } from 'node:zlib';
import { unzipSync, strFromU8 } from 'fflate';
import sharp from 'sharp';
import { fixture, status } from './helpers/retail-fixture.js';
import { scalar } from '../src/db/index.js';

test('0010: private aliases normalize on create and patch, match in all catalogs and never escape public JSON', async (t) => {
  const f = await fixture(t);
  const brand = await f.create('/brands', { name: 'Sierra' });
  const category = await f.create('/categories', { name: 'Despensa' });
  const p = await f.create(
    f.base + '/products/full',
    f.fullInput({
      barcode: '2100000000014',
      name: 'Café Azul',
      brand: undefined,
      brand_id: brand.id,
      category_id: category.id,
      search_aliases: [' Café Azul ', 'tinto', ' ', ' TINTO ', 'oscuro'],
    }),
  );
  assert.equal(p.brand_name, 'Sierra');
  assert.deepEqual(p.search_aliases, ['TINTO', 'OSCURO']);
  const internal = f.base + '/products?for_sale=true&q=';
  const web = '/api/public/v1' + f.base + '/products?q=';
  for (const term of ['Azul', '2100000000014', 'tinto', 'OSCURO', 'spensa', 'sierra']) {
    const row = status(await f.api(internal + term, 'GET', undefined, f.root), 200).items[0];
    assert.equal(row.id, p.id);
    assert.equal(row.brand_name, 'Sierra');
    const data = status(await f.request(web + term), 200);
    assert.equal(data.total, 1);
    assert.equal(data.items[0].product_id, p.id);
    assert.doesNotMatch(JSON.stringify(data), /search_aliases|TINTO|OSCURO/i);
  }
  assert.equal(
    status(await f.api(f.base + '/products?exact_code=TINTO', 'GET', undefined, f.root), 200).total,
    0,
  );
  assert.equal(
    status(await f.api(f.base + '/products?exact_code=2100000000014', 'GET', undefined, f.root), 200).total,
    1,
  );
  const path = '/products/' + p.id;
  for (const aliases of [['java', ' java '], []]) {
    const result = status(await f.api(path, 'PATCH', { search_aliases: aliases }, f.root), 200);
    assert.deepEqual(result.search_aliases, aliases.length ? ['JAVA'] : []);
    assert.equal(status(await f.request(web + 'java'), 200).total, aliases.length ? 1 : 0);
    assert.equal(status(await f.request(web + 'tinto'), 200).total, 0);
  }
  for (const digits of [8, 13]) {
    const { barcode } = status(
      await f.api(f.base + '/products/next-barcode?digits=' + digits, 'GET', undefined, f.root),
      200,
    );
    assert.equal(barcode.length, digits);
    assert.equal([...barcode].reverse().reduce((sum, v, i) => sum + Number(v) * (i % 2 ? 3 : 1), 0) % 10, 0);
  }
});

test('group CRUD, atomic branch membership, and managed public logo replacement and removal', async (t) => {
  const f = await fixture(t);
  const editor = await f.collaborator(['inventario_catalogo']);
  const cashier = await f.collaborator(['pos'], ['productos.ver']);
  const products = await Promise.all(
    [1, 2].map(() => f.create(f.base + '/products/full', f.fullInput({ brand: null }))),
  );
  const foreign = await f.create('/stores/' + f.other.id + '/products/full', f.fullInput());
  const ids = products.map((p) => p.id);
  const api = (path: string, method = 'GET', data?: unknown) => f.api(path, method, data, editor, f.store.id);
  for (const [table, field] of [
    ['brands', 'brand_id'],
    ['categories', 'category_id'],
  ] as const) {
    const group = status(await api('/' + table, 'POST', { name: 'Local' }), 201);
    const path = '/' + table + '/' + group.id;
    if (table === 'brands') status(await api('/brands', 'POST', { name: 'LOCAL' }), 409);
    status(await f.api(path, 'PATCH', { name: 'X' }, cashier, f.store.id), 403);
    assert.equal(status(await api(path), 200).name, 'Local');
    status(await api(path + '/products', 'PATCH', { product_ids: [...ids, foreign.id], assign: true }), 404);
    const count = async () => status(await api(f.base + '/products?' + field + '=' + group.id), 200).total;
    assert.equal(await count(), 0);
    for (const assign of [true, false, true]) {
      status(await api(path + '/products', 'PATCH', { product_ids: ids, assign }), 200);
      assert.equal(await count(), assign ? 2 : 0);
      assert.equal(
        status(await api(f.base + '/products?' + field + '=' + group.id + '&exclude_group=true'), 200).total,
        assign ? 0 : 2,
      );
    }
    status(await api(path, 'PATCH', { name: 'Renombrada' }), 200);
    if (table === 'brands') {
      const png = await sharp({ create: { width: 12, height: 10, channels: 3, background: 'teal' } })
        .png()
        .toBuffer();
      const upload = async (bytes: Buffer) => {
        const form = new FormData();
        form.set('image', new Blob([new Uint8Array(bytes)], { type: 'image/png' }), 'logo.png');
        return api(path + '/logo', 'POST', form);
      };
      status(await upload(Buffer.from('invalid')), 400);
      let previous = '';
      for (let i = 0; i < 2; i++) {
        const logo = status(await upload(png), 200).logo_url;
        assert.match(logo, /^\/uploads\/products\/[a-f0-9-]+\.png$/);
        assert.equal((await f.request(logo)).status, 200);
        if (previous) assert.equal((await f.request(previous)).status, 404);
        previous = logo;
        const data = status(await f.request('/api/public/v1' + f.base + '/products?q=renombrada'), 200);
        assert.equal(data.total, 2);
        assert.equal(data.items[0].brand_name, 'Renombrada');
        assert.equal(data.items[0].brand_logo_url, logo);
      }
      status(await api(path + '/logo', 'DELETE'), 200);
      assert.equal((await f.request(previous)).status, 404);
    }
    status(await api(path, 'DELETE'), 200);
    status(await api(path), 404);
    assert.equal(
      await scalar(f.pool, `SELECT count(*) FROM products WHERE id=ANY($1) AND ${field} IS NULL`, [ids]),
      2,
    );
  }
});

// Decode PDFKit text operators so that a valid signature alone cannot pass a privacy check.
function pdfText(bytes: Buffer) {
  let text = '';
  for (const match of bytes.toString('latin1').matchAll(/stream\n([\s\S]*?)\nendstream/g)) {
    const stream = inflateSync(Buffer.from(match[1]!, 'latin1')).toString('latin1');
    for (const part of stream.matchAll(/<([a-fA-F0-9]+)>/g))
      text += Buffer.from(part[1]!, 'hex').toString('latin1');
  }
  return text;
}
test('real XLSX and PDF files enforce branch, cost visibility, status, search and attachment headers', async (t) => {
  const f = await fixture(t);
  const reader = await f.collaborator(['inventario_catalogo']);
  const buyer = await f.collaborator(['gastos']);
  const create = (branch: string, name: string, initial_stock: number) =>
    f.create(
      '/stores/' + branch + '/products/full',
      f.fullInput({ name, initial_stock, search_aliases: ['oculto'] }),
    );
  await create(f.store.id, 'LOCAL XYZ', 1);
  await create(f.store.id, 'AGOTADO', 0);
  await create(f.other.id, 'OTRA SUCURSAL', 1);
  const path = '/api/v2/branches/' + f.store.id + '/products/export?format=';
  assert.equal((await fetch(f.rootUrl + path + 'pdf')).status, 401);
  const deniedRole = await f.collaborator(['caja']);
  assert.equal((await f.request(path + 'pdf', 'GET', undefined, deniedRole)).status, 403);
  const finance = await f.collaborator(['inventario_catalogo', 'finanzas_tienda']);
  for (const actor of [f.root, reader, buyer, finance]) {
    const headers = { Authorization: 'Bearer ' + actor.token };
    for (const format of ['xlsx', 'pdf']) {
      const response = await fetch(f.rootUrl + path + format + '&q=oculto&status=STOCK_BAJO', { headers });
      assert.equal(response.status, 200);
      assert.equal(
        response.headers.get('content-type'),
        format === 'xlsx'
          ? 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet'
          : 'application/pdf',
      );
      assert.match(
        response.headers.get('content-disposition')!,
        new RegExp('attachment; filename=".*[.]' + format + '"'),
      );
      const bytes = Buffer.from(await response.arrayBuffer());
      assert.equal(
        bytes.subarray(0, format === 'xlsx' ? 2 : 5).toString(),
        format === 'xlsx' ? 'PK' : '%PDF-',
      );
      const data =
        format === 'xlsx' ? strFromU8(unzipSync(bytes)['xl/worksheets/sheet1.xml']!) : pdfText(bytes);
      assert.match(data, /LOCAL XYZ/);
      assert.doesNotMatch(data, /OTRA SUCURSAL|AGOTADO|OCULTO/);
      assert.equal(data.includes('Costo unitario'), actor !== reader);
      assert.equal(data.includes('Valorización'), actor !== reader);
      if (format === 'xlsx') {
        assert.match(data, /autoFilter/);
        assert.match(data, /state="frozen"/);
      } else assert.match(data, /Página 1 de 1/);
    }
  }
  const denied = await f.request(
    '/api/v2/branches/' + f.other.id + '/products/export?format=xlsx',
    'GET',
    undefined,
    reader,
  );
  assert.equal(denied.status, 403);
});

test('after day seven only purchase intake creates a new code and carries brand and aliases into POS search', async (t) => {
  const f = await fixture(t);
  const brand = await f.create('/brands', { name: 'Cumbre' });
  const buyer = await f.collaborator(['gastos']);
  const seller = await f.collaborator(['pos'], ['productos.ver']);
  await f.pool.query("UPDATE stores SET created_at=now()-interval '8 days' WHERE id=$1", [f.store.id]);
  status(await f.api(f.base + '/products/next-barcode', 'GET', undefined, f.root), 403);
  const { barcode } = status(
    await f.api(f.base + '/expenses/next-barcode?digits=8', 'GET', undefined, buyer),
    200,
  );
  const purchase = {
    operation_id: crypto.randomUUID(),
    expense_type: 'COMPRA_MERCADERIA',
    payment_source: 'ADMINISTRACION',
    items: [
      {
        product: {
          barcode,
          name: 'Producto local',
          brand_id: brand.id,
          search_aliases: ['pampa', ' PAMPA ', ''],
        },
        quantity: 4,
        unit_cost_cents: 215,
        sale_price_cents: 395,
      },
    ],
  };
  status(await f.api(f.base + '/expenses', 'POST', purchase, buyer), 201);
  for (const session of [buyer, seller]) {
    const data = status(
      await f.api(
        f.base + '/products?q=pampa' + (session === seller ? '&for_sale=true' : ''),
        'GET',
        undefined,
        session,
      ),
      200,
    );
    assert.equal(data.total, 1);
    assert.equal(data.items[0].brand_name, 'Cumbre');
    assert.equal(data.items[0].stock, 4);
    assert.deepEqual(data.items[0].search_aliases, ['PAMPA']);
  }
});
