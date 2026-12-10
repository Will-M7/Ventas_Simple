import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs/promises";
import path from "node:path";
import os from "node:os";
import { execFile, spawn } from "node:child_process";
import { promisify } from "node:util";
import { once } from "node:events";
import net from "node:net";
const exec = promisify(execFile);
const repository = path.resolve(import.meta.dirname, "..");

test(
  "LAN isolated lifecycle: config, repeat start, stop, CORS, secret preservation and unrelated process protection",
  { timeout: 60000 },
  async (t) => {
    const freePort = async () => {
      const socket = net.createServer();
      await new Promise((resolve) => socket.listen(0, "127.0.0.1", resolve));
      const port = socket.address().port;
      await new Promise((resolve) => socket.close(resolve));
      return port;
    };
    const apiPort = await freePort(),
      webPort = await freePort();
    const root = await fs.mkdtemp(path.join(os.tmpdir(), "retail-lan-"));
    for (const folder of [
      "scripts",
      "backend-ts/dist/src",
      "web-storefront/node_modules/next/dist/bin",
      "web-storefront/.next",
      "bin",
    ])
      await fs.mkdir(path.join(root, folder), { recursive: true });
    for (const file of ["lan-runtime.mjs", "start-lan.sh", "stop-lan.sh"])
      await fs.writeFile(
        path.join(root, "scripts", file),
        (await fs.readFile(path.join(repository, "scripts", file), "utf8"))
          .replaceAll("3001", String(apiPort))
          .replaceAll("3000", String(webPort)),
      );
    await fs.copyFile(
      path.join(repository, "backend-ts/.env.example"),
      path.join(root, "backend-ts/.env.example"),
    );
    await fs.writeFile(path.join(root, "backend-ts/package.json"), "{}");
    await fs.symlink(
      path.join(repository, "backend-ts/node_modules"),
      path.join(root, "backend-ts/node_modules"),
    );
    await fs.writeFile(
      path.join(root, "web-storefront/.next/BUILD_ID"),
      "fixture",
    );
    // Stub dependency install/build and PostgreSQL probe; real TCP servers exercise lifecycle only.
    for (const file of ["npm", "pg_isready"])
      await fs.writeFile(path.join(root, "bin", file), file === "npm"
        ? '#!/bin/sh\ncase "$*" in *seed*) echo "Se intentó cargar datos demo" >&2; exit 99;; esac\nexit 0\n'
        : "#!/bin/sh\nexit 0\n", { mode: 0o755 });
    const server = (port) =>
      `const http=require('node:http');const s=http.createServer((q,r)=>{r.setHeader('content-type','application/json');r.end('{"status":"ok"}');}).listen(${port},'0.0.0.0');process.on('SIGTERM',()=>s.close());`;
    await fs.writeFile(
      path.join(root, "backend-ts/dist/src/server.js"),
      server(apiPort),
    );
    await fs.writeFile(
      path.join(root, "web-storefront/node_modules/next/dist/bin/next"),
      server(webPort) +
        "setTimeout(()=>{process.title='next-server (vfixture)';},250);",
    );
    const helper = (command, ...args) =>
      exec(process.execPath, ["scripts/lan-runtime.mjs", command, ...args], {
        cwd: root,
      });
    t.after(async () => {
      await helper("stop").catch(() => {});
      await fs.rm(root, { recursive: true, force: true });
    });
    await assert.rejects(
      helper("prepare", "192.168.1.25"),
      /Configura DATABASE_URL/,
    );
    let env = await fs.readFile(path.join(root, "backend-ts/.env"), "utf8");
    assert.match(env, /JWT_SECRET="[a-f0-9]{64}"/);
    assert.match(env, /PAYMENT_WEBHOOK_SECRET="[a-f0-9]{64}"/);
    const secret = env.match(/^JWT_SECRET=.*$/m)[0];
    env = env
      .replace(
        /^DATABASE_URL=.*$/m,
        "DATABASE_URL=postgres://demo@127.0.0.1:5432/demo",
      )
      .replace(
        /^CORS_ALLOWED_ORIGINS=.*$/m,
        "CORS_ALLOWED_ORIGINS=http://example.test",
      );
    await fs.writeFile(path.join(root, "backend-ts/.env"), env);
    await helper("prepare", "192.168.1.25");
    const after = await fs.readFile(path.join(root, "backend-ts/.env"), "utf8");
    assert.ok(after.includes(secret));
    assert.ok(
      after.includes(
        `http://example.test,http://localhost:${webPort},http://127.0.0.1:${webPort},http://192.168.1.25:${webPort}`,
      ),
    );
    assert.equal(
      (await fs.stat(path.join(root, "backend-ts/.env"))).mode & 0o777,
      0o600,
    );
    const options = {
      cwd: root,
      env: {
        ...process.env,
        LAN_IP: "192.168.1.25",
        PATH: path.join(root, "bin") + ":" + process.env.PATH,
      },
      timeout: 25000,
    };
    const started = await exec("bash", ["scripts/start-lan.sh"], options);
    assert.doesNotMatch(started.stdout, /cajero1|economista|TiendaDemo2026!/);
    assert.equal(
      (await fetch(`http://127.0.0.1:${apiPort}/health`)).status,
      200,
    );
    assert.equal((await fetch(`http://127.0.0.1:${webPort}/`)).status, 200);
    await new Promise((resolve) => setTimeout(resolve, 350));
    await exec("bash", ["scripts/start-lan.sh"], options);
    await new Promise((resolve) => setTimeout(resolve, 350));
    await exec("bash", ["scripts/stop-lan.sh"], options);
    await exec("bash", ["scripts/stop-lan.sh"], options);
    // A real unrelated listener must remain alive, even if a stale PID file refers to it.
    const outsider = spawn(process.execPath, ["-e", server(apiPort)], {
      cwd: os.tmpdir(),
      stdio: "ignore",
    });
    await once(outsider, "spawn");
    t.after(() => {
      outsider.kill("SIGTERM");
    });
    await new Promise((resolve) => setTimeout(resolve, 200));
    await fs.writeFile(
      path.join(root, "scripts/.logs/backend.pid.json"),
      JSON.stringify({
        pid: outsider.pid,
        start: "stale",
        uid: process.getuid(),
        cwd: root + "/backend-ts",
        command: "stale",
      }),
    );
    await helper("stop");
    await assert.rejects(helper("ports"), /Puerto \d+ ocupado/);
    assert.equal(
      (await fetch(`http://127.0.0.1:${apiPort}/health`)).status,
      200,
    );
    outsider.kill("SIGTERM");
    await once(outsider, "exit");
    const socket = net.createServer();
    await new Promise((resolve, reject) =>
      socket.once("error", reject).listen(apiPort, "127.0.0.1", resolve),
    );
    await new Promise((resolve) => socket.close(resolve));
  },
);
