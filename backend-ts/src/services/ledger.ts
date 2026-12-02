import { createHash, randomUUID } from 'node:crypto';
import { rows, scalar, type PoolClient } from '../db/index.js';
import { bad, conflict } from '../utils/errors.js';
import { balanced, type Line } from '../domain/money.js';
import { text } from '../utils/validation.js';
export const fingerprint = (actor: string, store: string, kind: string, input: unknown): string =>
  createHash('sha256')
    .update(JSON.stringify([actor, store, kind, input]))
    .digest('hex');
export async function audit(
  tx: PoolClient,
  actor: string | null,
  store: string | null,
  action: string,
  table: string,
  id: string,
  details: unknown = {},
): Promise<void> {
  await tx.query(
    'INSERT INTO audit_logs(id,actor_user_id,store_id,action,target_table,target_id,details) VALUES($1,$2,$3,$4,$5,$6,$7)',
    [randomUUID(), actor, store, action, table, id, JSON.stringify(details)],
  );
}
export async function openPeriod(tx: PoolClient, store: string, date: string): Promise<void> {
  const month = date.slice(0, 7);
  const statuses = await rows(
    tx,
    'SELECT status FROM accounting_periods WHERE year_month=$1 AND (store_id=$2 OR store_id IS NULL) ORDER BY store_id NULLS FIRST,id FOR UPDATE',
    [month, store],
  );
  if (statuses.some((s) => s.status === 'CERRADO')) throw conflict('El período contable está cerrado');
  await tx.query(
    'INSERT INTO accounting_periods(id,store_id,year_month) VALUES($1,$2,$3) ON CONFLICT(store_id,year_month) DO NOTHING',
    [randomUUID(), store, month],
  );
}
export interface Posting {
  store: string;
  actor: string | null;
  date: string;
  source: string;
  sourceId: string | null;
  description: string;
  reversal?: string | null;
  lines: Line[];
}
export async function post(tx: PoolClient, p: Posting): Promise<string | null> {
  const lines = p.lines.filter((l) => l.debit_cents !== 0 || l.credit_cents !== 0);
  if (!lines.length) return null;
  for (const line of lines) {
    text(20).parse(line.account_code);
    text(80).parse(line.account_name);
  }
  balanced(lines);
  const id = randomUUID();
  await tx.query(
    'INSERT INTO journal_entries(id,store_id,entry_date,source_type,source_id,description,created_by,reversal_of_entry_id) VALUES($1,$2,$3,$4,$5,$6,$7,$8)',
    [id, p.store, p.date, p.source, p.sourceId, p.description, p.actor, p.reversal ?? null],
  );
  for (const line of lines)
    await tx.query(
      'INSERT INTO journal_lines(id,entry_id,account_code,account_name,debit_cents,credit_cents) VALUES($1,$2,$3,$4,$5,$6)',
      [randomUUID(), id, line.account_code, line.account_name, line.debit_cents, line.credit_cents],
    );
  return id;
}
export class Operation {
  readonly hash: string;
  constructor(
    readonly id: string,
    readonly actor: string,
    readonly store: string,
    readonly kind: string,
    input: unknown,
  ) {
    this.hash = fingerprint(actor, store, kind, input);
  }
  async replay(tx: PoolClient): Promise<Record<string, any> | null> {
    const previous = (
      await rows(
        tx,
        'SELECT actor_user_id,store_id,kind,request_hash,response FROM api_operations WHERE operation_id=$1 FOR UPDATE',
        [this.id],
      )
    )[0];
    if (!previous) return null;
    if (
      previous.actor_user_id !== this.actor ||
      previous.store_id !== this.store ||
      previous.kind !== this.kind ||
      previous.request_hash !== this.hash
    )
      throw conflict('operation_id ya está asociado a otra solicitud');
    return previous.response;
  }
  async record(tx: PoolClient, response: unknown): Promise<void> {
    await tx.query(
      'INSERT INTO api_operations(operation_id,store_id,actor_user_id,kind,request_hash,response) VALUES($1,$2,$3,$4,$5,$6)',
      [this.id, this.store, this.actor, this.kind, this.hash, JSON.stringify(response)],
    );
    await audit(tx, this.actor, this.store, this.kind, 'api_operations', this.id, {
      request_hash: this.hash,
    });
  }
}
