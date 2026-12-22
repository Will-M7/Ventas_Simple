import { createRemoteJWKSet, jwtVerify, errors } from 'jose';
import type { JWTVerifyGetKey } from 'jose';
import type pg from 'pg';
import type { Config } from '../config/index.js';
import { rows, scalar, type DB } from '../db/index.js';
import { write, type Actor } from './access.js';
import { actorColumns, actorTables, hashPassword, session } from './auth.js';
import { audit } from './ledger.js';
import { ApiError, conflict, unauthorized } from '../utils/errors.js';
import { password } from '../utils/validation.js';

export async function googleSettings(db: DB, config: Config) {
  const [settings] = await rows<{ enabled: boolean; client_id: string; android_client_id: string | null }>(
    db,
    'SELECT enabled,client_id,android_client_id FROM google_auth_settings WHERE singleton',
  );
  return (
    settings ?? {
      enabled: Boolean(config.GOOGLE_CLIENT_ID),
      client_id: config.GOOGLE_CLIENT_ID ?? '',
      android_client_id: config.GOOGLE_ANDROID_CLIENT_ID ?? null,
    }
  );
}

export interface GoogleIdentity {
  sub: string;
  email: string;
}
export type GoogleVerifier = (idToken: string) => Promise<GoogleIdentity>;
const googleKeys = createRemoteJWKSet(new URL('https://www.googleapis.com/oauth2/v3/certs'));
export function createGoogleVerifier(config: Config, keys: JWTVerifyGetKey = googleKeys): GoogleVerifier {
  return async (idToken) => {
    if (!config.GOOGLE_CLIENT_ID)
      throw new ApiError(503, 'google_not_configured', 'Google no está configurado: falta GOOGLE_CLIENT_ID');
    try {
      const { payload } = await jwtVerify(idToken, keys, {
        algorithms: ['RS256'],
        audience: config.GOOGLE_CLIENT_ID,
        issuer: ['https://accounts.google.com', 'accounts.google.com'],
        requiredClaims: ['sub', 'exp', 'iat', 'email', 'email_verified'],
      });
      if (
        typeof payload.sub !== 'string' ||
        !payload.sub.trim() ||
        payload.sub.length > 255 ||
        typeof payload.email !== 'string' ||
        !payload.email.includes('@') ||
        payload.email.length > 320 ||
        payload.email_verified !== true ||
        (payload.azp !== undefined &&
          payload.azp !== config.GOOGLE_CLIENT_ID &&
          payload.azp !== config.GOOGLE_ANDROID_CLIENT_ID) ||
        typeof payload.iat !== 'number' ||
        payload.iat > Math.floor(Date.now() / 1000)
      )
        throw unauthorized();
      return { sub: payload.sub, email: payload.email.toLowerCase() };
    } catch (error) {
      if (error instanceof errors.JWTExpired)
        throw new ApiError(
          401,
          'google_token_expired',
          'El token de Google expiró. Inicia sesión con Google de nuevo',
        );
      throw new ApiError(401, 'invalid_google_token', 'Token de Google inválido o correo no verificado');
    }
  };
}

export async function linkGoogle(pool: pg.Pool, actor: Actor, identity: GoogleIdentity) {
  return write(pool, actor, async (tx) => {
    if (
      await scalar<boolean>(
        tx,
        'SELECT EXISTS(SELECT 1 FROM users WHERE id<>$1 AND (google_sub=$2 OR lower(google_email)=$3))',
        [actor.id, identity.sub, identity.email],
      )
    )
      throw conflict('Esta cuenta o correo Google ya está vinculado a otro usuario');
    await tx.query('UPDATE users SET google_sub=$2,google_email=$3,google_linked_at=now() WHERE id=$1', [
      actor.id,
      identity.sub,
      identity.email,
    ]);
    await audit(tx, actor.id, null, 'auth.google_link', 'users', actor.id);
    return { has_google_linked: true, google_email: identity.email };
  });
}
export async function unlinkGoogle(pool: pg.Pool, actor: Actor, userId = actor.id) {
  return write(pool, actor, async (tx) => {
    await scalar(
      tx,
      'UPDATE users SET google_sub=NULL,google_email=NULL,google_linked_at=NULL WHERE id=$1 RETURNING id',
      [userId],
    );
    await audit(tx, actor.id, null, 'auth.google_unlink', 'users', userId);
    return { has_google_linked: false, google_email: null };
  });
}
export async function googleLogin(pool: pg.Pool, config: Config, identity: GoogleIdentity) {
  // Resolve again under the shared write lock: unlinking or disabling cannot race login.
  return write(pool, null, async (tx) => {
    const actor = (
      await rows<Actor>(
        tx,
        `SELECT ${actorColumns} FROM ${actorTables} WHERE u.google_sub=$1 AND u.is_active FOR UPDATE OF u`,
        [identity.sub],
      )
    )[0];
    if (!actor) throw unauthorized();
    return session(config, tx, actor);
  });
}
export async function recoverGooglePassword(pool: pg.Pool, identity: GoogleIdentity, next: string) {
  const hash = await hashPassword(password.parse(next));
  return write(pool, null, async (tx) => {
    const actor = (
      await rows(tx, 'SELECT id FROM users WHERE google_sub=$1 AND is_active FOR UPDATE', [identity.sub])
    )[0];
    if (!actor) throw unauthorized();
    await tx.query("SELECT set_config('app.actor_user_id',$1,true)", [actor.id]);
    await tx.query('UPDATE users SET password_hash=$2 WHERE id=$1', [actor.id, hash]);
    await audit(tx, actor.id, null, 'auth.google_recover_password', 'users', actor.id);
    return { password_updated: true };
  });
}
