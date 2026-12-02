import type pg from 'pg';
import type { Request } from 'express';
import { one, rows, scalar, transaction, type DB, type PoolClient } from '../db/index.js';
import { forbidden, unauthorized, bad, missing } from '../utils/errors.js';
import { uuid } from '../utils/validation.js';
export interface Actor {
  id: string;
  username: string;
  full_name: string;
  system_role: 'SUPER_ADMIN' | 'ECONOMISTA' | 'NONE';
  session_version: number;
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
export function economist(a: Actor): void {
  if (a.system_role !== 'ECONOMISTA') throw forbidden();
}
export function reader(a: Actor): void {
  if (!['SUPER_ADMIN', 'ECONOMISTA'].includes(a.system_role)) throw forbidden();
}
export async function permissions(db: DB, actor: Actor, store: string | null): Promise<Set<string>> {
  let result;
  if (actor.system_role === 'SUPER_ADMIN')
    result = await rows(db, 'SELECT key FROM permissions ORDER BY key');
  else if (actor.system_role === 'ECONOMISTA')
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
  return new Set(result.map((r) => r.key as string));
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
  if (store) await ensureStore(db, store);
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
export async function lockStore(tx: PoolClient, store: string): Promise<void> {
  await one(tx, 'SELECT id FROM stores WHERE id=$1 AND is_active FOR UPDATE', [store]);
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
      await lockStore(tx, scope.store);
      scope.permissions = await permissions(tx, scope.actor, scope.store);
      if (permission && !scope.permissions.has(permission)) throw forbidden();
    }
    return body(tx);
  });
}
