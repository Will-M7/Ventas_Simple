import type { Router } from 'express';
import { z } from 'zod';
import { randomUUID } from 'node:crypto';
import { type Context, auth, scoped, scope } from './context.js';
import { write, admin, requirePermission, can, type Scope } from '../services/access.js';
import { hashPassword } from '../services/auth.js';
import { validateCreateEconomist } from '../domain/governance.js';
import { audit } from '../services/ledger.js';
import { rows, scalar, one, jsonRows, type PoolClient } from '../db/index.js';
import { uuid, text, password, cents, frequency, optional, page, paged } from '../utils/validation.js';
import { forbidden, bad } from '../utils/errors.js';
const own = (value: object, key: string): boolean => Object.prototype.hasOwnProperty.call(value, key);
const configObject = z.record(z.string(), z.unknown());
const userFields = { username: text(60), full_name: text(200), password };
const roleFields = {
  name: text(120),
  description: optional(z.string()),
  default_pay_amount_cents: cents.default(0),
  pay_frequency: frequency.default('MENSUAL'),
  permission_keys: z.array(z.string()).max(22),
};
const roleProjection =
  "to_jsonb(r)||jsonb_build_object('permission_keys',COALESCE((SELECT jsonb_agg(permission_key ORDER BY permission_key) FROM store_role_permissions WHERE role_id=r.id),'[]'::jsonb))";
async function manageable(tx: PoolClient, s: Scope, id: string): Promise<void> {
  const role = await scalar<string>(tx, 'SELECT system_role FROM users WHERE id=$1 FOR UPDATE', [id]);
  if (role === 'ECONOMISTA') throw forbidden();
  if (s.actor.system_role !== 'SUPER_ADMIN') {
    if (role !== 'NONE' || !s.store) throw forbidden();
    if (
      !(await scalar<boolean>(
        tx,
        'SELECT EXISTS(SELECT 1 FROM user_store_assignments WHERE user_id=$1 AND store_id=$2) AND NOT EXISTS(SELECT 1 FROM user_store_assignments WHERE user_id=$1 AND store_id<>$2 AND is_active)',
        [id, s.store],
      ))
    )
      throw forbidden();
  }
}
async function rolePermissions(tx: PoolClient, s: Scope, id: string, keys: string[]): Promise<void> {
  for (const key of keys) {
    requirePermission(s, key);
    if (!(await scalar<boolean>(tx, 'SELECT EXISTS(SELECT 1 FROM permissions WHERE key=$1)', [key])))
      throw bad('Permiso desconocido');
  }
  await tx.query('DELETE FROM store_role_permissions WHERE role_id=$1', [id]);
  for (const key of keys)
    await tx.query(
      'INSERT INTO store_role_permissions(role_id,permission_key) VALUES($1,$2) ON CONFLICT DO NOTHING',
      [id, key],
    );
}
async function grantable(tx: PoolClient, s: Scope, id: string): Promise<void> {
  await one(tx, 'SELECT id FROM store_roles WHERE id=$1 AND store_id=$2 AND is_active FOR UPDATE', [
    id,
    s.store,
  ]);
  for (const r of await rows(
    tx,
    'SELECT permission_key FROM store_role_permissions WHERE role_id=$1 ORDER BY permission_key',
    [id],
  ))
    requirePermission(s, r.permission_key);
}
/** Only validated server-selected columns enter SQL identifiers. Null patch fields preserve Rust Nullable semantics. */
export async function patchRow(
  tx: PoolClient,
  table: string,
  id: string,
  input: Record<string, unknown>,
  nullable: string[],
  store?: string,
): Promise<Record<string, any>> {
  const allowed: Record<string, string[]> = {
    stores: ['code', 'name', 'address', 'phone', 'receipt_series', 'config', 'is_active'],
    store_roles: ['name', 'description', 'default_pay_amount_cents', 'pay_frequency', 'is_active'],
    products: ['sku', 'barcode', 'name', 'description', 'category_id', 'is_active'],
    user_store_assignments: ['role_id', 'custom_pay_amount_cents', 'pay_frequency', 'is_active'],
  };
  const entries = Object.entries(input).filter(
    ([k, v]) => allowed[table]?.includes(k) && v !== undefined && (v !== null || nullable.includes(k)),
  );
  const args: unknown[] = [id];
  const assignments = entries.map(([k, v]) => {
    args.push(k === 'config' ? JSON.stringify(v) : v);
    return `${k}=$${args.length}`;
  });
  const where = 'id=$1' + (store ? (args.push(store), ` AND store_id=$${args.length}`) : '');
  await one(
    tx,
    `SELECT id FROM ${table} WHERE id=$1${store ? ' AND store_id=$2' : ''} FOR UPDATE`,
    store ? [id, store] : [id],
  );
  if (assignments.length)
    return scalar(
      tx,
      `UPDATE ${table} SET ${assignments.join(',')} WHERE ${where} RETURNING to_jsonb(${table})`,
      args,
    );
  return scalar(
    tx,
    `SELECT to_jsonb(t) FROM ${table} t WHERE ${store ? 'id=$1 AND store_id=$2' : 'id=$1'}`,
    store ? [id, store] : [id],
  );
}
export function adminRoutes(r: Router, c: Context): void {
  const sc = scoped(c),
    base = '/stores/:store_id';
  r.get('/stores', async (req, res) => {
    const a = auth(req);
    res.json({
      items: await jsonRows(
        c.pool,
        "SELECT to_jsonb(s) FROM stores s WHERE ($2='SUPER_ADMIN' OR ($2='ECONOMISTA' AND s.is_active)) OR (s.is_active AND EXISTS(SELECT 1 FROM user_store_assignments a JOIN store_roles r ON r.id=a.role_id AND r.store_id=a.store_id WHERE a.store_id=s.id AND a.user_id=$1 AND a.is_active AND r.is_active)) ORDER BY s.code",
        [a.id, a.system_role],
      ),
    });
  });
  r.post('/stores', async (req, res) => {
    const a = auth(req);
    admin(a);
    const input = z
      .object({
        code: text(20),
        name: text(200),
        address: optional(z.string()),
        phone: optional(z.string()),
        receipt_series: text(10),
        config: configObject.default({}),
      })
      .strict()
      .parse(req.body);
    res.status(201).json(
      await write(c.pool, a, async (tx) => {
        const id = randomUUID(),
          row = await scalar(
            tx,
            'INSERT INTO stores(id,code,name,address,phone,receipt_series,config) VALUES($1,$2,$3,$4,$5,$6,$7) RETURNING to_jsonb(stores)',
            [
              id,
              input.code,
              input.name,
              input.address,
              input.phone,
              input.receipt_series,
              JSON.stringify(input.config),
            ],
          );
        await audit(tx, a.id, id, 'stores.create', 'stores', id);
        return row;
      }),
    );
  });
  r.patch(base, async (req, res) => {
    const a = auth(req);
    admin(a);
    const id = uuid.parse(req.params.store_id),
      header = req.get('X-Store-Id');
    if (header !== undefined && uuid.parse(header) !== id) throw bad('X-Store-Id no coincide con store_id');
    const input = z
      .object({
        code: text(20).nullish(),
        name: text(200).nullish(),
        address: z.string().nullish(),
        phone: z.string().nullish(),
        receipt_series: text(10).nullish(),
        config: configObject.nullish(),
        is_active: z.boolean().nullish(),
      })
      .strict()
      .parse(req.body);
    res.json(
      await write(c.pool, a, async (tx) => {
        const row = await patchRow(tx, 'stores', id, input, ['address', 'phone']);
        await audit(tx, a.id, id, 'stores.update', 'stores', id);
        return row;
      }),
    );
  });
  r.get('/permissions', async (_req, res) => {
    res.json({ items: await jsonRows(c.pool, 'SELECT to_jsonb(p) FROM permissions p ORDER BY module,key') });
  });
  r.post('/governance/economistas', async (req, res) => {
    const a = auth(req);
    if (!['SUPER_ADMIN', 'ECONOMISTA'].includes(a.system_role)) throw forbidden();
    const input = z.object(userFields).strict().parse(req.body),
      hash = await hashPassword(input.password);
    res.status(201).json(
      await write(c.pool, a, async (tx) => {
        const count = await scalar<number>(
          tx,
          "SELECT count(*) FROM users WHERE system_role='ECONOMISTA' AND is_active",
        );
        validateCreateEconomist(a.system_role, count);
        const id = randomUUID(),
          row = await scalar(
            tx,
            "INSERT INTO users(id,username,full_name,password_hash,system_role) VALUES($1,$2,$3,$4,'ECONOMISTA') RETURNING to_jsonb(users)-'password_hash'",
            [id, input.username, input.full_name, hash],
          );
        await audit(tx, a.id, null, 'governance.create_economist', 'users', id, { first: count === 0 });
        return row;
      }),
    );
  });
  r.get('/users', sc, async (req, res) => {
    const s = scope(req);
    requirePermission(s, 'tienda.gestionar_usuarios');
    const p = page(req.query),
      where =
        '$1::uuid IS NULL OR EXISTS(SELECT 1 FROM user_store_assignments a WHERE a.user_id=u.id AND a.store_id=$1)',
      total = await scalar<number>(c.pool, 'SELECT count(*) FROM users u WHERE ' + where, [s.store]);
    res.json(
      paged(
        await jsonRows(
          c.pool,
          "SELECT to_jsonb(u)-'password_hash' FROM users u WHERE " +
            where +
            ' ORDER BY username,id LIMIT $2 OFFSET $3',
          [s.store, p.limit, p.offset],
        ),
        total,
        p,
      ),
    );
  });
  r.post('/users', sc, async (req, res) => {
    const s = scope(req);
    requirePermission(s, 'tienda.gestionar_usuarios');
    const input = z
      .object({ ...userFields, system_role: z.string().default('NONE') })
      .strict()
      .parse(req.body);
    if (
      input.system_role !== 'NONE' &&
      !(input.system_role === 'SUPER_ADMIN' && s.actor.system_role === 'SUPER_ADMIN')
    )
      throw forbidden();
    const hash = await hashPassword(input.password);
    res.status(201).json(
      await write(
        c.pool,
        s.actor,
        async (tx) => {
          const id = randomUUID(),
            row = await scalar(
              tx,
              "INSERT INTO users(id,username,full_name,password_hash,system_role) VALUES($1,$2,$3,$4,$5) RETURNING to_jsonb(users)-'password_hash'",
              [id, input.username, input.full_name, hash, input.system_role],
            );
          await audit(tx, s.actor.id, s.store, 'users.create', 'users', id);
          return row;
        },
        s,
        'tienda.gestionar_usuarios',
      ),
    );
  });
  r.patch('/users/:user_id/status', sc, async (req, res) => {
    const s = scope(req),
      id = uuid.parse(req.params.user_id),
      input = z.object({ is_active: z.boolean() }).strict().parse(req.body);
    res.json(
      await write(
        c.pool,
        s.actor,
        async (tx) => {
          await manageable(tx, s, id);
          const row = await scalar(
            tx,
            "UPDATE users SET is_active=$2 WHERE id=$1 RETURNING to_jsonb(users)-'password_hash'",
            [id, input.is_active],
          );
          await audit(tx, s.actor.id, s.store, 'users.status', 'users', id, input);
          return row;
        },
        s,
        'tienda.gestionar_usuarios',
      ),
    );
  });
  r.post('/users/:user_id/reset-password', sc, async (req, res) => {
    const s = scope(req);
    requirePermission(s, 'tienda.gestionar_usuarios');
    const id = uuid.parse(req.params.user_id),
      input = z.object({ new_password: password }).strict().parse(req.body),
      hash = await hashPassword(input.new_password);
    res.json(
      await write(
        c.pool,
        s.actor,
        async (tx) => {
          await manageable(tx, s, id);
          const row = await scalar(
            tx,
            "UPDATE users SET password_hash=$2 WHERE id=$1 RETURNING to_jsonb(users)-'password_hash'",
            [id, hash],
          );
          await audit(tx, s.actor.id, s.store, 'users.reset_password', 'users', id);
          return row;
        },
        s,
        'tienda.gestionar_usuarios',
      ),
    );
  });
  r.get(base + '/roles', sc, async (req, res) => {
    const s = scope(req);
    requirePermission(s, 'tienda.gestionar_roles');
    res.json({
      items: await jsonRows(
        c.pool,
        'SELECT ' + roleProjection + ' FROM store_roles r WHERE store_id=$1 ORDER BY name,id',
        [s.store],
      ),
    });
  });
  r.post(base + '/roles', sc, async (req, res) => {
    const s = scope(req),
      input = z.object(roleFields).strict().parse(req.body);
    res.status(201).json(
      await write(
        c.pool,
        s.actor,
        async (tx) => {
          const id = randomUUID();
          await tx.query(
            'INSERT INTO store_roles(id,store_id,name,description,default_pay_amount_cents,pay_frequency) VALUES($1,$2,$3,$4,$5,$6)',
            [id, s.store, input.name, input.description, input.default_pay_amount_cents, input.pay_frequency],
          );
          await rolePermissions(tx, s, id, input.permission_keys);
          const row = await scalar(tx, 'SELECT ' + roleProjection + ' FROM store_roles r WHERE id=$1', [id]);
          await audit(tx, s.actor.id, s.store, 'roles.create', 'store_roles', id, {
            permission_keys: input.permission_keys,
          });
          return row;
        },
        s,
        'tienda.gestionar_roles',
      ),
    );
  });
  r.patch(base + '/roles/:role_id', sc, async (req, res) => {
    const s = scope(req),
      id = uuid.parse(req.params.role_id),
      input = z
        .object({
          name: text(120).nullish(),
          description: z.string().nullish(),
          default_pay_amount_cents: cents.nullish(),
          pay_frequency: frequency.nullish(),
          permission_keys: z.array(z.string()).max(22).nullish(),
          is_active: z.boolean().nullish(),
        })
        .strict()
        .parse(req.body);
    res.json(
      await write(
        c.pool,
        s.actor,
        async (tx) => {
          await patchRow(tx, 'store_roles', id, input, ['description'], s.store!);
          if (input.permission_keys) await rolePermissions(tx, s, id, input.permission_keys);
          await audit(tx, s.actor.id, s.store, 'roles.update', 'store_roles', id);
          return scalar(tx, 'SELECT ' + roleProjection + ' FROM store_roles r WHERE id=$1', [id]);
        },
        s,
        'tienda.gestionar_roles',
      ),
    );
  });
  r.delete(base + '/roles/:role_id', sc, async (req, res) => {
    const s = scope(req),
      id = uuid.parse(req.params.role_id);
    res.json(
      await write(
        c.pool,
        s.actor,
        async (tx) => {
          await one(tx, 'SELECT id FROM store_roles WHERE id=$1 AND store_id=$2 FOR UPDATE', [id, s.store]);
          const used = await scalar<boolean>(
            tx,
            'SELECT EXISTS(SELECT 1 FROM user_store_assignments WHERE role_id=$1)',
            [id],
          );
          await tx.query(
            used
              ? 'UPDATE store_roles SET is_active=false WHERE id=$1'
              : 'DELETE FROM store_roles WHERE id=$1',
            [id],
          );
          await audit(tx, s.actor.id, s.store, 'roles.delete', 'store_roles', id, { deactivated: used });
          return { id, deleted: !used, is_active: false };
        },
        s,
        'tienda.gestionar_roles',
      ),
    );
  });
  r.get(base + '/staff', sc, async (req, res) => {
    const s = scope(req);
    if (!can(s, 'personal.ver') && !can(s, 'tienda.gestionar_usuarios')) throw forbidden();
    const p = page(req.query),
      total = await scalar<number>(c.pool, 'SELECT count(*) FROM user_store_assignments WHERE store_id=$1', [
        s.store,
      ]);
    res.json(
      paged(
        await jsonRows(
          c.pool,
          "SELECT to_jsonb(a)||jsonb_build_object('username',u.username,'full_name',u.full_name,'user_is_active',u.is_active,'role_name',r.name,'effective_pay_amount_cents',COALESCE(a.custom_pay_amount_cents,r.default_pay_amount_cents),'effective_pay_frequency',COALESCE(a.pay_frequency,r.pay_frequency)) FROM user_store_assignments a JOIN users u ON u.id=a.user_id JOIN store_roles r ON r.id=a.role_id AND r.store_id=a.store_id WHERE a.store_id=$1 ORDER BY u.username,a.id LIMIT $2 OFFSET $3",
          [s.store, p.limit, p.offset],
        ),
        total,
        p,
      ),
    );
  });
  r.post(base + '/assignments', sc, async (req, res) => {
    const s = scope(req),
      input = z
        .object({
          user_id: uuid,
          role_id: uuid,
          custom_pay_amount_cents: optional(cents),
          pay_frequency: optional(frequency),
        })
        .strict()
        .parse(req.body);
    res.status(201).json(
      await write(
        c.pool,
        s.actor,
        async (tx) => {
          await grantable(tx, s, input.role_id);
          const role = await scalar<string>(
            tx,
            'SELECT system_role FROM users WHERE id=$1 AND is_active FOR UPDATE',
            [input.user_id],
          );
          if (role === 'ECONOMISTA' || (role !== 'NONE' && s.actor.system_role !== 'SUPER_ADMIN'))
            throw forbidden();
          const id = randomUUID(),
            row = await scalar(
              tx,
              'INSERT INTO user_store_assignments(id,user_id,store_id,role_id,custom_pay_amount_cents,pay_frequency) VALUES($1,$2,$3,$4,$5,$6) RETURNING to_jsonb(user_store_assignments)',
              [id, input.user_id, s.store, input.role_id, input.custom_pay_amount_cents, input.pay_frequency],
            );
          await audit(tx, s.actor.id, s.store, 'assignments.create', 'user_store_assignments', id);
          return row;
        },
        s,
        'tienda.gestionar_usuarios',
      ),
    );
  });
  r.patch(base + '/assignments/:assignment_id', sc, async (req, res) => {
    const s = scope(req),
      id = uuid.parse(req.params.assignment_id),
      input = z
        .object({
          role_id: uuid.nullish(),
          custom_pay_amount_cents: cents.nullish(),
          pay_frequency: frequency.nullish(),
          is_active: z.boolean().nullish(),
        })
        .strict()
        .parse(req.body);
    res.json(
      await write(
        c.pool,
        s.actor,
        async (tx) => {
          const old = await one(
            tx,
            'SELECT user_id,role_id FROM user_store_assignments WHERE id=$1 AND store_id=$2 FOR UPDATE',
            [id, s.store],
          );
          await manageable(tx, s, old.user_id);
          await grantable(tx, s, input.role_id ?? old.role_id);
          const row = await patchRow(
            tx,
            'user_store_assignments',
            id,
            input,
            ['custom_pay_amount_cents', 'pay_frequency'],
            s.store!,
          );
          await audit(tx, s.actor.id, s.store, 'assignments.update', 'user_store_assignments', id);
          return row;
        },
        s,
        'tienda.gestionar_usuarios',
      ),
    );
  });
}
