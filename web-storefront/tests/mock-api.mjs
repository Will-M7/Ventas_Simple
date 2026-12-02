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
  barcode: null,
  name,
  description: null,
  category_id: cid,
  category_name: "Despensa",
  sale_price_cents: [1550, 580, 490, 1290, 650, 420][i],
  available_stock: i === 5 ? 0 : 8,
  in_stock: i !== 5,
  has_image: i === 0,
}));
let saved = new Map();
let posts = [];
http
  .createServer(async (req, res) => {
    res.setHeader("Access-Control-Allow-Origin", "http://localhost:3000");
    res.setHeader("Access-Control-Allow-Headers", "Content-Type");
    res.setHeader("Access-Control-Allow-Methods", "GET,POST,OPTIONS");
    res.setHeader("Content-Type", "application/json");
    if (req.method === "OPTIONS") {
      res.writeHead(204).end();
      return;
    }
    const u = new URL(req.url, "http://localhost:3001");
    const p = u.pathname;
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
    if (p.endsWith("/categories"))
      return send(200, { items: [{ id: cid, name: "Despensa" }] });
    if (p.endsWith("/products")) {
      const items = products
        .filter(
          (i) =>
            !u.searchParams.get("q") ||
            i.name
              .toLowerCase()
              .includes(u.searchParams.get("q").toLowerCase()),
        )
        .map((i) =>
          p.includes(sid2)
            ? { ...i, sale_price_cents: i.sale_price_cents + 100 }
            : i,
        );
      return send(200, { items, total: items.length, limit: 12, offset: 0 });
    }
    if (p.endsWith("/orders") && req.method === "POST") {
      const data = JSON.parse(body);
      posts.push(data);
      let order = saved.get(data.client_order_ref);
      if (!order) {
        order = {
          id: crypto.randomUUID(),
          order_code: "WEB-0123456789ABCDEFGHJKMNPQRST",
          status: "PENDIENTE_PAGO",
          created_at: new Date().toISOString(),
          expires_at: new Date(Date.now() + 30 * 60 * 1000).toISOString(),
          paid_at: null,
          store: stores.find((s) => p.includes(s.id)),
          items: data.items.map((item) => {
            const product = products.find(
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
        saved.set(data.client_order_ref, order);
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
  .listen(3001, "127.0.0.1", () =>
    console.log("Fixture public API: http://127.0.0.1:3001"),
  );
