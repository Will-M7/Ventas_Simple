import { z } from 'zod';

export const GLOBAL_SCREENS = ['sucursales', 'usuarios', 'finanzas_globales', 'auditoria'] as const;
export type GlobalScreen = (typeof GLOBAL_SCREENS)[number];
export const globalScreens = z
  .array(z.enum(GLOBAL_SCREENS))
  .max(4)
  .refine((screens) => new Set(screens).size === screens.length, 'Pantallas duplicadas');
// Explicit screen grants are independent of individual operational permissions.
export const STORE_SCREEN_PERMISSIONS = {
  pos: ['pos.vender'],
  productos: ['productos.ver'],
  inventario: ['inventario.ver', 'inventario.ver_kardex'],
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
  .max(11)
  .refine((screens) => new Set(screens).size === screens.length, 'Pantallas duplicadas');
