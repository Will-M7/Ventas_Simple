import type pg from 'pg';
import type { Request } from 'express';
import { one, rows, scalar, transaction, type DB, type PoolClient } from '../db/index.js';
import { forbidden, unauthorized, bad, missing } from '../utils/errors.js';
import { STORE_SCREEN_PERMISSIONS, type GlobalScreen } from '../domain/screens.js';
import { uuid } from '../utils/validation.js';
export interface Actor {
  id: string;
  username: string;
  full_name: string;
  system_role: 'SUPER_ADMIN' | 'ECONOMISTA' | 'NONE';
  session_version: number;
  is_root_admin: boolean;
  global_screens: GlobalScreen[];
  global_role_id: string | null;
  has_google_linked: boolean;
  google_email: string | null;
}
export interface Scope {
  actor: Actor;
  store: string | null;
  permissions: Set<string>;
}
export const can = (s: Scope, permission: string): boolean => s.permissions.has(permission);
export function requirePermission(s: Scope, permission: string): void {
  if (!can(s, permission)) throw forbidden();
}
export function admin(a: Actor): void {
  if (a.system_role !== 'SUPER_ADMIN') throw forbidden();
}
export function hasGlobalScreen(a: Actor, screen: GlobalScreen): boolean {
  return (
    a.is_root_admin ||
    (a.system_role === 'SUPER_ADMIN' && a.global_screens.includes(screen)) ||
    (a.system_role === 'ECONOMISTA' && screen === 'finanzas_globales')
  );
}
export function globalScreen(a: Actor, screen: GlobalScreen): void {
  if (!hasGlobalScreen(a, screen)) throw forbidden();
}
export function economist(a: Actor): void {
  globalScreen(a, 'finanzas_globales');
}
export function reader(a: Actor): void {
  economist(a);
}
export async function permissions(db: DB, actor: Actor, store: string | null): Promise<Set<string>> {
  let result;
  if (actor.system_role === 'SUPER_ADMIN') {
    const granted = new Set<string>();
    if (hasGlobalScreen(actor, 'sucursales'))
      for (const key of [
        'productos.ver',
        'productos.crear',
        'inventario.ingresar_compra',
        'gastos.ver',
        'gastos.registrar',
        'productos.editar_global',
        'dashboard.operativo_tienda',
        'inventario.ver',
        'inventario.ver_kardex',
        'inventario.ajustar',
        'tienda.gestionar_precios',
      ])
        granted.add(key);
    if (hasGlobalScreen(actor, 'usuarios'))
      for (const key of ['tienda.gestionar_roles', 'tienda.gestionar_usuarios']) granted.add(key);
    if (hasGlobalScreen(actor, 'finanzas_globales'))
      for (const key of ['dashboard.finanzas_tienda', 'dashboard.consolidado_global', 'gastos.ver'])
        granted.add(key);
    if (hasGlobalScreen(actor, 'auditoria')) granted.add('gastos.ver');
    return granted;
  } else if (actor.system_role === 'ECONOMISTA')
    result = await rows(
      db,
      "SELECT key FROM permissions WHERE module='dashboard' OR key IN ('caja.ver_historial','inventario.ver','inventario.ver_kardex','productos.ver','personal.ver') ORDER BY key",
    );
  else {
    if (store === null) return new Set();
    const assigned = await scalar<boolean>(
      db,
      'SELECT EXISTS(SELECT 1 FROM user_store_assignments a JOIN store_roles r ON r.id=a.role_id AND r.store_id=a.store_id WHERE a.user_id=$1 AND a.store_id=$2 AND a.is_active AND r.is_active)',
      [actor.id, store],
    );
    if (!assigned) throw forbidden();
    result = await rows(
      db,
      'SELECT p.permission_key AS key FROM user_store_assignments a JOIN store_roles r ON r.id=a.role_id AND r.store_id=a.store_id JOIN store_role_permissions p ON p.role_id=r.id WHERE a.user_id=$1 AND a.store_id=$2 AND a.is_active AND r.is_active ORDER BY p.permission_key',
      [actor.id, store],
    );
  }
  const granted = new Set(result.map((r) => r.key as string));
  if (actor.system_role === 'NONE' && store) {
    const screens = await scalar<string[]>(
      db,
      'SELECT r.screens FROM user_store_assignments a JOIN store_roles r ON r.id=a.role_id AND r.store_id=a.store_id WHERE a.user_id=$1 AND a.store_id=$2 AND a.is_active AND r.is_active',
      [actor.id, store],
    );
    for (const screen of screens)
      for (const key of STORE_SCREEN_PERMISSIONS[screen as keyof typeof STORE_SCREEN_PERMISSIONS] ?? [])
        granted.add(key);
  }
  return granted;
}
export async function ensureStore(db: DB, store: string): Promise<void> {
  if (!(await scalar<boolean>(db, 'SELECT EXISTS(SELECT 1 FROM stores WHERE id=$1 AND is_active)', [store])))
    throw missing();
}
export async function scopeFor(req: Request, db: DB, actor: Actor, pathStore?: string): Promise<Scope> {
  const header = req.get('X-Store-Id');
  const supplied = header === undefined ? null : uuid.parse(header);
  const store = pathStore ? uuid.parse(pathStore) : supplied;
  if (pathStore && supplied && store !== supplied)
    throw bad('X-Store-Id no coincide con store_id de la ruta');
  if (store) {
    if (actor.system_role !== 'NONE') {
      if (!(await scalar<boolean>(db, 'SELECT EXISTS(SELECT 1 FROM stores WHERE id=$1)', [store])))
        throw missing();
    } else await ensureStore(db, store);
  }
  return { actor, store, permissions: await permissions(db, actor, store) };
}
export async function actorLock(tx: PoolClient, actor: Actor): Promise<void> {
  const current = await rows(
    tx,
    'SELECT id FROM users WHERE id=$1 AND is_active AND session_version=$2 FOR SHARE',
    [actor.id, actor.session_version],
  );
  if (!current.length) throw unauthorized();
  await tx.query("SELECT set_config('app.actor_user_id',$1,true)", [actor.id]);
}
export async function lockStore(tx: PoolClient, store: string, includeInactive = false): Promise<void> {
  await one(tx, 'SELECT id FROM stores WHERE id=$1 AND (is_active OR $2) FOR UPDATE', [
    store,
    includeInactive,
  ]);
}
export function write<T>(
  pool: pg.Pool,
  actor: Actor | null,
  body: (tx: PoolClient) => Promise<T>,
  scope?: Scope,
  permission?: string,
): Promise<T> {
  if (scope && permission) requirePermission(scope, permission);
  return transaction(pool, async (tx) => {
    await tx.query('SELECT pg_advisory_xact_lock(72026001)');
    if (actor) await actorLock(tx, actor);
    if (scope?.store) {
      await lockStore(tx, scope.store, scope.actor.system_role === 'SUPER_ADMIN');
      scope.permissions = await permissions(tx, scope.actor, scope.store);
      if (permission && !scope.permissions.has(permission)) throw forbidden();
    }
    return body(tx);
  });
}
