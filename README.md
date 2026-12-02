# ERP Retail Multi-Sucursal v2.0

Ecosistema PostgreSQL para catálogo, inventario, POS, caja, contabilidad y pedidos web. El servidor definitivo está en `backend-ts/`; Android/Desktop en `mobile/`; la tienda de clientes en `web-storefront/`.

## Arquitectura

```mermaid
flowchart LR
  A[Android / Desktop · personal] -->|Bearer + X-Store-Id · /api/v2| B[backend-ts · Express 5 · :3001]
  W[web-storefront · clientes · :3000] -->|sin sesión interna · /api/public/v1| B
  P[Confirmación de pago · servidor externo] -->|webhook autenticado| B
  B --> D[(PostgreSQL 16)]
```

La tienda pública no recibe JWT internos ni secretos de pago. El carrito, precios, permisos, stock y caja se aíslan por sucursal. Crear un pedido web **no reserva existencias**: confirmar el pago crea una única venta WEB, descuenta stock y registra su asiento en una transacción. Los importes son centavos enteros; los precios y costos definitivos los calcula el servidor.

| Directorio | Responsabilidad | Guía |
|---|---|---|
| `backend-ts/` | API interna/pública, migraciones PostgreSQL, reglas transaccionales | [Backend](backend-ts/README.md) · [Contrato HTTP](docs/API-v2.md) |
| `mobile/` | Aplicación interna Android y Desktop | [Clientes](mobile/README.md) |
| `web-storefront/` | Catálogo público, checkout y seguimiento | [Tienda](web-storefront/README.md) |
| `deploy/` | Ejemplos Ubuntu/systemd y privilegios de base | [Despliegue](deploy/README.md) |

Los prototipos anteriores se retiraron. Se conservaron intactas las tres migraciones originales y sus checksums en `backend-ts/tests/migration-checksums.json`. Una base PostgreSQL con historial SQLx verificable se adopta sin ejecutar de nuevo las migraciones. **No hay importador automático de datos SQLite**: retirar el prototipo no convierte sus datos a v2; cualquier importación requiere un proceso separado y conciliación.

## Requisitos

- Node.js **>=22**, npm.
- PostgreSQL **>=15**; el Compose incluido utiliza **16** y volumen persistente.
- Docker Engine y Compose v2+ si se usa el contenedor de desarrollo.
- JDK **17+** para el ecosistema Kotlin; el wrapper/AGP actual de este repositorio requiere **JDK 21** para ejecutar los builds Android/Desktop. Android SDK 36 para Android.

## Arranque local, en orden

### 1. PostgreSQL

Desde la raíz, crea `.env` desde `.env.example` **sin sobrescribir uno existente** y asigna una contraseña nueva a `POSTGRES_PASSWORD`. Este archivo solo configura PostgreSQL de desarrollo; no se copia al frontend.

```bash
cp -n .env.example .env
# Editar .env y completar POSTGRES_PASSWORD.
docker compose config --quiet
docker compose up -d --wait postgres
```

El puerto de base solo escucha en `127.0.0.1`, por defecto 5432. Cambia `POSTGRES_PORT` si está ocupado. El volumen conserva datos al reiniciar; **no ejecutes `docker compose down -v` sobre datos que debas conservar**. Las variables iniciales del contenedor no cambian usuarios ni contraseñas de un volumen ya inicializado. El usuario de bootstrap del contenedor es administrador PostgreSQL, solo apropiado como conexión única en desarrollo; producción exige roles separados.

### 2. Backend :3001

```bash
cd backend-ts
npm ci
cp -n .env.example .env
# Editar .env con la conexión, secretos independientes y contraseña inicial.
npm run build
npm start
```

Configura `DATABASE_URL` con el usuario/base/puerto del Compose y contraseña codificada para URL, `JWT_SECRET`, `PAYMENT_WEBHOOK_SECRET`, `BOOTSTRAP_ADMIN_USER` y `BOOTSTRAP_ADMIN_PASS`. Los dos secretos deben ser independientes y aleatorios, de al menos 32 bytes; la contraseña inicial, de al menos 12 caracteres. El bootstrap solo crea `SUPER_ADMIN` si aún no hay usuarios. No hay contraseñas funcionales predeterminadas.

En `backend-ts/.env`, para la tienda local:

```dotenv
HOST=127.0.0.1
PORT=3001
PUBLIC_CORS_ALLOWED_ORIGINS=http://localhost:3000
# Para un cliente interno de navegador, indicar su origen exacto; Android/Desktop no necesitan CORS.
CORS_ALLOWED_ORIGINS=
```

`npm start` verifica/aplica las migraciones antes de aceptar peticiones. `curl --fail http://127.0.0.1:3001/health` debe confirmar PostgreSQL disponible. Si usas clientes físicos en LAN, configura una interfaz accesible y el firewall, o un reverse proxy HTTPS; `127.0.0.1` solo acepta conexiones locales.

### 3. Tienda pública :3000

En otra terminal:

```bash
cd web-storefront
npm ci
cp -n .env.example .env.local
npm run dev
```

Abre http://localhost:3000. `NEXT_PUBLIC_API_BASE_URL=http://127.0.0.1:3001` debe ser accesible **desde el navegador del cliente**. Al cambiarlo en producción se necesita un nuevo build. Autoriza el origen real de la tienda en `PUBLIC_CORS_ALLOWED_ORIGINS`.

### 4. Android / Desktop

Configura en el login del cliente la raíz de la API, sin `/api/v2`: `http://127.0.0.1:3001/` para Desktop local, `http://10.0.2.2:3001/` en el emulador Android o la dirección LAN/HTTPS del servidor para un dispositivo físico. No uses el localhost del teléfono para apuntar al equipo de desarrollo.

```bash
cd mobile
./gradlew :app:desktopApp:run --no-configuration-cache
# Android, con SDK configurado:
./gradlew :app:androidApp:assembleDebug :app:androidApp:testDebugUnitTest --no-configuration-cache
```

## Verificación integral con PostgreSQL real

Crea una base **desechable y separada** `retail_erp_test` y una cuenta con permiso de crear esquemas dentro de ella. Exporta `TEST_DATABASE_URL` por un medio local seguro. Las pruebas nunca sustituyen esta variable por `DATABASE_URL` ni usan un backend ya levantado.

```bash
cd backend-ts
npm run build
# TEST_DATABASE_URL debe estar exportada antes de npm test.
npm test
npm run format:check
cd ../web-storefront
npm run build
npm run typecheck
npm test
```

`backend-ts/tests/ecosystem-e2e.test.ts`, incluido en `npm test`, crea un esquema UUID, aplica migraciones, inicia HTTP real en un puerto efímero y prueba la cadena completa: bootstrap, economista, T001, rol Cajero y asignación; compras con promedio ponderado; catálogo/checkout públicos sin reserva; webhook idempotente con venta WEB/asiento; recojo; caja propia, venta POS, gasto y cierre; dashboards de tienda/global. El fixture cierra HTTP, elimina únicamente su esquema y retira imágenes temporales.

El escenario verifica **4650** centavos de ventas, **2640** de costo, **2010** de utilidad bruta, **210** de gastos, **1800** de utilidad neta y caja declarada/esperada **11340**, con diferencia **0**. Todos los asientos deben balancear. Son datos sintéticos de prueba, no cifras del negocio.

La suite anterior mantiene cobertura de permisos, concurrencia, stock, replays, cierre contable e imágenes. La prueba integral ejercita los contratos HTTP que consumen los clientes; no automatiza pantallas Android/Desktop. La tienda tiene además pruebas Chromium móvil/escritorio con API de prueba: `npm run test:e2e` (véase su README).

## Checklist Ubuntu Server

- [ ] Preparar un release independiente; ejecutar builds y suites sobre PostgreSQL desechable antes de desplegar.
- [ ] Usar usuario Linux dedicado, Node >=22 y PostgreSQL actualizado; TLS válido, firewall y API en loopback detrás de reverse proxy. La tienda pública y API pueden tener dominios distintos.
- [ ] Guardar `JWT_SECRET` y `PAYMENT_WEBHOOK_SECRET` independientes en archivos fuera del repositorio con permisos restrictivos. Nunca incluirlos en `NEXT_PUBLIC_*`, bundles, capturas o logs. Limitar el acceso al webhook y verificar el importe/referencia en el proveedor externo antes de notificar.
- [ ] Definir `CORS_ALLOWED_ORIGINS` para clientes internos de navegador y `PUBLIC_CORS_ALLOWED_ORIGINS` para la tienda, con orígenes HTTPS exactos, sin comodín.
- [ ] Separar propietario DDL y runtime PostgreSQL: `MIGRATION_DATABASE_URL` / `DATABASE_URL`, misma instancia/base/esquema. Runtime sin superusuario, membresía de propietario, CREATE, TRUNCATE, BYPASSRLS ni facultad de deshabilitar triggers. Véase [aprovisionamiento](deploy/README.md).
- [ ] Realizar backup previo y ensayar migración/restore en otra base. Mantener PostgreSQL y `UPLOAD_DIR` persistentes, fuera del directorio sustituible del release; permisos exclusivos del servicio.
- [ ] Instalar/adaptar ejemplos systemd de `deploy/systemd/`; no ejecutar como root. Configurar servicios y reverse proxy: Compose solo levanta PostgreSQL, no las aplicaciones.
- [ ] Respaldar PostgreSQL (`pg_dump -Fc`) e imágenes de forma coordinada, copiar cifrado fuera del servidor, fijar retención y ensayar restauración. No usar SQLite como respaldo de v2.
- [ ] Revisar limitación pública detrás del proxy: el backend cuenta la IP real del socket, por lo que un proxy puede compartir una cuota para todos sus clientes. Configurar una cuota apropiada y protección adicional en el borde; no confiar arbitrariamente en `X-Forwarded-For`.
- [ ] Verificar `/health`, login y aislamiento de sucursal, pedido/pago/recojo, cierre de caja y dashboards; revisar alertas y backups. No cambiar release ni migrar producción como parte de una prueba local.

## Higiene Git

El `.gitignore` raíz excluye entornos reales, dependencias, builds, pruebas generadas, bases locales, logs e imágenes operativas; solo se versionan plantillas sin secretos y `backend-ts/uploads/.gitkeep`. [Comprobador](deploy/check-repository.mjs): `node deploy/check-repository.mjs` detecta artefactos rastreados y archivos nuevos no ignorados en rutas prohibidas. Elimina del índice cualquier archivo operativo previamente versionado; ignorarlo no basta.

Los cambios de implementación y limpieza quedan visibles en `git status` para revisión. Un árbol sin cambios exige guardar esos cambios en un commit; esta consolidación no crea commits automáticamente.
