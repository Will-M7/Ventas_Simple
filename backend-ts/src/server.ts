import { loadConfig } from './config/index.js';
import { createPool, one } from './db/index.js';
import { migrate } from './db/migrator.js';
import { bootstrap } from './services/auth.js';
import { createApp } from './app.js';
const config = loadConfig(),
  pool = createPool(config);
try {
  const migrator = createPool(config, config.MIGRATION_DATABASE_URL ?? config.DATABASE_URL);
  try {
    const identitySql =
      'SELECT current_database() AS database,current_schema() AS schema,inet_server_addr()::text AS host,inet_server_port() AS port';
    const runtime = await one(pool, identitySql),
      owner = await one(migrator, identitySql);
    if (JSON.stringify(runtime) !== JSON.stringify(owner))
      throw new Error('MIGRATION_DATABASE_URL debe apuntar a la misma base y esquema que DATABASE_URL');
    await migrate(migrator);
  } finally {
    await migrator.end();
  }
  await bootstrap(pool, config);
  const server = createApp(config, pool).listen(config.PORT, config.HOST, () =>
    console.log(`ERP v2 listening on ${config.HOST}:${config.PORT}`),
  );
  server.keepAliveTimeout = 65_000;
  server.headersTimeout = 66_000;
  server.requestTimeout = 30_000;
  let closing = false;
  const shutdown = (): void => {
    if (closing) return;
    closing = true;
    server.close(async () => {
      try {
        await pool.end();
      } catch {
        process.exitCode = 1;
      }
    });
    server.closeIdleConnections();
  };
  process.on('SIGINT', shutdown);
  process.on('SIGTERM', shutdown);
  server.on('error', async (error) => {
    console.error('Server failed:', error.message);
    await pool.end();
    process.exitCode = 1;
  });
} catch (error) {
  await pool.end();
  console.error('Startup failed:', error instanceof Error ? error.message : 'unknown');
  process.exitCode = 1;
}
