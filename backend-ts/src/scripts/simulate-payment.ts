import { randomUUID } from 'node:crypto';
import { loadConfig } from '../config/index.js';
import { createPool, rows } from '../db/index.js';
try {
  const [order_code, supplied, ...extra] = process.argv.slice(2);
  if (!order_code || extra.length)
    throw new Error('Uso: npm run webhook:pay -- <order_code> [YAPE_PLIN|TARJETA|TRANSFERENCIA]');
  if (process.env.NODE_ENV === 'production') throw new Error('Simulador demo prohibido en producción');
  const config = loadConfig();
  const pool = createPool(config);
  try {
    const order = (
      await rows(pool, 'SELECT total_cents,payment_provider FROM web_orders WHERE order_code=$1', [
        order_code,
      ])
    )[0];
    if (!order) throw new Error('Pedido no encontrado');
    const method = order.payment_provider === 'YAPE' ? 'YAPE_PLIN' : order.payment_provider;
    if (supplied && supplied !== method)
      throw new Error(`Método incompatible con ${order.payment_provider}; usa ${method}`);
    const response = await fetch(`http://127.0.0.1:${config.PORT}/api/public/v1/webhooks/payment-confirmed`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-Webhook-Secret': config.PAYMENT_WEBHOOK_SECRET },
      body: JSON.stringify({
        order_code,
        external_payment_ref: `SIM-PAY-${Date.now()}-${randomUUID()}`,
        paid_amount_cents: order.total_cents,
        payment_method: method,
        payment_provider: order.payment_provider,
      }),
      signal: AbortSignal.timeout(30_000),
    });
    console.log(`HTTP ${response.status}`);
    console.log(JSON.stringify(await response.json(), null, 2));
    if (!response.ok) process.exitCode = 1;
  } finally {
    await pool.end();
  }
} catch (error) {
  console.error(error instanceof Error ? error.message : 'No se pudo simular el pago');
  process.exitCode = 1;
}
