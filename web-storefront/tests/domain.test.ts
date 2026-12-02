import { test } from "node:test";
import assert from "node:assert/strict";
import {
  cartTotal,
  formatPEN,
  normalizePhone,
  validateBody,
  type Product,
} from "../src/lib/domain";
import { key } from "../src/lib/storage";
const product = { sale_price_cents: 10 } as Product;
test("integer cents formatting is exact, including maximum safe cents", () => {
  assert.equal(formatPEN(1550), "S/ 15.50");
  assert.equal(formatPEN(1), "S/ 0.01");
  assert.equal(formatPEN(9007199254740991), "S/ 90071992547409.91");
  assert.throws(() => formatPEN(1.2));
  assert.throws(() => formatPEN(-1));
});
test("cart multiplication and sum are checked integers", () => {
  assert.equal(
    cartTotal([
      { product, quantity: 3 },
      { product: { ...product, sale_price_cents: 20 }, quantity: 1 },
    ]),
    50,
  );
  assert.throws(() =>
    cartTotal([
      {
        product: { ...product, sale_price_cents: Number.MAX_SAFE_INTEGER },
        quantity: 2,
      },
    ]),
  );
});
test("phones match public validation, not just a digit count", () => {
  assert.equal(normalizePhone("+51 (987) 654-321"), "51987654321");
  for (const p of [
    "123456",
    "1234567890123456",
    "abc987654321",
    "９８７６５４３２１",
  ])
    assert.throws(() => normalizePhone(p));
});
test("store keys isolate both store and configured API origin", () => {
  assert.notEqual(key("one"), key("two"));
  assert.match(key("one"), /http:\/\/127.0.0.1:3001:store:one$/);
});
test("checkout rejects empty customer and empty order", () => {
  assert.throws(() =>
    validateBody({
      client_order_ref: "",
      customer_name: " ",
      customer_phone: "987654321",
      customer_doc: null,
      delivery_notes: null,
      payment_provider: "YAPE",
      items: [],
    }),
  );
});
