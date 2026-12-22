import { strict as assert } from "node:assert";
import test from "node:test";
import {
  brandLogoUrl,
  productImageUrl,
  resolveApiOrigin,
} from "../src/lib/api";

test("LAN uses the browser host for omitted and loopback origins", () => {
  for (const value of [
    undefined,
    "",
    "http://localhost:3001",
    "http://127.0.0.1:3001",
  ]) {
    assert.equal(
      resolveApiOrigin(value, "192.168.0.30"),
      "http://192.168.0.30:3001",
    );
  }
  assert.equal(resolveApiOrigin(undefined, "[::1]"), "http://[::1]:3001");
  assert.equal(resolveApiOrigin(undefined), "http://127.0.0.1:3001");
});

test("a legacy LAN address follows the browser after a network change", () => {
  for (const address of ["10.0.2.5", "172.16.0.6", "192.168.1.3"]) {
    const old = `http://${address}:3001`;
    assert.equal(
      resolveApiOrigin("", "192.168.20.7", old),
      "http://192.168.20.7:3001",
    );
    assert.equal(resolveApiOrigin(old, "192.168.20.7"), old);
  }
  assert.equal(
    resolveApiOrigin(undefined, "shop.example.org", "https://api.example.org"),
    "https://api.example.org",
  );
});

test("explicit production origins remain intact and invalid origins are rejected", () => {
  assert.equal(
    resolveApiOrigin("https://api.example.org/", "store.test"),
    "https://api.example.org",
  );
  assert.throws(() =>
    resolveApiOrigin("https://api.example.org/path", "store.test"),
  );
  assert.throws(() => resolveApiOrigin("https://user@localhost", "store.test"));
});

test("product photos follow the LAN origin, refresh after a master update and retain production origins", () => {
  const lan = resolveApiOrigin("http://localhost:3001", "192.168.1.20");
  const path = "/api/public/v1/products/p1/image";
  assert.equal(
    productImageUrl("p1", "v1", lan),
    "http://192.168.1.20:3001" + path + "?v=v1",
  );
  assert.notEqual(
    productImageUrl("p1", "v1", lan),
    productImageUrl("p1", "v2", lan),
  );
  assert.equal(
    productImageUrl(
      "p1",
      null,
      resolveApiOrigin("https://api.example.org", "local"),
    ),
    "https://api.example.org" + path,
  );
});

test("brand logos only resolve managed LAN paths", () => {
  const path = "/uploads/products/aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee.png";
  const base = resolveApiOrigin("http://localhost:3001", "192.168.0.20");
  assert.equal(brandLogoUrl(path, base), "http://192.168.0.20:3001" + path);
  assert.equal(brandLogoUrl("https://example.org" + path), null);
  assert.equal(brandLogoUrl("/uploads/../private.png"), null);
});
