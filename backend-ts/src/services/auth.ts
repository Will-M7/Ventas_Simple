import argon2 from 'argon2';
import jwt, { type JwtPayload } from 'jsonwebtoken';
import type pg from 'pg';
import type { Config } from '../config/index.js';
import { rows, one, type PoolClient, scalar } from '../db/index.js';
import { write, permissions, type Actor } from './access.js';
import { ApiError, forbidden, unauthorized } from '../utils/errors.js';
import { password as passwordSchema, text, uuid } from '../utils/validation.js';
import { randomUUID } from 'node:crypto';
import { GLOBAL_SCREENS } from '../domain/screens.js';
import { Semaphore } from '../utils/semaphore.js';
export const actorColumns = `u.id,u.username,u.full_name,u.system_role,u.session_version,u.is_root_admin,
  CASE WHEN u.is_root_admin THEN '["sucursales","usuarios","finanzas_globales","auditoria"]'::jsonb
    WHEN u.system_role='ECONOMISTA' THEN '["finanzas_globales"]'::jsonb
    ELSE COALESCE(gr.screens,u.global_screens) END AS global_screens,
  u.global_role_id,(u.google_sub IS NOT NULL) AS has_google_linked,u.google_email`;
export const actorTables = 'users u LEFT JOIN global_admin_roles gr ON gr.id=u.global_role_id';
const slots = new Semaphore(4);
export const hashPassword = (password: string): Promise<string> =>
  slots.run(() =>
    argon2.hash(password, { type: argon2.argon2id, memoryCost: 19456, timeCost: 2, parallelism: 1 }),
  );
let dummy: Promise<string> | undefined;
async function verify(password: string, hash?: string): Promise<boolean> {
  if (Buffer.byteLength(password) > 1024) return false;
  dummy ??= hashPassword('unused-dummy-password-for-timing').catch((error) => {
    dummy = undefined;
    throw error;
  });
  const fallback = await dummy;
  const reference = hash ?? fallback;
  const valid = await slots.run(async () => {
    try {
      return await argon2.verify(reference, password);
    } catch {
      return false;
    }
  });
  return valid && hash !== undefined;
}
export function token(config: Config, actor: Actor): string {
  return jwt.sign(
    { sub: actor.id, session_version: actor.session_version, system_role: actor.system_role },
    config.JWT_SECRET,
    {
      algorithm: 'HS256',
      issuer: config.JWT_ISSUER,
      audience: config.JWT_AUDIENCE,
      expiresIn: config.JWT_TTL_SECONDS,
    },
  );
}
export async function requireAuth(pool: pg.Pool, config: Config, authorization?: string): Promise<Actor> {
  if (!authorization?.startsWith('Bearer ') || !authorization.slice(7)) throw unauthorized();
  let claims: JwtPayload;
  try {
    const decoded = jwt.verify(authorization.slice(7), config.JWT_SECRET, {
      algorithms: ['HS256'],
      issuer: config.JWT_ISSUER,
      audience: config.JWT_AUDIENCE,
    });
    if (
      typeof decoded === 'string' ||
      decoded.purpose === 'elevation' ||
      !uuid.safeParse(decoded.sub).success ||
      !Number.isInteger(decoded.session_version) ||
      decoded.session_version < 1 ||
      decoded.session_version > 2147483647 ||
      !Number.isSafeInteger(decoded.exp) ||
      !Number.isSafeInteger(decoded.iat) ||
      decoded.iat! < 0 ||
      decoded.iat! > Math.floor(Date.now() / 1000) ||
      typeof decoded.system_role !== 'string' ||
      typeof decoded.aud !== 'string' ||
      typeof decoded.iss !== 'string'
    )
      throw unauthorized();
    claims = decoded;
  } catch {
    throw unauthorized();
  }
  const found = (
    await rows<Actor>(
      pool,
      `SELECT ${actorColumns} FROM ${actorTables} WHERE u.id=$1 AND u.is_active AND u.session_version=$2`,
      [claims.sub, claims.session_version],
    )
  )[0];
  if (!found) throw unauthorized();
  return found;
}
export async function session(
  config: Config,
  tx: PoolClient,
  actor: Actor,
): Promise<Record<string, unknown>> {
  const stores = await rows(
    tx,
    "SELECT s.id,s.code,s.name,r.id AS role_id,r.name AS role_name FROM stores s LEFT JOIN user_store_assignments a ON a.store_id=s.id AND a.user_id=$1 AND a.is_active LEFT JOIN store_roles r ON r.id=a.role_id AND r.store_id=s.id AND r.is_active WHERE s.is_active AND ($2<>'NONE' OR r.id IS NOT NULL) ORDER BY s.code",
    [actor.id, actor.system_role],
  );
  for (const store of stores) store.permissions = [...(await permissions(tx, actor, store.id))];
  return {
    token: token(config, actor),
    token_type: 'Bearer',
    expires_in: config.JWT_TTL_SECONDS,
    user: actor,
    accessible_stores: stores,
  };
}
export async function login(pool: pg.Pool, config: Config, username: string, password: string) {
  const user = (
    await rows(
      pool,
      `SELECT ${actorColumns},u.password_hash,u.is_active FROM ${actorTables} WHERE u.username=$1`,
      [username],
    )
  )[0];
  if (!(await verify(password, user?.password_hash)) || !user?.is_active) throw unauthorized();
  const { password_hash: _password, is_active: _active, ...actor } = user;
  return write(pool, actor as Actor, (tx) => session(config, tx, actor as Actor));
}
export async function changePassword(
  pool: pg.Pool,
  config: Config,
  actor: Actor,
  current: string,
  next: string,
) {
  const before = await scalar<string>(pool, 'SELECT password_hash FROM users WHERE id=$1', [actor.id]);
  if (!(await verify(current, before))) throw unauthorized();
  const hash = await hashPassword(passwordSchema.parse(next));
  return write(pool, actor, async (tx) => {
    if (
      (await scalar<string>(tx, 'SELECT password_hash FROM users WHERE id=$1 FOR UPDATE', [actor.id])) !==
      before
    )
      throw unauthorized();
    const version = await scalar<number>(
      tx,
      'UPDATE users SET password_hash=$2 WHERE id=$1 RETURNING session_version',
      [actor.id, hash],
    );
    await tx.query(
      'INSERT INTO audit_logs(id,actor_user_id,action,target_table,target_id,details) VALUES($1,$2,$3,$4,$2,$5)',
      [randomUUID(), actor.id, 'auth.change_password', 'users', JSON.stringify({ session_version: version })],
    );
    return session(config, tx, { ...actor, session_version: version });
  });
}
export async function bootstrap(pool: pg.Pool, config: Config): Promise<void> {
  await write(pool, null, async (tx) => {
    if ((await scalar<number>(tx, 'SELECT count(*) FROM users')) !== 0) return;
    const username = text(60).parse(config.BOOTSTRAP_ADMIN_USER);
    const password = passwordSchema.parse(config.BOOTSTRAP_ADMIN_PASS);
    await tx.query(
      "INSERT INTO users(id,username,full_name,password_hash,system_role,is_root_admin,global_screens) VALUES($1,$2,'Administrador General',$3,'SUPER_ADMIN',TRUE,$4)",
      [randomUUID(), username, await hashPassword(password), JSON.stringify(GLOBAL_SCREENS)],
    );
  });
}

/** Separate audience and purpose prevent short elevation tokens from becoming sessions. */
export async function verifyElevation(pool: pg.Pool, config: Config, actor: Actor, password: string) {
  if (!['SUPER_ADMIN', 'ECONOMISTA'].includes(actor.system_role)) throw forbidden();
  const hash = await scalar<string>(
    pool,
    'SELECT password_hash FROM users WHERE id=$1 AND is_active AND session_version=$2',
    [actor.id, actor.session_version],
  );
  if (!(await verify(password, hash))) throw new ApiError(403, 'invalid_password', 'Contraseña incorrecta');
  const issued = Math.floor(Date.now() / 1000);
  return {
    elevated_until: new Date((issued + 300) * 1000).toISOString(),
    elevation_token: jwt.sign(
      { sub: actor.id, session_version: actor.session_version, purpose: 'elevation', iat: issued },
      config.JWT_SECRET,
      {
        algorithm: 'HS256',
        issuer: config.JWT_ISSUER,
        audience: config.JWT_AUDIENCE + ':elevation',
        expiresIn: 300,
      },
    ),
  };
}
export function requireElevation(config: Config, actor: Actor, value?: string): void {
  if (actor.system_role === 'NONE') return;
  try {
    if (!value) throw new Error();
    const claims = jwt.verify(value, config.JWT_SECRET, {
      algorithms: ['HS256'],
      issuer: config.JWT_ISSUER,
      audience: config.JWT_AUDIENCE + ':elevation',
      subject: actor.id,
    });
    if (
      typeof claims === 'string' ||
      claims.purpose !== 'elevation' ||
      claims.session_version !== actor.session_version ||
      !Number.isInteger(claims.iat) ||
      claims.iat! > Math.floor(Date.now() / 1000) ||
      claims.exp !== claims.iat! + 300
    )
      throw new Error();
  } catch {
    throw new ApiError(
      403,
      'elevation_required',
      'Confirma tu identidad para continuar durante cinco minutos',
    );
  }
}
