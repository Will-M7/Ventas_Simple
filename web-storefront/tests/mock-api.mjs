// Development-only fixture. Production pages never import or fall back to these data.
import http from "node:http";
const sid = "11111111-1111-4111-8111-111111111111",
  sid2 = "22222222-2222-4222-8222-222222222222",
  cid = "33333333-3333-4333-8333-333333333333";
const stores = [
  {
    id: sid,
    code: "CENTRO",
    name: "Sucursal Centro",
    address: "Av. Los Olivos 245, Lima",
    phone: "01 456 7890",
  },
  {
    id: sid2,
    code: "MIRAFLORES",
    name: "Sucursal Miraflores",
    address: "Calle Las Flores 180, Lima",
    phone: "01 456 7891",
  },
];
const names = [
  "Café de origen 250 g",
  "Arroz extra 1 kg",
  "Leche entera 1 L",
  "Aceite vegetal 1 L",
  "Avena integral 500 g",
  "Azúcar rubia 1 kg",
];
const products = names.map((name, i) => ({
  product_id: `44444444-4444-4444-8444-${String(i + 1).padStart(12, "0")}`,
  sku: `PROD-${i + 1}`,
  barcode: i === 0 ? "2026121700184" : null,
  name,
  brand: i === 0 ? "Marca Andina" : null,
  brand_name: i === 0 ? "Marca Andina" : null,
  brand_logo_url:
    i === 0
      ? "/uploads/products/aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee.png"
      : null,
  description: null,
  category_id: cid,
  category_name: "Despensa",
  sale_price_cents: [1550, 580, 490, 1290, 650, 420][i],
  available_stock: i === 5 ? 0 : 8,
  in_stock: i !== 5,
  has_image: i === 0,
}));
function catalog(storeId) {
  if (storeId === sid) return products;
  return [
    { ...products[0], sale_price_cents: 1650, available_stock: 2 },
    {
      ...products[1],
      product_id: "44444444-4444-4444-8444-000000000007",
      name: "Galletas de avena 200 g",
      sale_price_cents: 790,
      available_stock: 3,
    },
  ];
}
let saved = new Map();
let posts = [];
http
  .createServer(async (req, res) => {
    res.setHeader(
      "Access-Control-Allow-Origin",
      `http://localhost:${process.env.E2E_WEB_PORT || 3000}`,
    );
    res.setHeader("Access-Control-Allow-Headers", "Content-Type");
    res.setHeader("Access-Control-Allow-Methods", "GET,POST,OPTIONS");
    res.setHeader("Content-Type", "application/json");
    if (req.method === "OPTIONS") {
      res.writeHead(204).end();
      return;
    }
    const u = new URL(req.url, "http://localhost:3001");
    const p = u.pathname;
    if (p === products[0].brand_logo_url) {
      res.setHeader("Content-Type", "image/png");
      return res.end(
        Buffer.from(
          "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=",
          "base64",
        ),
      );
    }
    let body = "";
    for await (const chunk of req) body += chunk;
    const send = (status, json) => {
      res.writeHead(status);
      res.end(JSON.stringify(json));
    };
    if (p === "/test/reset") {
      saved.clear();
      posts = [];
      return send(200, {});
    }
    if (p === "/test/posts") return send(200, posts);
    if (p === "/api/public/v1/stores") return send(200, { items: stores });
    const storeId = p.match(/^\/api\/public\/v1\/stores\/([^/]+)\//)?.[1];
    if (storeId && !stores.some((s) => s.id === storeId))
      return send(404, { error: { message: "Sucursal no encontrada" } });
    if (p.endsWith("/categories"))
      return send(200, { items: [{ id: cid, name: "Despensa" }] });
    if (p.endsWith("/products")) {
      const items = catalog(storeId).filter(
        (i) =>
          !u.searchParams.get("q") ||
          [
            i.name,
            i.brand_name,
            i.barcode,
            i.category_name,
            i.product_id === products[0].product_id ? "infusión serrana" : null,
          ].some((field) =>
            field
              ?.toLowerCase()
              .includes(u.searchParams.get("q").toLowerCase()),
          ),
      );
      return send(200, { items, total: items.length, limit: 12, offset: 0 });
    }
    if (p.endsWith("/orders") && req.method === "POST") {
      const data = JSON.parse(body);
      posts.push(data);
      const reference = `${storeId}:${data.client_order_ref}`;
      let order = saved.get(reference);
      if (!order) {
        if (
          data.items.some(
            (item) =>
              !catalog(storeId).some(
                (product) =>
                  product.product_id === item.product_id &&
                  item.quantity > 0 &&
                  item.quantity <= product.available_stock,
              ),
          )
        )
          return send(409, {
            error: { message: "Stock informativo insuficiente para producto" },
          });
        order = {
          id: crypto.randomUUID(),
          order_code:
            storeId === sid
              ? "WEB-0123456789ABCDEFGHJKMNPQRST"
              : "WEB-MIRAFLORES0123456789ABCDEFG",
          status: "PENDIENTE_PAGO",
          created_at: new Date().toISOString(),
          expires_at: new Date(Date.now() + 30 * 60 * 1000).toISOString(),
          paid_at: null,
          store: stores.find((s) => p.includes(s.id)),
          items: data.items.map((item) => {
            const product = catalog(storeId).find(
              (p) => p.product_id === item.product_id,
            );
            return {
              product_id: product.product_id,
              name: product.name,
              quantity: item.quantity,
              unit_price_cents: product.sale_price_cents,
              subtotal_cents: product.sale_price_cents * item.quantity,
            };
          }),
        };
        order.total_cents = order.items.reduce(
          (n, i) => n + i.subtotal_cents,
          0,
        );
        saved.set(reference, order);
        return send(201, order);
      }
      return send(200, order);
    }
    if (p.includes("/orders/")) {
      const order = [...saved.values()].find((o) => p.endsWith(o.order_code));
      return order
        ? send(200, order)
        : send(404, { error: { message: "Pedido no encontrado" } });
    }
    return send(404, { error: { message: "No encontrado" } });
  })
  .listen(Number(process.env.E2E_API_PORT || 3001), "127.0.0.1", () =>
    console.log("Fixture public API ready"),
  );
