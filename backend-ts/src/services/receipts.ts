import { randomUUID } from 'node:crypto';
import { mkdir, readFile, unlink, writeFile } from 'node:fs/promises';
import { join } from 'node:path';
import type { Config } from '../config/index.js';
import { bad, missing } from '../utils/errors.js';
import { normalizeImage } from './images.js';
import { MAX_UPLOAD_BYTES } from '../utils/uploads.js';

export function receiptName(value: unknown): string {
  if (
    typeof value !== 'string' ||
    !/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\.(png|pdf)$/.test(value)
  )
    throw missing();
  return value;
}
export async function normalizeReceipt(bytes: Buffer, mime: string) {
  if (!bytes.length || bytes.length > MAX_UPLOAD_BYTES) throw bad('Comprobante requerido, máximo 5 MiB');
  if (mime === 'application/pdf') {
    // Do not render PDFs on the server; serve as attachments with sandbox headers.
    if (
      !/^%PDF-(1\.[0-7]|2\.0)(\r|\n)/.test(bytes.toString('ascii', 0, 16)) ||
      !/%%EOF\s*$/.test(bytes.subarray(-1024).toString('latin1'))
    )
      throw bad('PDF inválido');
    return { bytes, mime, extension: 'pdf' };
  }
  return { bytes: await normalizeImage(bytes, mime), mime: 'image/png', extension: 'png' };
}
export async function persistReceipt(config: Config, receipt: Awaited<ReturnType<typeof normalizeReceipt>>) {
  const name = randomUUID() + '.' + receipt.extension;
  const directory = join(config.UPLOAD_DIR, 'receipts');
  await mkdir(directory, { recursive: true });
  const target = join(directory, name);
  await writeFile(target, receipt.bytes, { flag: 'wx', mode: 0o640 });
  return {
    path: '/uploads/receipts/' + name,
    name,
    remove: async () => {
      await unlink(target).catch(() => {});
    },
  };
}
export async function readReceipt(config: Config, filename: string) {
  try {
    return await readFile(join(config.UPLOAD_DIR, 'receipts', receiptName(filename)));
  } catch {
    throw missing();
  }
}
