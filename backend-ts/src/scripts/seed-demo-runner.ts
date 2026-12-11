import type pg from 'pg';
import { once } from 'node:events';
import { loadConfig, type Config } from '../config/index.js';
import { createPool, rows, one } from '../db/index.js';
import { migrate } from '../db/migrator.js';
import { bootstrap, token, verifyElevation } from '../services/auth.js';
import type { Actor } from '../services/access.js';
import { createApp } from '../app.js';

export const DEMO_PURCHASE_IDS = [
  'b7f07fa1-72ed-532a-9a8f-4209e0080001',
  'b7f07fa1-72ed-532a-9a8f-4209e0080002',
] as const;
export const demoProducts = [
  ['Agua mineral 625 ml', 0, 150, 250],
  ['Gaseosa 1.5 L', 0, 480, 650],
  ['Jugo de naranja 1 L', 0, 420, 590],
  ['Arroz superior 1 kg', 1, 340, 460],
  ['Azúcar rubia 1 kg', 1, 310, 430],
  ['Aceite vegetal 1 L', 1, 680, 850],
  ['Leche evaporada 400 g', 1, 330, 450],
  ['Detergente 800 g', 2, 650, 890],
  ['Lavavajillas 500 g', 2, 390, 550],
  ['Lejía 1 L', 2, 250, 380],
  ['Jabón de tocador 90 g', 3, 180, 290],
  ['Pasta dental 90 g', 3, 420, 620],
] as const;
export function demoBarcode(index: number): string {
  const base = `20000000${String(index + 1).padStart(4, '0')}`;
  const sum = [...base].reduce((n, c, i) => n + Number(c) * (i % 2 ? 3 : 1), 0);
  return base + ((10 - (sum % 10)) % 10);
}
const cashier = [
  'pos.vender',
  'pos.ver_pedidos_web',
  'caja.abrir_cerrar',
  'caja.registrar_gasto',
  'productos.ver',
];
const warehouse = [
  'productos.ver',
  'productos.crear',
  'inventario.ver',
  'inventario.ingresar_compra',
  'inventario.ajustar',
  'inventario.ver_kardex',
];

/** Read-only discovery; every domain mutation goes through authenticated production routes. */
export async function seedDemo(pool: pg.Pool, config: Config): Promise<void> {
  if (process.env.NODE_ENV === 'production') throw new Error('PROHIBIDO sembrar datos demo en producción.');
  if (config.DATABASE_MAX_CONNECTIONS < 2)
    throw new Error('seed:demo requiere DATABASE_MAX_CONNECTIONS >= 2');
  // Session lock serializes concurrent seeds without holding the financial transaction lock.
  const lock = await pool.connect();
  let server: ReturnType<ReturnType<typeof createApp>['listen']> | undefined;
  try {
    await lock.query('SELECT pg_advisory_lock(72026020)');
    await bootstrap(pool, config);
    const admin = await one<Actor>(
      pool,
      "SELECT * FROM users WHERE system_role='SUPER_ADMIN' AND is_active ORDER BY created_at,id LIMIT 1",
    );
    server = createApp(config, pool).listen(0, '127.0.0.1');
    await once(server, 'listening');
    const address = server.address();
    if (!address || typeof address === 'string') throw new Error('No se pudo abrir la API local');
    const origin = `http://127.0.0.1:${address.port}/api/v2`;
    const elevations = new Map<string, string>();
    async function api(path: string, body: unknown, actor = admin, store?: string, method = 'POST') {
      if (actor.system_role !== 'NONE' && !elevations.has(actor.id)) {
        const password =
          actor.system_role === 'SUPER_ADMIN' ? config.BOOTSTRAP_ADMIN_PASS : 'Economista2026!';
        if (!password)
          throw new Error('Configura la contraseña del administrador para confirmar la carga demo');
        elevations.set(actor.id, (await verifyElevation(pool, config, actor, password)).elevation_token);
      }
      const response = await fetch(origin + path, {
        method,
        headers: {
          'Content-Type': 'application/json',
          ...(elevations.has(actor.id) ? { 'X-Elevation-Token': elevations.get(actor.id)! } : {}),
          Authorization: `Bearer ${token(config, actor)}`,
          ...(store ? { 'X-Store-Id': store } : {}),
        },
        body: JSON.stringify(body),
        signal: AbortSignal.timeout(30_000),
      });
      const data = (await response.json()) as Record<string, any>;
      if (!response.ok)
        throw new Error(`${path}: HTTP ${response.status} ${data.error?.message ?? 'rechazado'}`);
      return data;
    }
    function compatible(row: Record<string, any>, expected: Record<string, unknown>, label: string) {
      if (row.is_active === false || Object.entries(expected).some(([k, v]) => row[k] !== v))
        throw new Error(`${label} ya existe con datos incompatibles o inactivo; no se sobrescribe.`);
      return row;
    }
    const economist = (await rows(pool, 'SELECT * FROM users WHERE username=$1', ['economista']))[0];
    if (economist)
      compatible(economist, { system_role: 'ECONOMISTA', full_name: 'Economista Auditor' }, 'economista');
    else {
      const governor =
        (
          await rows<Actor>(
            pool,
            "SELECT * FROM users WHERE system_role='ECONOMISTA' AND is_active ORDER BY created_at,id LIMIT 1",
          )
        )[0] ?? admin;
      await api(
        '/governance/economistas',
        { username: 'economista', full_name: 'Economista Auditor', password: 'Economista2026!' },
        governor,
      );
    }
    const stores: Record<string, any>[] = [];
    for (const [i, name] of ['Sucursal Centro', 'Sucursal Norte'].entries()) {
      const data = { code: `T00${i + 1}`, name, receipt_series: `B00${i + 1}` };
      const prior = (await rows(pool, 'SELECT * FROM stores WHERE code=$1', [data.code]))[0];
      stores.push(
        prior
          ? compatible(prior, data, data.code)
          : await api('/stores', {
              ...data,
              address: i ? 'Av. Túpac Amaru 1200, Lima (demo)' : 'Av. Arequipa 100, Lima (demo)',
              phone: i ? '015550102' : '015550101',
            }),
      );
    }
    const management = (
      await rows(pool, "SELECT key FROM permissions WHERE key <> 'dashboard.consolidado_global' ORDER BY key")
    ).map((p) => p.key as string);
    const roleSets = [
      [
        ['Administrador de Tienda', management],
        ['Cajero', cashier],
        ['Almacenero', warehouse],
      ],
      [
        ['Encargado de Tienda', management],
        ['Vendedor POS', cashier],
      ],
    ] as const;
    const roles = new Map<string, string>();
    for (const [i, definitions] of roleSets.entries()) {
      const store = stores[i]!;
      for (const [name, permission_keys] of definitions) {
        let role = (
          await rows(pool, 'SELECT * FROM store_roles WHERE store_id=$1 AND name=$2', [store.id, name])
        )[0];
        if (role) {
          compatible(role, {}, name);
          const keys = (
            await rows(
              pool,
              'SELECT permission_key FROM store_role_permissions WHERE role_id=$1 ORDER BY permission_key',
              [role.id],
            )
          ).map((p) => p.permission_key);
          if (JSON.stringify(keys) !== JSON.stringify([...permission_keys].sort()))
            throw new Error(`Permisos existentes incompatibles: ${name}`);
        } else role = await api(`/stores/${store.id}/roles`, { name, permission_keys });
        roles.set(`${i}:${name}`, role.id);
      }
    }
    const users: Actor[] = [];
    for (const [username, full_name, index, roleName] of [
      ['admin.centro', 'Administrador Centro', 0, 'Administrador de Tienda'],
      ['cajero1', 'Cajero Centro', 0, 'Cajero'],
      ['almacen1', 'Almacenero Centro', 0, 'Almacenero'],
      ['vendedor.norte', 'Vendedor Norte', 1, 'Vendedor POS'],
      ['admin.norte', 'Administrador Norte', 1, 'Encargado de Tienda'],
    ] as const) {
      const prior = (await rows(pool, 'SELECT * FROM users WHERE username=$1', [username]))[0];
      const user = prior
        ? compatible(prior, { system_role: 'NONE', full_name }, username)
        : await api('/users', { username, full_name, password: 'TiendaDemo2026!', system_role: 'NONE' });
      users.push(user as Actor);
      await assign(user.id, stores[index]!.id, roles.get(`${index}:${roleName}`)!);
    }
    async function assign(user: string, store: string, role: string) {
      const prior = (
        await rows(pool, 'SELECT * FROM user_store_assignments WHERE user_id=$1 AND store_id=$2', [
          user,
          store,
        ])
      )[0];
      if (prior) compatible(prior, { role_id: role }, 'Asignación demo');
      else await api(`/stores/${store}/assignments`, { user_id: user, role_id: role });
    }
    // Each collaborator belongs to exactly one branch.
    const categories: string[] = [];
    for (const name of ['Bebidas', 'Abarrotes', 'Limpieza', 'Cuidado Personal']) {
      const prior = (await rows(pool, 'SELECT * FROM categories WHERE name=$1', [name]))[0];
      categories.push((prior ? compatible(prior, {}, name) : await api('/categories', { name })).id);
    }
    const products: Record<string, any>[] = [];
    for (const [i, [name, category]] of demoProducts.entries()) {
      const data = {
        sku: `SKU-${String(i + 1).padStart(3, '0')}`,
        barcode: demoBarcode(i),
        name: name.trim().toUpperCase(),
        category_id: categories[category],
      };
      const prior = (await rows(pool, 'SELECT * FROM products WHERE sku=$1', [data.sku]))[0];
      products.push(prior ? compatible(prior, data, data.sku) : await api('/products', data));
    }
    for (const [i, store] of stores.entries()) {
      for (const [p, product] of products.entries()) {
        const data = { sale_price_cents: demoProducts[p]![3] + i * 30, min_stock: 5, is_available_web: true };
        const prior = (
          await rows(pool, 'SELECT * FROM store_products WHERE store_id=$1 AND product_id=$2', [
            store.id,
            product.id,
          ])
        )[0];
        // Preserve later manual price changes and real stock when rerunning the seed.
        if (!prior)
          await api(
            `/stores/${store.id}/products/${product.id}`,
            data,
            users[i === 0 ? 0 : 4],
            undefined,
            'PUT',
          );
      }
      await api(
        `/stores/${store.id}/inventory/purchases`,
        {
          operation_id: DEMO_PURCHASE_IDS[i],
          notes: 'Compra inicial demo v1',
          items: products.map((p, j) => ({
            product_id: p.id,
            quantity: 24,
            unit_cost_cents: demoProducts[j]![2],
          })),
        },
        users[i === 0 ? 0 : 4],
      );
    }
  } finally {
    try {
      if (server?.listening)
        await new Promise<void>((resolve, reject) => {
          server!.close((e) => (e ? reject(e) : resolve()));
          server!.closeIdleConnections();
        });
    } finally {
      try {
        await lock.query('SELECT pg_advisory_unlock(72026020)');
      } finally {
        lock.release();
      }
    }
  }
}
export async function runSeedCli(): Promise<void> {
  if (process.env.NODE_ENV === 'production') throw new Error('PROHIBIDO sembrar datos demo en producción.');
  const config = loadConfig();
  const pool = createPool(config);
  const owner = createPool(config, config.MIGRATION_DATABASE_URL ?? config.DATABASE_URL);
  try {
    const identity =
      'SELECT current_database() AS db,current_schema() AS schema,inet_server_addr() AS host,inet_server_port() AS port';
    if (JSON.stringify(await one(pool, identity)) !== JSON.stringify(await one(owner, identity)))
      throw new Error('Migración y runtime deben apuntar a la misma base/esquema');
    await migrate(owner);
    await seedDemo(pool, config);
    console.log(
      'Demo lista: 2 tiendas, 4 colaboradores, 12 productos; compras iniciales verificadas sin duplicar. Las contraseñas existentes se conservan.',
    );
  } finally {
    await owner.end();
    await pool.end();
  }
}
