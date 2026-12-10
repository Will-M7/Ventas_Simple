import { test } from "node:test";
import assert from "node:assert/strict";
import { api } from "../src/lib/api";
import { emptyBasket, readBasket, writeBasket } from "../src/lib/storage";
import type { OrderBody, Product } from "../src/lib/domain";

const a = "11111111-1111-4111-8111-111111111111";
const b = "22222222-2222-4222-8222-222222222222";
const pid = "44444444-4444-4444-8444-000000000001";
const product: Product = {
  product_id: pid,
  sku: "CAFE",
  name: "Café",
  barcode: null,
  description: null,
  category_id: null,
  category_name: null,
  sale_price_cents: 1550,
  available_stock: 8,
  in_stock: true,
  has_image: false,
};
const body: OrderBody = {
  client_order_ref: "55555555-5555-4555-8555-555555555555",
  customer_name: "Cliente",
  customer_phone: "987654321",
  customer_doc: null,
  delivery_notes: null,
  payment_provider: "YAPE",
  items: [{ product_id: pid, quantity: 1 }],
};
const order = (storeId: string) => ({
  id: "order",
  order_code: "WEB-123",
  status: "PENDIENTE_PAGO",
  total_cents: 1550,
  created_at: "2026-12-10T10:00:00Z",
  expires_at: "2026-12-10T11:00:00Z",
  paid_at: null,
  store: {
    id: storeId,
    code: "T1",
    name: "Sucursal",
    address: null,
    phone: null,
  },
  items: [],
});

test("all public catalog and order calls use the selected branch without shared caches", async (t) => {
  const previous = globalThis.fetch;
  t.after(() => {
    globalThis.fetch = previous;
  });
  const calls: { url: string; options: RequestInit }[] = [];
  globalThis.fetch = async (url, options) => {
    const path = String(url);
    calls.push({ url: path, options: options! });
    const branch = path.includes(a) ? a : b;
    const value = path.includes("/orders")
      ? order(branch)
      : path.includes("/categories")
        ? { items: [] }
        : {
            items: [
              {
                ...product,
                sale_price_cents: branch === a ? 1550 : 1650,
                available_stock: branch === a ? 8 : 2,
              },
            ],
            total: 1,
            limit: 12,
            offset: 0,
          };
    return new Response(JSON.stringify(value), {
      status: 200,
      headers: { "Content-Type": "application/json" },
    });
  };
  for (const branch of [a, b]) {
    await api.categories(branch);
    const catalog = await api.products(branch, new URLSearchParams());
    assert.equal(
      catalog.items[0]!.sale_price_cents,
      branch === a ? 1550 : 1650,
    );
    assert.equal(catalog.items[0]!.available_stock, branch === a ? 8 : 2);
    assert.equal((await api.createOrder(branch, body)).store.id, branch);
  }
  for (const [index, call] of calls.entries()) {
    assert.ok(call.url.includes(`/stores/${index < 3 ? a : b}/`));
    assert.equal(call.options.cache, "no-store");
    assert.equal(call.options.credentials, "omit");
  }
});

test("an order response belonging to another branch is refused", async (t) => {
  const previous = globalThis.fetch;
  t.after(() => {
    globalThis.fetch = previous;
  });
  globalThis.fetch = async () =>
    new Response(JSON.stringify(order(b)), { status: 201 });
  await assert.rejects(api.createOrder(a, body), /sucursal seleccionada/);
});

test("prices, stock, carts and pending order references remain isolated in browser storage", (t) => {
  const storage = Object.getOwnPropertyDescriptor(globalThis, "localStorage");
  const window = Object.getOwnPropertyDescriptor(globalThis, "window");
  const values = new Map<string, string>();
  Object.defineProperty(globalThis, "localStorage", {
    configurable: true,
    value: {
      getItem: (key: string) => values.get(key) ?? null,
      setItem: (key: string, value: string) => values.set(key, value),
    },
  });
  Object.defineProperty(globalThis, "window", {
    configurable: true,
    value: new EventTarget(),
  });
  t.after(() => {
    if (storage) Object.defineProperty(globalThis, "localStorage", storage);
    else Reflect.deleteProperty(globalThis, "localStorage");
    if (window) Object.defineProperty(globalThis, "window", window);
    else Reflect.deleteProperty(globalThis, "window");
  });
  writeBasket(a, {
    ...emptyBasket(),
    cart: [{ product, quantity: 1 }],
    ref: body.client_order_ref,
    pending: body,
  });
  assert.deepEqual(readBasket(b), emptyBasket());
  writeBasket(b, {
    ...emptyBasket(),
    cart: [
      {
        product: { ...product, sale_price_cents: 1650, available_stock: 2 },
        quantity: 2,
      },
    ],
    ref: "66666666-6666-4666-8666-666666666666",
  });
  assert.equal(readBasket(a).cart[0]!.product.sale_price_cents, 1550);
  assert.equal(readBasket(a).cart[0]!.product.available_stock, 8);
  assert.deepEqual(readBasket(a).pending, body);
  assert.equal(readBasket(b).cart[0]!.product.sale_price_cents, 1650);
  assert.equal(readBasket(b).cart[0]!.product.available_stock, 2);
  assert.equal(readBasket(b).pending, null);
  assert.notEqual(readBasket(a).ref, readBasket(b).ref);
});
