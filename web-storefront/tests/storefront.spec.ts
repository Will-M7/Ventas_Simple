import { test, expect } from "@playwright/test";
const id = "11111111-1111-4111-8111-111111111111";
test("store isolation, stock controls, immutable retry, receipt and tracking", async ({
  page,
  request,
}, testInfo) => {
  await request.get("http://127.0.0.1:3001/test/reset");
  await page.goto("/");
  await expect(
    page.getByRole("heading", { name: "¿En qué sucursal comprarás?" }),
  ).toBeVisible();
  await page.screenshot({
    path: `test-results/${testInfo.project.name}-stores.png`,
    fullPage: true,
  });
  await page
    .getByRole("link")
    .filter({
      has: page.getByRole("heading", { name: "Sucursal Centro", exact: true }),
    })
    .click();
  await expect(
    page.getByRole("heading", { name: "Explora tu tienda" }),
  ).toBeVisible();
  await expect(
    page.getByRole("button", { name: "Agotado", exact: true }),
  ).toBeDisabled();
  const coffee = page.locator("article").filter({
    has: page.getByRole("heading", { name: "Café de origen 250 g" }),
  });
  await coffee.getByRole("button", { name: "Agregar", exact: true }).click();
  await page.evaluate(() => window.scrollTo(0, 0));
  await page.screenshot({
    path: `test-results/${testInfo.project.name}-catalog.png`,
    fullPage: true,
  });
  await page.getByRole("link", { name: "Cambiar sucursal" }).click();
  await page
    .getByRole("link")
    .filter({
      has: page.getByRole("heading", {
        name: "Sucursal Miraflores",
        exact: true,
      }),
    })
    .click();
  await page.getByRole("button", { name: /Mi carrito/ }).click();
  await expect(
    page.getByRole("heading", { name: "Tu carrito espera tus favoritos" }),
  ).toBeVisible();
  await page.getByRole("button", { name: "Cerrar carrito" }).click();
  await page.goto(`/tienda/${id}`);
  await page.getByRole("button", { name: /Mi carrito/ }).click();
  await expect(
    page.getByRole("dialog").getByText("Café de origen 250 g"),
  ).toBeVisible();
  await page.getByRole("link", { name: "Continuar con mi pedido" }).click();
  await expect(
    page.getByRole("heading", { name: "Finaliza tu pedido" }),
  ).toBeVisible();
  await page.getByLabel("Nombre completo").fill("Cliente de Prueba");
  await page.getByLabel("Teléfono", { exact: false }).fill("987 654 321");
  let dropped = false;
  await page.route("**/api/public/v1/stores/*/orders", async (route) => {
    if (!dropped) {
      dropped = true;
      await route.fetch();
      await route.abort("failed");
    } else await route.continue();
  });
  await page
    .getByRole("button", { name: "Crear pedido pendiente de pago" })
    .click();
  await expect(
    page.getByRole("button", { name: "Reintentar el mismo pedido" }),
  ).toBeVisible();
  await expect(page.getByLabel("Nombre completo")).toBeDisabled();
  await page
    .getByRole("button", { name: "Reintentar el mismo pedido" })
    .click();
  await expect(
    page.getByRole("heading", { name: "¡Gracias por elegir cerca!" }),
  ).toBeVisible();
  const posts = await (
    await request.get("http://127.0.0.1:3001/test/posts")
  ).json();
  expect(posts).toHaveLength(2);
  expect(posts[0]).toEqual(posts[1]);
  expect(posts[0].client_order_ref).toMatch(/^[\da-f-]{14}4/);
  await page.screenshot({
    path: `test-results/${testInfo.project.name}-confirmation.png`,
    fullPage: true,
  });
  await page.getByRole("link", { name: "Seguir estado del pedido" }).click();
  await expect(
    page.getByRole("heading", { name: "Pendiente de pago", exact: true }),
  ).toBeVisible();
  await page.screenshot({
    path: `test-results/${testInfo.project.name}-tracking.png`,
    fullPage: true,
  });
  expect(
    await page.evaluate(
      () => document.documentElement.scrollWidth <= window.innerWidth,
    ),
  ).toBe(true);
});

test("validation, stock rejection and rate limit keep the reference and permit correction", async ({
  page,
  request,
}) => {
  await request.get("http://127.0.0.1:3001/test/reset");
  await page.goto(`/tienda/${id}`);
  await page
    .locator("article")
    .filter({
      has: page.getByRole("heading", { name: "Café de origen 250 g" }),
    })
    .getByRole("button", { name: "Agregar", exact: true })
    .click();
  await page.goto(`/tienda/${id}/checkout`);
  await page.getByLabel("Nombre completo").fill("Cliente");
  await page.getByLabel("Teléfono", { exact: false }).fill("123456");
  await page
    .getByRole("button", { name: "Crear pedido pendiente de pago" })
    .click();
  await expect(page.locator(".notice.error[role=alert]")).toContainText(
    "7 a 15",
  );
  await page.getByLabel("Teléfono", { exact: false }).fill("987654321");
  const bodies: unknown[] = [];
  let status = 409;
  await page.route("**/api/public/v1/stores/*/orders", async (route) => {
    bodies.push(route.request().postDataJSON());
    await route.fulfill({
      status,
      contentType: "application/json",
      body: JSON.stringify({
        error: {
          message:
            status === 409
              ? "Stock informativo insuficiente para producto"
              : "Revisa tus datos",
        },
      }),
    });
  });
  for (const next of [409, 422, 400, 429]) {
    status = next;
    await page
      .getByRole("button", { name: "Crear pedido pendiente de pago" })
      .click();
    await expect(page.locator(".notice.error[role=alert]")).toContainText(
      next === 409
        ? "Stock informativo"
        : next === 429
          ? "Espera un minuto"
          : "Revisa tus datos",
    );
    await expect(page.getByLabel("Nombre completo")).toBeEnabled();
  }
  expect(
    new Set(
      bodies.map((b) => (b as { client_order_ref: string }).client_order_ref),
    ).size,
  ).toBe(1);
});

test("tracking shows every public status and hides automatic refresh when ended", async ({
  page,
}) => {
  const statuses = [
    "PENDIENTE_PAGO",
    "PAGADO_RESERVADO",
    "LISTO_RECOJO",
    "ENTREGADO",
    "EXPIRADO",
    "CANCELADO",
  ];
  let status = statuses[0];
  await page.route("**/api/public/v1/orders/*", (route) =>
    route.fulfill({
      status: 200,
      contentType: "application/json",
      body: JSON.stringify({
        id: "order",
        order_code: "WEB-0123456789ABCDEFGHJKMNPQRST",
        status,
        total_cents: 1550,
        created_at: new Date().toISOString(),
        expires_at: new Date(Date.now() + 60000).toISOString(),
        paid_at: null,
        store: {
          id,
          code: "CENTRO",
          name: "Sucursal Centro",
          address: "Av. Centro",
          phone: null,
        },
        items: [],
      }),
    }),
  );
  await page.goto("/seguimiento");
  await page
    .getByLabel("Código de pedido")
    .fill("WEB-0123456789ABCDEFGHJKMNPQRST");
  await page.getByLabel("Teléfono de contacto").fill("987654321");
  await page.getByRole("button", { name: "Consultar pedido" }).click();
  for (const [index, next] of statuses.entries()) {
    status = next;
    if (index)
      await page.getByRole("button", { name: "Actualizar estado" }).click();
    if (index < 4) {
      await expect(page.locator(".timeline .current h3")).toHaveText(
        [
          "Pendiente de pago",
          "Pago confirmado",
          "Listo para recoger",
          "Pedido entregado",
        ][index],
      );
    } else
      await expect(page.locator(".ended h2")).toContainText(
        index === 4 ? "venció" : "anulado",
      );
    if (index >= 3)
      await expect(page.getByLabel("Cada 15 segundos")).toHaveCount(0);
  }
});
