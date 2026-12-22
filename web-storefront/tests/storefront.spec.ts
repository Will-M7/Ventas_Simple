import { test, expect } from "@playwright/test";
const fixtureAPI = `http://127.0.0.1:${process.env.E2E_API_PORT || 3001}`;
const id = "11111111-1111-4111-8111-111111111111";
const otherStore = "22222222-2222-4222-8222-222222222222";

test("each branch keeps its own catalog, price, stock, checkout and saved cart", async ({
  page,
  request,
}) => {
  await request.get(`${fixtureAPI}/test/reset`);
  await page.goto(`/tienda/${id}`);
  const coffee = () =>
    page.locator("article").filter({
      has: page.getByRole("heading", { name: "CAFÉ DE ORIGEN 250 G" }),
    });
  await expect(coffee().locator(".price")).toHaveText("S/ 15.50");
  await expect(coffee().locator(".brand-logo")).toHaveAttribute(
    "alt",
    "Marca Andina",
  );
  await expect(coffee()).not.toContainText("Despensa");
  await expect(coffee()).not.toContainText("Marca Andina");
  await expect(coffee().locator(".stock")).toHaveText("8 unidades disponibles");
  await expect(
    page.getByRole("heading", { name: "ARROZ EXTRA 1 KG" }),
  ).toBeVisible();
  await expect(
    page.getByRole("heading", { name: "GALLETAS DE AVENA 200 G" }),
  ).toHaveCount(0);
  await coffee().getByRole("button", { name: "Agregar", exact: true }).click();
  await page.getByRole("link", { name: "Cambiar sucursal" }).first().click();
  await page
    .getByRole("link")
    .filter({
      has: page.getByRole("heading", {
        name: "Sucursal Miraflores",
        exact: true,
      }),
    })
    .click();
  await expect(page).toHaveURL(new RegExp(`/tienda/${otherStore}$`));
  await expect(coffee().locator(".price")).toHaveText("S/ 16.50");
  await expect(coffee().locator(".stock")).toHaveText("2 unidades disponibles");
  await expect(
    page.getByRole("heading", { name: "ARROZ EXTRA 1 KG" }),
  ).toHaveCount(0);
  await expect(
    page.getByRole("heading", { name: "GALLETAS DE AVENA 200 G" }),
  ).toBeVisible();
  await coffee()
    .getByRole("button", { name: /Aumentar cantidad/ })
    .click();
  await expect(
    coffee().getByRole("button", { name: /Aumentar cantidad/ }),
  ).toBeDisabled();
  await coffee().getByRole("button", { name: "Agregar", exact: true }).click();
  await page.getByRole("button", { name: /Mi carrito/ }).click();
  await expect(page.getByRole("dialog")).toContainText("S/ 33.00");
  await page.getByRole("link", { name: "Continuar con mi pedido" }).click();
  await page.getByLabel("Nombre completo").fill("Cliente Miraflores");
  await page.getByLabel("Teléfono", { exact: false }).fill("987654321");
  const posted = page.waitForRequest(
    (req) =>
      req.method() === "POST" &&
      req.url().endsWith(`/stores/${otherStore}/orders`),
  );
  await page
    .getByRole("button", { name: "Crear pedido pendiente de pago" })
    .click();
  expect((await posted).postDataJSON().items).toEqual([
    { product_id: "44444444-4444-4444-8444-000000000001", quantity: 2 },
  ]);
  await expect(
    page.getByRole("heading", { name: "¡Gracias por elegir Mayis!" }),
  ).toBeVisible();
  await expect(page.locator(".confirmation")).toContainText(
    "Sucursal Miraflores",
  );
  await expect(page.locator(".confirmation")).toContainText("S/ 33.00");
  await page.goto(`/tienda/${id}`);
  await page.getByRole("button", { name: /Mi carrito/ }).click();
  await expect(page.getByRole("dialog")).toContainText("S/ 15.50");
  await expect(page.getByRole("dialog")).not.toContainText("S/ 33.00");
});
test("store isolation, stock controls, immutable retry, receipt and tracking", async ({
  page,
  request,
}, testInfo) => {
  await request.get(`${fixtureAPI}/test/reset`);
  await page.addInitScript(() => {
    // Exercise Android LAN HTTP capabilities even on Playwright's secure loopback origin.
    Object.defineProperty(Crypto.prototype, "randomUUID", {
      value: undefined,
      configurable: true,
    });
    Object.defineProperty(Navigator.prototype, "clipboard", {
      value: undefined,
      configurable: true,
    });
  });
  await page.goto("/");
  await expect(
    page.getByRole("heading", { name: "¿En qué sucursal comprarás?" }),
  ).toBeVisible();
  await page.evaluate(() => window.scrollTo({ top: 0, behavior: "instant" }));
  await page.screenshot({
    animations: "disabled",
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
    has: page.getByRole("heading", { name: "CAFÉ DE ORIGEN 250 G" }),
  });
  await coffee.getByRole("button", { name: "Agregar", exact: true }).click();
  await page.evaluate(() => window.scrollTo({ top: 0, behavior: "instant" }));
  await page.screenshot({
    animations: "disabled",
    path: `test-results/${testInfo.project.name}-catalog.png`,
    fullPage: true,
  });
  await page.getByRole("link", { name: "Cambiar sucursal" }).first().click();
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
    page.getByRole("dialog").getByText("CAFÉ DE ORIGEN 250 G"),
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
    page.getByRole("heading", { name: "¡Gracias por elegir Mayis!" }),
  ).toBeVisible();
  await expect(
    page.getByRole("button", { name: "Copiar código" }),
  ).toBeVisible();
  await expect(
    page.getByText("El stock se separará en tienda", { exact: false }),
  ).toBeVisible();
  await page.getByRole("button", { name: "Copiar código" }).click();
  await expect(
    page.getByRole("button", { name: "Copiar código" }),
  ).toContainText("¡Copiado!");
  const posts = await (await request.get(`${fixtureAPI}/test/posts`)).json();
  expect(posts).toHaveLength(2);
  expect(posts[0]).toEqual(posts[1]);
  expect(posts[0].client_order_ref).toMatch(/^[\da-f-]{14}4/);
  await page.evaluate(() => window.scrollTo({ top: 0, behavior: "instant" }));
  await page.screenshot({
    animations: "disabled",
    path: `test-results/${testInfo.project.name}-confirmation.png`,
    fullPage: true,
  });
  await page.getByRole("link", { name: "Seguir mi pedido ahora" }).click();
  await expect(page.getByLabel("Teléfono", { exact: false })).toHaveValue(
    "987654321",
  );
  await expect(
    page.getByRole("heading", { name: "Pendiente de pago", exact: true }),
  ).toBeVisible();
  await expect(
    page.locator(".tracking-result .summary-total strong"),
  ).toHaveText("S/ 15.50");
  await page.evaluate(() => window.scrollTo({ top: 0, behavior: "instant" }));
  await page.screenshot({
    animations: "disabled",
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
  await request.get(`${fixtureAPI}/test/reset`);
  await page.goto(`/tienda/${id}`);
  await page
    .locator("article")
    .filter({
      has: page.getByRole("heading", { name: "CAFÉ DE ORIGEN 250 G" }),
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

test("catalog loading, backend retry, friendly empty state and real branch footer", async ({
  page,
}) => {
  let release!: () => void;
  const wait = new Promise<void>((resolve) => {
    release = resolve;
  });
  let phase: "down" | "empty" | "ready" = "down";
  await page.route("**/api/public/v1/stores/*/products?*", async (route) => {
    if (phase === "down") {
      await wait;
      await route.fulfill({
        status: 503,
        contentType: "application/json",
        body: JSON.stringify({ error: { message: "Servicio no disponible" } }),
      });
    } else if (phase === "empty") {
      await route.fulfill({
        status: 200,
        contentType: "application/json",
        body: JSON.stringify({ items: [], total: 0, limit: 12, offset: 0 }),
      });
    } else await route.continue();
  });
  await page.goto(`/tienda/${id}`);
  await expect(page.getByText("Estamos preparando tu tienda…")).toBeVisible();
  release();
  await expect(page.locator("main").getByRole("alert")).toContainText(
    "Servicio no disponible",
  );
  phase = "empty";
  await page.getByRole("button", { name: "Reintentar", exact: true }).click();
  await expect(
    page.getByRole("heading", { name: "No encontramos esos productos" }),
  ).toBeVisible();
  await expect(page.locator("footer")).toContainText("Sucursal Centro");
  await expect(
    page.locator("footer").getByRole("link", { name: "Cambiar sucursal" }),
  ).toBeVisible();
  phase = "ready";
  await page.getByRole("textbox", { name: "Buscar productos" }).fill("Café");
  await expect(
    page.getByRole("heading", { name: "CAFÉ DE ORIGEN 250 G" }),
  ).toBeVisible();
});

test("search matches private aliases, brand, category, barcode and main name without card labels", async ({
  page,
}) => {
  await page.goto(`/tienda/${id}`);
  const search = page.getByLabel("Buscar productos");
  const coffee = page
    .locator("article")
    .filter({ hasText: "CAFÉ DE ORIGEN 250 G" });
  for (const term of [
    "infusión serrana",
    "Andina",
    "Despensa",
    "2026121700184",
    "Café",
  ]) {
    const response = page.waitForResponse(
      (r) => new URL(r.url()).searchParams.get("q") === term,
    );
    await search.fill(term);
    const data = await (await response).json();
    expect(
      data.items.some(
        (item: { name: string }) =>
          item.name.toUpperCase() === "CAFÉ DE ORIGEN 250 G",
      ),
    ).toBe(true);
    await expect(page.locator("body")).not.toContainText(/infusión serrana/i);
    expect(JSON.stringify(data)).not.toMatch(
      /search_aliases|infusión serrana/i,
    );
    await expect(coffee).toBeVisible();
    await expect(coffee).not.toContainText(
      /infusión serrana|Despensa|Marca Andina/i,
    );
  }
  const logo = coffee.locator(".brand-logo");
  await expect(logo).toHaveCSS("object-fit", "contain");
  await expect(logo).toHaveCSS("top", "10px");
  await expect
    .poll(() => logo.evaluate((img: HTMLImageElement) => img.naturalWidth))
    .toBeGreaterThan(0);
});

test("Mayis artwork, reduced motion and exact rapid cart updates", async ({
  page,
}, testInfo) => {
  await page.emulateMedia({ reducedMotion: "reduce" });
  await page.goto("/");
  await expect(page.locator(".store-card")).toHaveCount(2);
  for (const selector of [".brand-icon img", ".hero-object img"]) {
    const img = page.locator(selector).first();
    await expect
      .poll(() => img.evaluate((el: HTMLImageElement) => el.naturalWidth))
      .toBeGreaterThan(0);
    await expect(img).toHaveCSS("animation-name", "none");
  }
  await expect(page.locator(".store-card").first()).toHaveCSS("opacity", "1");
  expect(
    await page.evaluate(
      () => document.documentElement.scrollWidth <= innerWidth,
    ),
  ).toBe(true);
  await page.evaluate(() => window.scrollTo({ top: 0, behavior: "instant" }));
  await page.screenshot({
    animations: "disabled",
    path: `test-results/${testInfo.project.name}-mayis.png`,
    fullPage: true,
  });
  await page
    .getByRole("link", { name: "Elegir sucursal", exact: true })
    .click();
  await expect(page).toHaveURL(/#sucursales$/);
  await page.locator(".store-card").first().click();
  await page.getByRole("button", { name: "Despensa" }).click();
  await expect(page.locator(".categories .selected")).toHaveText("Despensa");
  await page
    .getByRole("button", { name: "Agregar", exact: true })
    .first()
    .click();
  await page.getByRole("button", { name: /Mi carrito/ }).click();
  const dialog = page.getByRole("dialog");
  await expect(dialog).toHaveCSS("transform", "none");
  const more = dialog.getByRole("button", { name: /Agregar una unidad/ });
  await more.click();
  await more.click();
  await expect(dialog.locator(".summary-total strong")).toHaveText("S/ 46.50");
  await page.keyboard.press("Escape");
  await expect(dialog).not.toBeVisible();
});

test("motion follows the pointer, scroll and an interrupted subtotal update", async ({
  page,
}, testInfo) => {
  await page.emulateMedia({ reducedMotion: "no-preference" });
  await page.goto("/");
  const hero = page.locator(".hero-object img");
  await expect(hero).toHaveCSS("animation-name", "float");
  await expect(page.locator(".store-card").first()).toBeVisible();
  if (testInfo.project.name === "desktop") {
    await page.locator(".hero-intro").hover();
    await expect
      .poll(() =>
        page
          .locator(".hero-scene")
          .evaluate((el) =>
            Number(getComputedStyle(el).getPropertyValue("--x")),
          ),
      )
      .toBeLessThan(-0.1);
  }
  await page
    .getByRole("link", { name: "Elegir sucursal", exact: true })
    .click();
  await expect(page.locator("header")).toHaveClass(/is-scrolled/);
  await expect(page.locator(".store-card").first()).toHaveClass(/revealed/);
  await page.locator(".store-card").first().click();
  await page
    .getByRole("button", { name: "Agregar", exact: true })
    .first()
    .click();
  await page.getByRole("button", { name: /Mi carrito/ }).click();
  const dialog = page.getByRole("dialog");
  await expect(dialog).toHaveCSS("transform", "none");
  const total = dialog.locator(".summary-total strong");
  await expect(total).toHaveText("S/ 15.50");
  await dialog.getByRole("button", { name: /Agregar una unidad/ }).click();
  await dialog.getByRole("button", { name: /Agregar una unidad/ }).click();
  await dialog.getByRole("button", { name: /Quitar una unidad/ }).click();
  await expect(total).toHaveText("S/ 31.00");
  await expect(total.getByRole("group")).toHaveAccessibleName("S/ 31.00");
  await page.emulateMedia({ reducedMotion: "reduce" });
  await expect(dialog).toHaveCSS("transition-duration", "0s");
});
