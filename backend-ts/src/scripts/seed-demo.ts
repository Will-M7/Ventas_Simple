// Keep this guard before dynamic imports, dotenv, configuration or database access.
if (process.env.NODE_ENV === 'production') {
  console.error('PROHIBIDO sembrar datos demo en producción.');
  process.exit(1);
}
try {
  const { runSeedCli } = await import('./seed-demo-runner.js');
  await runSeedCli();
} catch (error) {
  console.error('Semilla demo: ' + (error instanceof Error ? error.message : 'error desconocido'));
  process.exitCode = 1;
}
export {};
