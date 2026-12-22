import { z } from 'zod';

export const GLOBAL_SCREENS = ['sucursales', 'usuarios', 'finanzas_globales', 'auditoria'] as const;
export type GlobalScreen = (typeof GLOBAL_SCREENS)[number];
export const globalScreens = z
  .array(z.enum(GLOBAL_SCREENS))
  .max(4)
  .refine((screens) => new Set(screens).size === screens.length, 'Pantallas duplicadas');
// Explicit screen grants are independent of individual operational permissions.
const inventoryCatalog = [
  'productos.ver',
  'productos.crear',
  'productos.editar_global',
  'inventario.ver',
  'inventario.ver_kardex',
  'inventario.ajustar',
  'tienda.gestionar_precios',
] as const;
const expenses = [
  'productos.ver',
  'gastos.ver',
  'gastos.registrar',
  'inventario.ingresar_compra',
  'caja.registrar_gasto',
] as const;
export const STORE_SCREEN_LABELS = {
  inventario_catalogo: 'Inventario y Catálogo',
  gastos: 'Gastos',
} as const;
export const STORE_SCREEN_PERMISSIONS = {
  pos: ['pos.vender'],
  productos: ['productos.ver'],
  inventario_catalogo: inventoryCatalog,
  inventario: inventoryCatalog,
  catalogo_precios: inventoryCatalog,
  gastos: expenses,
  compras: expenses,
  caja: ['caja.ver_historial'],
  personal: ['personal.ver'],
  usuarios: ['tienda.gestionar_usuarios'],
  roles: ['tienda.gestionar_roles'],
  precios: ['tienda.gestionar_precios'],
  dashboard: ['dashboard.operativo_tienda'],
  finanzas_tienda: ['dashboard.finanzas_tienda'],
  pedidos_web: ['pos.ver_pedidos_web'],
} as const;
export const storeScreens = z
  .array(
    z.enum(
      Object.keys(STORE_SCREEN_PERMISSIONS) as [
        keyof typeof STORE_SCREEN_PERMISSIONS,
        ...Array<keyof typeof STORE_SCREEN_PERMISSIONS>,
      ],
    ),
  )
  .max(Object.keys(STORE_SCREEN_PERMISSIONS).length)
  .refine((screens) => new Set(screens).size === screens.length, 'Pantallas duplicadas')
  .transform((screens) => [
    ...new Set(
      screens.map((screen) =>
        screen === 'inventario' || screen === 'catalogo_precios'
          ? 'inventario_catalogo'
          : screen === 'compras'
            ? 'gastos'
            : screen,
      ),
    ),
  ]);
