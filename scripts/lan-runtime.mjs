import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import net from "node:net";
import { spawn } from "node:child_process";
import { createRequire } from "node:module";
import { fileURLToPath } from "node:url";
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const logs = path.join(root, "scripts/.logs");
fs.mkdirSync(logs, { recursive: true, mode: 0o700 });
const require = createRequire(path.join(root, "backend-ts/package.json"));
const envPath = path.join(root, "backend-ts/.env");
const readEnv = () => require("dotenv").parse(fs.readFileSync(envPath));
function update(file, values) {
  let text = fs.existsSync(file) ? fs.readFileSync(file, "utf8") : "";
  for (const [key, value] of Object.entries(values)) {
    const line = `${key}=${JSON.stringify(value)}`;
    const pattern = new RegExp(`^${key}=.*$`, "gm");
    text = pattern.test(text)
      ? text.replace(pattern, () => line)
      : `${text.trimEnd()}\n${line}\n`;
  }
  const tmp = file + ".lan-tmp";
  fs.writeFileSync(tmp, text, { mode: 0o600 });
  fs.renameSync(tmp, file);
  fs.chmodSync(file, 0o600);
}
function identity(pid) {
  try {
    const base = `/proc/${pid}`;
    const stat = fs.readFileSync(`${base}/stat`, "utf8");
    const tail = stat.slice(stat.lastIndexOf(")") + 2).split(" ");
    return {
      pid,
      start: tail[19],
      uid: fs.statSync(base).uid,
      cwd: fs.readlinkSync(`${base}/cwd`),
      exe: fs.readlinkSync(`${base}/exe`),
      title: fs.readFileSync(`${base}/cmdline`, "utf8").split("\0")[0],
      command: crypto
        .createHash("sha256")
        .update(fs.readFileSync(`${base}/cmdline`))
        .digest("hex"),
    };
  } catch {
    return null;
  }
}
function isOwned(saved) {
  const now = identity(saved?.pid);
  // Next changes process.title after boot; its original PID/start/executable still identify it.
  const commandMatches =
    now &&
    (now.command === saved.command ||
      (saved.cwd === path.join(root, "web-storefront") &&
        /^next-server \(v[^\n]+\)$/.test(now.title)));
  return (
    now &&
    commandMatches &&
    saved.uid === process.getuid() &&
    saved.cwd.startsWith(root + path.sep) &&
    now.cwd === saved.cwd &&
    now.pid === saved.pid &&
    now.start === saved.start &&
    now.uid === saved.uid &&
    now.exe === saved.exe
  );
}
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
async function stop() {
  for (const service of ["web", "backend"]) {
    const file = path.join(logs, `${service}.pid.json`);
    if (!fs.existsSync(file)) continue;
    const saved = JSON.parse(fs.readFileSync(file, "utf8"));
    if (isOwned(saved)) {
      process.kill(saved.pid, "SIGTERM");
      for (let i = 0; i < 450 && isOwned(saved); i++) await sleep(100);
      if (isOwned(saved))
        throw new Error(
          `${service} sigue cerrando conexiones. Reintenta stop-lan; no se fuerza su terminación.`,
        );
      console.log(`${service}: detenido`);
    } else
      console.log(
        `${service}: registro antiguo; ningún proceso ajeno fue detenido`,
      );
    fs.unlinkSync(file);
  }
}
async function portFree(port) {
  await new Promise((resolve, reject) => {
    const socket = net.createServer();
    socket.once("error", () =>
      reject(
        new Error(
          `Puerto ${port} ocupado por un proceso no administrado. Ciérralo manualmente o usa stop-lan.sh si pertenece a este arranque.`,
        ),
      ),
    );
    socket.listen(port, "0.0.0.0", () => socket.close(resolve));
  });
}
async function launch(service) {
  const backend = service === "backend";
  await portFree(backend ? 3001 : 3000);
  const cwd = path.join(root, backend ? "backend-ts" : "web-storefront");
  const output = fs.openSync(path.join(logs, `${service}.log`), "a", 0o600);
  const args = backend
    ? ["dist/src/server.js"]
    : [
        "node_modules/next/dist/bin/next",
        "start",
        "--hostname",
        "0.0.0.0",
        "--port",
        "3000",
      ];
  const child = spawn(process.execPath, args, {
    cwd,
    detached: true,
    stdio: ["ignore", output, output],
    env: {
      ...process.env,
      ...(backend ? readEnv() : {}),
      NODE_ENV: backend ? "development" : "production",
    },
  });
  fs.closeSync(output);
  await new Promise((resolve, reject) => {
    child.once("spawn", resolve);
    child.once("error", reject);
  });
  await sleep(100);
  const saved = identity(child.pid);
  if (!saved)
    throw new Error(
      `${service} no arrancó. Revisa scripts/.logs/${service}.log`,
    );
  fs.writeFileSync(
    path.join(logs, `${service}.pid.json`),
    JSON.stringify(saved),
    { mode: 0o600 },
  );
  child.unref();
}
try {
  const command = process.argv[2];
  if (command === "prepare") {
    if (process.env.NODE_ENV === "production")
      throw new Error("Arranque LAN prohibido en producción");
    const ip = process.argv[3];
    if (net.isIP(ip) !== 4 || ip === "0.0.0.0" || ip.startsWith("127."))
      throw new Error(
        "IP LAN IPv4 inválida; define LAN_IP con la IP de tu interfaz Wi-Fi",
      );
    if (!fs.existsSync(envPath))
      fs.copyFileSync(
        path.join(root, "backend-ts/.env.example"),
        envPath,
        fs.constants.COPYFILE_EXCL,
      );
    const env = readEnv();
    if (env.NODE_ENV === "production")
      throw new Error(
        "backend-ts/.env indica producción; arranque LAN prohibido",
      );
    const origins = (value) =>
      [
        ...new Set([
          ...(value ?? "")
            .split(",")
            .map((v) => v.trim())
            .filter(Boolean),
          "http://localhost:3000",
          "http://127.0.0.1:3000",
          `http://${ip}:3000`,
        ]),
      ].join(",");
    update(envPath, {
      HOST: "0.0.0.0",
      PORT: "3001",
      JWT_SECRET:
        env.JWT_SECRET ||
        process.env.LAN_JWT_SECRET ||
        crypto.randomBytes(32).toString("hex"),
      PAYMENT_WEBHOOK_SECRET:
        env.PAYMENT_WEBHOOK_SECRET ||
        process.env.LAN_WEBHOOK_SECRET ||
        crypto.randomBytes(32).toString("hex"),
      BOOTSTRAP_ADMIN_USER: env.BOOTSTRAP_ADMIN_USER || "admin",
      BOOTSTRAP_ADMIN_PASS:
        env.BOOTSTRAP_ADMIN_PASS || crypto.randomBytes(24).toString("hex"),
      CORS_ALLOWED_ORIGINS: origins(env.CORS_ALLOWED_ORIGINS),
      PUBLIC_CORS_ALLOWED_ORIGINS: origins(env.PUBLIC_CORS_ALLOWED_ORIGINS),
    });
    if (!env.DATABASE_URL || env.DATABASE_URL.includes("replace_me"))
      throw new Error(
        "Configura DATABASE_URL en backend-ts/.env para tu PostgreSQL local y vuelve a ejecutar. Las claves ya fueron generadas; no se sobrescribirán.",
      );
    update(path.join(root, "web-storefront/.env.local"), {
      NEXT_PUBLIC_API_BASE_URL: `http://${ip}:3001`,
    });
  } else if (command === "stop") await stop();
  else if (command === "ports") {
    await portFree(3000);
    await portFree(3001);
  } else if (command === "launch") await launch(process.argv[3]);
  else if (command === "fingerprint") {
    const folder = path.join(root, process.argv[3]);
    const hash = crypto.createHash("sha256");
    function walk(dir) {
      for (const item of fs
        .readdirSync(dir, { withFileTypes: true })
        .sort((a, b) => a.name.localeCompare(b.name))) {
        if (
          [
            "node_modules",
            "dist",
            ".next",
            ".logs",
            "uploads",
            ".test-data",
            "test-results",
            "playwright-report",
          ].includes(item.name)
        )
          continue;
        const file = path.join(dir, item.name);
        if (item.isDirectory()) walk(file);
        else if (
          item.isFile() &&
          !item.name.endsWith(".tsbuildinfo") &&
          !item.name.startsWith(".env")
        ) {
          hash.update(path.relative(folder, file));
          hash.update(fs.readFileSync(file));
        }
      }
    }
    walk(folder);
    if (process.argv[3] === "web-storefront")
      hash.update(fs.readFileSync(path.join(folder, ".env.local")));
    console.log(hash.digest("hex"));
  } else throw new Error("Comando LAN desconocido");
} catch (error) {
  console.error(error.message);
  process.exitCode = 1;
}
