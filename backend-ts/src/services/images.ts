import sharp from 'sharp';
import { readFile, mkdir, writeFile, unlink } from 'node:fs/promises';
import { join } from 'node:path';
import { randomUUID } from 'node:crypto';
import { bad, missing } from '../utils/errors.js';
import { Semaphore } from '../utils/semaphore.js';
import { uuid } from '../utils/validation.js';
import type { Config } from '../config/index.js';
const slots = new Semaphore(2, 'invalid_image');
const MAX = 5 * 1024 * 1024;
export async function normalizeImage(bytes: Buffer, mime: string): Promise<Buffer> {
  try {
    return await slots.run(async () => {
      if (!bytes.length || bytes.length > MAX) throw new Error('limit');
      const png = bytes.subarray(0, 8).equals(Buffer.from([137, 80, 78, 71, 13, 10, 26, 10])),
        jpeg = bytes[0] === 255 && bytes[1] === 216 && bytes[2] === 255,
        webp = bytes.toString('ascii', 0, 4) === 'RIFF' && bytes.toString('ascii', 8, 12) === 'WEBP';
      if (!(
        (png && mime === 'image/png') ||
        (jpeg && mime === 'image/jpeg') ||
        (webp && mime === 'image/webp')
      ))
        throw new Error('signature');
      if (png) {
        let offset = 8;
        while (offset + 12 <= bytes.length) {
          const size = bytes.readUInt32BE(offset);
          if (bytes.toString('ascii', offset + 4, offset + 8) === 'acTL') throw new Error('animated');
          offset += 12 + size;
          if (offset > bytes.length) throw new Error('truncated');
        }
      }
      if (webp && bytes.length >= 21 && bytes.toString('ascii', 12, 16) === 'VP8X' && (bytes[20]! & 2) !== 0)
        throw new Error('animated');
      const image = sharp(bytes, { limitInputPixels: 40000000, failOn: 'warning', animated: true }),
        meta = await image.metadata();
      if (
        (meta.pages ?? 1) > 1 ||
        !meta.width ||
        !meta.height ||
        meta.width > 40000 ||
        meta.height > 40000 ||
        meta.width * meta.height > 40000000
      )
        throw new Error('pixels');
      const { data, info } = await image.rotate().ensureAlpha().raw().toBuffer({ resolveWithObject: true });
      const output = await sharp(data, {
        raw: { width: info.width, height: info.height, channels: info.channels },
      })
        .png()
        .toBuffer();
      if (output.length > MAX) throw new Error('output limit');
      return output;
    });
  } catch {
    throw bad('Imagen inválida, MIME incompatible o límite excedido');
  }
}
export function imageName(path: string): string {
  if (!path.startsWith('/uploads/products/') || !path.endsWith('.png')) throw missing();
  const name = path.slice('/uploads/products/'.length);
  uuid.parse(name.slice(0, -4));
  return name;
}
export async function readImage(config: Config, path: string | null): Promise<Buffer> {
  if (!path) throw missing();
  let name: string;
  try {
    name = imageName(path);
  } catch {
    throw missing();
  }
  try {
    return await readFile(join(config.UPLOAD_DIR, 'products', name));
  } catch {
    throw missing();
  }
}
export async function persistImage(
  config: Config,
  bytes: Buffer,
): Promise<{ path: string; remove: () => Promise<void> }> {
  const name = randomUUID() + '.png',
    directory = join(config.UPLOAD_DIR, 'products');
  await mkdir(directory, { recursive: true });
  const target = join(directory, name);
  await writeFile(target, bytes, { flag: 'wx', mode: 0o640 });
  return {
    path: '/uploads/products/' + name,
    remove: async () => {
      await unlink(target).catch(() => {});
    },
  };
}
export const removeImage = async (config: Config, path: string): Promise<void> => {
  try {
    await unlink(join(config.UPLOAD_DIR, 'products', imageName(path)));
  } catch {
    /* A referenced or unavailable old image is left for reconciliation. */
  }
};
