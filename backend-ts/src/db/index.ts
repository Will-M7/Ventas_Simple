import pg, { type PoolClient, type QueryResultRow } from 'pg';
import { safeJson } from '../utils/json.js';
import { missing } from '../utils/errors.js';
import type { Config } from '../config/index.js';
pg.types.setTypeParser(20, (value: string): number => {
  const integer = BigInt(value);
  const number = Number(integer);
  if (!Number.isSafeInteger(number))
    throw Object.assign(new Error('BIGINT fuera del rango entero seguro de JavaScript'), {
      code: 'unsafe_integer',
    });
  return number;
});
// to_jsonb/jsonb_agg bypass the int8 parser; apply the same guard to nested JSON numbers.
pg.types.setTypeParser(114, safeJson);
pg.types.setTypeParser(3802, safeJson);
pg.types.setTypeParser(1082, (value: string) => value);
export const createPool = (config: Config, connectionString = config.DATABASE_URL): pg.Pool => {
  const pool = new pg.Pool({
    connectionString,
    max: config.DATABASE_MAX_CONNECTIONS,
    options: '-c timezone=America/Lima',
    connectionTimeoutMillis: 10000,
  });
  pool.on('error', () => console.warn('PostgreSQL: conexión inactiva perdida'));
  return pool;
};
export type DB = Pick<pg.Pool, 'query'> | PoolClient;
export async function rows<T extends QueryResultRow = Record<string, any>>(
  db: DB,
  sql: string,
  args: unknown[] = [],
): Promise<T[]> {
  return (await db.query<T>(sql, args)).rows;
}
export async function one<T extends QueryResultRow = Record<string, any>>(
  db: DB,
  sql: string,
  args: unknown[] = [],
): Promise<T> {
  const result = await rows<T>(db, sql, args);
  if (!result[0]) throw missing();
  return result[0];
}
export async function scalar<T = any>(db: DB, sql: string, args: unknown[] = []): Promise<T> {
  const row = await one(db, sql, args);
  return Object.values(row)[0] as T;
}
export async function jsonRows(db: DB, sql: string, args: unknown[] = []): Promise<Record<string, any>[]> {
  return (await rows(db, sql, args)).map((r) => Object.values(r)[0] as Record<string, any>);
}
export async function transaction<T>(
  pool: pg.Pool,
  body: (tx: PoolClient) => Promise<T>,
  readOnly = false,
): Promise<T> {
  const tx = await pool.connect();
  let broken = false;
  try {
    await tx.query(readOnly ? 'BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY' : 'BEGIN');
    const result = await body(tx);
    await tx.query('COMMIT');
    return result;
  } catch (error) {
    try {
      await tx.query('ROLLBACK');
    } catch {
      broken = true;
    }
    throw error;
  } finally {
    tx.release(broken);
  }
}
export type { PoolClient };
