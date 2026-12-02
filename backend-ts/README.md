# ERP Retail v2 — TypeScript, Express y PostgreSQL

Backend definitivo del ecosistema v2: API interna multi-sucursal para `mobile/app/erp/` y canal público para `web-storefront/`. Implementación, migraciones, pruebas y configuración viven en esta carpeta. Véase la [guía maestra](../README.md) para arranque y despliegue.

Requiere **Node.js >=22** y **PostgreSQL >=15**. Express 5 propaga errores de handlers async al manejador global. TypeScript se compila con `strict` y `noUncheckedIndexedAccess`.

## Arranque

```bash
cd backend-ts
npm ci
cp .env.example .env
# Completar DATABASE_URL, JWT_SECRET, PAYMENT_WEBHOOK_SECRET y credenciales iniciales.
npm run build
npm start
```

Para desarrollo: `npm run dev`. Migraciones independientes: `npm run migrate`.

El puerto predeterminado es **3001**. Usar una URL raíz como `http://127.0.0.1:3001/` en Android/Desktop; sus rutas privadas siguen bajo `/api/v2`. No se requiere cambiar ningún cliente.

Al iniciar se verifica que runtime y propietario de migraciones apunten a la misma instancia/base/esquema, se migran/verifican las tablas y se ejecuta el bootstrap. Si ya hay usuarios, las variables bootstrap no reemplazan contraseñas ni crean otra cuenta. El primer usuario se crea como `SUPER_ADMIN`, en una transacción serializada. Los hashes Argon2id son compatibles con Rust; el trabajo Argon2 tiene un semáforo de cuatro operaciones.

`SIGINT` y `SIGTERM` cierran el listener, dejan finalizar las peticiones en curso y luego cierran el pool. El servidor solo anuncia disponibilidad después de migrar y completar bootstrap. `GET /health` consulta `version()` y la zona horaria en PostgreSQL y devuelve `status`, `database`, `version` PostgreSQL, `timezone` y `business_date` en Lima. Un fallo de base devuelve 503 sin detalles SQL.

## Configuración

| Variable                                       | Valor / regla                                                                     |
| ---------------------------------------------- | --------------------------------------------------------------------------------- |
| `HOST`, `PORT`                                 | `127.0.0.1`, `3001`                                                               |
| `DATABASE_URL`                                 | Conexión obligatoria del runtime                                                  |
| `MIGRATION_DATABASE_URL`                       | Propietario DDL opcional; misma base y esquema                                    |
| `DATABASE_MAX_CONNECTIONS`                     | 10, rango 1..1000                                                                 |
| `JWT_SECRET`                                   | Obligatoria, 32..1024 bytes; sin secreto predeterminado                           |
| `JWT_ISSUER`, `JWT_AUDIENCE`                   | `retail-erp`, `retail-internal`                                                   |
| `JWT_TTL_SECONDS`                              | 3600, rango 1..86400                                                              |
| `BOOTSTRAP_ADMIN_USER`, `BOOTSTRAP_ADMIN_PASS` | Solo se exigen si no hay usuarios; contraseña de 12 caracteres y hasta 1024 bytes |
| `BUSINESS_TIME_ZONE`                           | Solo `America/Lima`                                                               |
| `CORS_ALLOWED_ORIGINS`                         | Orígenes internos HTTP(S) explícitos, separados por comas                         |
| `PUBLIC_CORS_ALLOWED_ORIGINS`                  | Lista independiente para tienda web                                               |
| `PUBLIC_RATE_LIMIT_PER_MINUTE`                 | 120, rango 1..10000, por IP real del socket                                       |
| `WEB_ORDER_TTL_MINUTES`                        | 45, rango 1..1440                                                                 |
| `PAYMENT_WEBHOOK_SECRET`                       | Obligatoria, 32..1024 bytes; solo entre servidores                                |
| `UPLOAD_DIR`                                   | `uploads`; directorio privado, sin ruta estática                                  |
| `TEST_DATABASE_URL`                            | Base desechable explícita para integración; jamás se sustituye por `DATABASE_URL` |

El rol runtime necesita CONNECT/USAGE y DML sobre tablas de negocio. Debe ser diferente del propietario DDL y no tener superusuario, BYPASSRLS, propiedad, CREATE, TRUNCATE ni facultad de deshabilitar triggers. No concederle escritura sobre los historiales de migración. Estas restricciones se aprovisionan en PostgreSQL, no con headers del cliente.

## Migraciones y adopción de bases Rust

Las tres migraciones SQL son copias **byte por byte** de las de Rust. Conservan FKs compuestas, inmutabilidad, triggers de stock, protección del economista/último administrador, partida doble diferida y ciclo de pedidos.

`src/db/migrator.ts` verifica y aplica todo en una transacción sobre un cliente dedicado, bajo bloqueo de migración y bloqueo contable. Registra SHA-256 en `erp_ts_migrations`. También verifica el SHA-384 y `success` de `_sqlx_migrations`, por lo que adopta migraciones ya aplicadas por SQLx sin volver a ejecutarlas. Cuando aplica una migración nueva deja ambos historiales compatibles. Checksums diferentes, versiones desconocidas o un esquema existente sin historial verificable detienen el arranque; no se marcan tablas preexistentes como migradas a ciegas.

La migración 0002 conserva la protección original: una base con ventas MIXTO históricas sin desglose de efectivo exige conciliación antes de migrar. No se modifica ni se inventa ese dato.

## Dinero, validación e idempotencia

Los importes HTTP siguen siendo **números JSON enteros en centavos**, nunca cadenas ni decimales. `1550` representa S/ 15.50. Los importes recibidos se validan con Zod estricto e integridad segura de JavaScript. Los cuerpos rechazan campos desconocidos, incluyendo campos de precio enviados al POS.

El parser `pg.types.setTypeParser(20, ...)` convierte BIGINT únicamente si `Number.isSafeInteger` se cumple. También se controlan números dentro de JSON/JSONB, porque `to_jsonb` y `jsonb_agg` no pasan por el parser int8. Las operaciones monetarias usan `BigInt` intermedio; costo promedio ponderado redondea mitad hacia arriba al centavo. No se usan decimales ni punto flotante para cálculos monetarios.

**Límite intencional de esta implementación:** Rust/Kotlin admiten todo `i64`/`Long`, mientras que este contrato Node limita los números a ±`Number.MAX_SAFE_INTEGER` (9 007 199 254 740 991 centavos), según lo exigido para `pg`. Una entrada fuera del rango se rechaza con 400; una fila BIGINT/JSONB fuera de ese rango produce `500` con código explícito `unsafe_integer`, sin redondear ni filtrar datos de la base. La representación JSON y los nombres de campos permanecen iguales dentro del rango soportado. La validación del texto JSON detecta además fracciones o exponentes en campos monetarios antes de que `JSON.parse` pueda redondearlos.

Compras, ajustes de inventario, ventas y pagos al personal requieren `operation_id`. Confirmación web manual también lo requiere; el asiento manual admite UUID opcional. La huella SHA-256 reproduce la tupla serializada por Rust `(actor, store, kind, input)`, con campos opcionales explícitamente `null` y el mismo orden de estructura. Los ítems se agrupan/ordenan por UUID antes de calcularla; productos duplicados de compra exigen el mismo costo. Un replay devuelve el cuerpo original con 200; un UUID reutilizado con otra solicitud/tienda/actor/tipo devuelve 409. La respuesta original de creación no se reescribe después de una anulación.

Cada escritura usa un cliente adquirido con `pool.connect()` y `BEGIN/COMMIT/ROLLBACK`. El orden es bloqueo contable `72026001`, usuario/version de sesión, tienda, caja/pedido y productos por UUID ascendente. El actor SQL se establece con `set_config(..., true)` dentro de la transacción. Los permisos de tienda se vuelven a resolver antes de escribir. Los dashboards usan una transacción `REPEATABLE READ READ ONLY`. El checkout toma el bloqueo contable y su referencia idempotente, pero no bloquea ni reserva stock; sus consultas de disponibilidad son informativas.

## API interna `/api/v2`

Todas las rutas salvo `auth/login` requieren `Authorization: Bearer <JWT>`. Se valida HS256, issuer, audience, expiración, `iat` y `session_version`/actividad en la base en cada petición. La versión también se comprueba dentro de cada escritura. Cambio/reset de contraseña y cambios de actividad revocan sesiones mediante el mismo trigger PostgreSQL.

`X-Store-Id` resuelve permisos locales en rutas globales. En una ruta `/stores/{store_id}/...`, si también se envía el header debe coincidir o devuelve 400. Un colaborador sin asignación/rol activo recibe 403. La respuesta de login conserva `token`, `token_type`, `expires_in`, `user` y `accessible_stores` con `id`, `code`, `name`, `role_id`, `role_name`, `permissions`.

| Módulo           | Rutas                                                                                                                                                                                                                           |
| ---------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Autenticación    | `POST /auth/login`, `POST /auth/change-password`                                                                                                                                                                                |
| Gobernanza       | `POST /governance/economistas`                                                                                                                                                                                                  |
| Sucursales       | `GET/POST /stores`, `PATCH /stores/{id}`                                                                                                                                                                                        |
| Permisos y roles | `GET /permissions`, `GET/POST /stores/{store}/roles`, `PATCH/DELETE /stores/{store}/roles/{id}`                                                                                                                                 |
| Usuarios         | `GET/POST /users`, `PATCH /users/{id}/status`, `POST /users/{id}/reset-password`                                                                                                                                                |
| Personal         | `GET /stores/{store}/staff`, `POST /stores/{store}/assignments`, `PATCH /stores/{store}/assignments/{id}`                                                                                                                       |
| Catálogo         | `GET/POST /categories`, `GET/POST /products`, `PATCH /products/{id}`, `GET/POST /products/{id}/image`                                                                                                                           |
| Precio local     | `GET /stores/{store}/products`, `PUT /stores/{store}/products/{id}`                                                                                                                                                             |
| Inventario       | `POST /stores/{store}/inventory/purchases`, `POST /stores/{store}/inventory/adjustments`, `GET /stores/{store}/inventory/kardex`                                                                                                |
| Cajas            | `POST /stores/{store}/cash-sessions/open`, `GET /stores/{store}/cash-sessions/active`, `GET /stores/{store}/cash-sessions`, `POST /stores/{store}/cash-sessions/{id}/expenses`, `POST /stores/{store}/cash-sessions/{id}/close` |
| POS              | `GET/POST /stores/{store}/sales`, `POST /stores/{store}/sales/{id}/void`                                                                                                                                                        |
| Pagos            | `GET/POST /stores/{store}/staff-payments`                                                                                                                                                                                       |
| Reportes         | `GET /stores/{store}/dashboard`, `GET /accounting/global-dashboard`, `GET /accounting/journal`                                                                                                                                  |
| Contabilidad     | `POST /accounting/adjustments`, `GET /accounting/periods`, `POST /accounting/periods/close`                                                                                                                                     |
| Pedidos internos | `GET /stores/{store}/web-orders`, `POST /stores/{store}/web-orders/{id}/confirm-payment`, `POST /stores/{store}/web-orders/{id}/status`, `POST /stores/{store}/web-orders/expire-stale`                                         |

Los cuerpos y permisos están documentados en [Contrato HTTP v2](../docs/API-v2.md); las pruebas usan los mismos nombres empleados por `mobile/app/erp/`. Las listas paginadas devuelven `{items,total,limit,offset}`, con limit 1..200 y offset 0..1000000. Las fechas `from/to` son inclusivas en Lima; sin fechas se usa el día comercial actual.

`SUPER_ADMIN` opera/administra y lee contabilidad, sin ajustes/cierres manuales. Solo puede crear al primer economista activo. `ECONOMISTA` tiene lectura global, dashboards y herramientas contables; no vende, anula ni administra roles operativos. Los gestores locales no pueden conceder permisos superiores a los propios ni modificar cuentas compartidas protegidas. Los economistas y el último superadministrador están protegidos tanto en API como en triggers.

EFECTIVO y MIXTO requieren caja abierta propia (o administración autorizada por super); MIXTO requiere efectivo entre cero y el total. Caja esperada = apertura + efectivo de ventas completadas − gastos de caja. Los pagos de personal tienen libro/asiento propios y no alteran implícitamente la caja POS. Las anulaciones restauran stock con costo histórico y crean el contra-asiento exacto; devolver efectivo exige que la caja original siga abierta y tenga fondos. Los períodos cerrados bloquean efectos nuevos, manteniendo replays ya confirmados.

## Canal público `/api/public/v1`

- `GET /stores`
- `GET /stores/{store}/categories`
- `GET /stores/{store}/products`
- `GET /products/{product}/image`
- `POST /stores/{store}/orders`
- `GET /orders/{order_code}?phone=...`
- `POST /webhooks/payment-confirmed`

Las respuestas públicas se construyen con listas explícitas de campos: no incluyen costos, mínimos, identificadores de empleados, contabilidad ni datos personales del cliente. El seguimiento exige teléfono normalizado y devuelve el mismo 404 para teléfono ajeno/pedido inexistente. El checkout idempotente por `client_order_ref` guarda snapshots de precio/nombre y expiración, sin descuento de existencias.

El webhook exige exactamente un `X-Webhook-Secret`; compara hashes SHA-256 de tamaño fijo con `timingSafeEqual` antes de procesar el JSON. Debe enviar identificador/código de pedido, referencia externa única, importe exacto, medio digital y proveedor. Webhook y respaldo interno comparten el mismo servicio de confirmación, con una sola venta WEB, Kardex `VENTA_WEB` y asiento atómicos. Un replay con la referencia ya confirmada devuelve el estado actual del pedido sin duplicar efectos.

Si hay importe/proveedor incorrecto (422), expiración/cancelación/tienda inactiva o falta de stock (409), se revierte el trabajo de negocio y se persiste la alerta en otra transacción. Una confirmación tardía puede marcar el pendiente como EXPIRADO. La API no cobra tarjetas, inicia transferencias ni emite reembolsos externos; estas referencias representan pagos verificados fuera del servidor.

CORS público solo permite GET/POST y Content-Type, sin Bearer, contexto de empleados ni secreto de webhook para navegador. El limitador usa `req.socket.remoteAddress`, ignora `X-Forwarded-For`, limita a 10 000 ventanas por proceso y devuelve 429/Retry-After. No se comparte entre instancias; tras un proxy cuenta su IP. Los headers CORS también se añaden a errores del limitador.

## Imágenes y HTTP

Imágenes: firma real JPEG/PNG/WebP, MIME coincidente, hasta 5 MiB y 40 MP, rechazo de APNG/WebP animado, dos normalizaciones simultáneas y recodificación desde píxeles orientados a PNG nuevo sin EXIF/XMP/ICC. Se admite cuerpo binario o un solo campo multipart `image`/`file`. Un fallo elimina el archivo nuevo; reemplazos antiguos se eliminan solo si ya no están referenciados. Las descargas privadas usan Bearer/contexto y `private, no-cache`; las públicas, `no-store`.

Helmet está activo. JSON tiene límite de 1 MiB; uploads tienen límite HTTP adicional de 6 MiB y validación de imagen de 5 MiB. Los errores de negocio conservan `{error:{code,message}}`; un 500 genérico nunca devuelve stack trace, SQL ni credenciales. No hay trazas de bodies, teléfonos ni secretos.

## Verificación

```bash
npm run build
TEST_DATABASE_URL=postgres://erp_test:secret@127.0.0.1:5432/retail_erp_test npm test
npm run format:check
```

Las pruebas no omiten integración silenciosamente: sin `TEST_DATABASE_URL`, ésta falla con un mensaje explícito. Cada escenario crea un esquema `ts_test_<UUID>`, inicia HTTP real sobre puerto efímero y elimina solo ese esquema y sus imágenes de prueba al terminar. Nunca usa la base runtime como sustituto. La cuenta de pruebas necesita CREATE SCHEMA; la base debe ser desechable.

La suite cubre dominio/overflow/hash/gobernanza/partida doble, migraciones nuevas/adoptadas/checksums, login/revocación, aislamiento y roles, costo promedio, replays/concurrencia, cajas y arqueo, anulaciones, pagos, dashboards redaccionados, diario/cierre, imágenes, privacidad pública, checkout, webhook, alertas y carreras POS/web. También verifica los SHA-256 de las tres migraciones originales sin depender de prototipos retirados. La prueba `tests/ecosystem-e2e.test.ts` recorre el ciclo empresarial completo por HTTP y PostgreSQL reales; está incluida en `npm test`.

La consolidación se verifica con build, formato y la suite completa sobre PostgreSQL real. Las pruebas de compatibilidad previas confirmaron adopción SQLx, Argon2/JWT y replays entre implementaciones; su conservación no requiere mantener el prototipo en el repositorio. Los resultados reproducibles actuales se registran en [verificación integral](../docs/VERIFICACION-v2.md).
