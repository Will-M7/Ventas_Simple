import { createHash } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import { resolve } from 'node:path';
import type pg from 'pg';
import { transaction, scalar, rows, createPool } from './index.js';
import { loadConfig } from '../config/index.js';
const files = [
  '0001_init_erp_v2.sql',
  '0002_operational_indexes.sql',
  '0003_web_orders_lifecycle.sql',
  '0004_governance_and_single_store.sql',
  '0005_unified_admin_google_screens.sql',
  '0006_expenses_brand_and_unified_catalog.sql',
  '0007_product_code_customer_sale_and_expense_cart.sql',
  '0008_google_and_branch_access.sql',
  '0009_relative_product_images.sql',
  '0010_brands_and_product_aliases.sql',
];
export async function migrate(pool: pg.Pool): Promise<void> {
  await transaction(pool, async (tx) => {
    await tx.query('SELECT pg_advisory_xact_lock(72026000)');
    await tx.query('SELECT pg_advisory_xact_lock(72026001)');
    await tx.query(
      `CREATE TABLE IF NOT EXISTS erp_ts_migrations(version BIGINT PRIMARY KEY,checksum VARCHAR(64) NOT NULL,applied_at TIMESTAMPTZ NOT NULL DEFAULT now())`,
    );
    const hasSqlx = await scalar<boolean>(
      tx,
      "SELECT to_regclass(current_schema()||'._sqlx_migrations') IS NOT NULL",
    );
    const priorTables = await scalar<boolean>(
      tx,
      "SELECT to_regclass(current_schema()||'.users') IS NOT NULL",
    );
    if (priorTables && !hasSqlx && !(await scalar<number>(tx, 'SELECT count(*) FROM erp_ts_migrations')))
      throw new Error(
        'Esquema existente sin historial verificable de migraciones; no se adoptará automáticamente',
      );
    await tx.query(
      `CREATE TABLE IF NOT EXISTS _sqlx_migrations(version BIGINT PRIMARY KEY,description TEXT NOT NULL,installed_on TIMESTAMPTZ NOT NULL DEFAULT now(),success BOOLEAN NOT NULL,checksum BYTEA NOT NULL,execution_time BIGINT NOT NULL)`,
    );
    const versions = await rows(
      tx,
      'SELECT version FROM erp_ts_migrations UNION SELECT version FROM _sqlx_migrations',
    );
    if (versions.some((v) => v.version < 1 || v.version > files.length))
      throw new Error('Versión de migración desconocida');
    for (const [index, file] of files.entries()) {
      const bytes = await readFile(new URL(`../../migrations/${file}`, import.meta.url));
      const sha256 = createHash('sha256').update(bytes).digest('hex');
      const sha384 = createHash('sha384').update(bytes).digest();
      const version = index + 1;
      const ts = (await rows(tx, 'SELECT checksum FROM erp_ts_migrations WHERE version=$1', [version]))[0];
      const sqlx = (
        await rows(tx, 'SELECT checksum,success FROM _sqlx_migrations WHERE version=$1', [version])
      )[0];
      if (
        (ts && ts.checksum !== sha256) ||
        (sqlx && (!sqlx.success || !Buffer.from(sqlx.checksum).equals(sha384)))
      )
        throw new Error(`Checksum o estado inválido: ${file}`);
      if (!ts && !sqlx) await tx.query(bytes.toString('utf8'));
      if (!ts)
        await tx.query('INSERT INTO erp_ts_migrations(version,checksum) VALUES($1,$2)', [version, sha256]);
      if (!sqlx)
        await tx.query(
          'INSERT INTO _sqlx_migrations(version,description,success,checksum,execution_time) VALUES($1,$2,true,$3,0)',
          [version, file.replace(/^\d+_|\.sql$/g, '').replaceAll('_', ' '), sha384],
        );
    }
  });
}
if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const config = loadConfig();
  const pool = createPool(config, config.MIGRATION_DATABASE_URL ?? config.DATABASE_URL);
  try {
    await migrate(pool);
    console.log('Migraciones verificadas y aplicadas');
  } finally {
    await pool.end();
  }
}
