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
| `JWT_TTL_SECONDS`                              | 604800, rango 1..2592000                                                              |
| `BOOTSTRAP_ADMIN_USER`, `BOOTSTRAP_ADMIN_PASS` | Solo se exigen si no hay usuarios; contraseña de 8 caracteres y hasta 1024 bytes |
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

Las tres primeras migraciones SQL son copias **byte por byte** de las de Rust. Conservan FKs compuestas, inmutabilidad, triggers de stock, protección del economista/último administrador, partida doble diferida y ciclo de pedidos.

`src/db/migrator.ts` verifica y aplica todo en una transacción sobre un cliente dedicado, bajo bloqueo de migración y bloqueo contable. Registra SHA-256 en `erp_ts_migrations`. También verifica el SHA-384 y `success` de `_sqlx_migrations`, por lo que adopta migraciones ya aplicadas por SQLx sin volver a ejecutarlas. Cuando aplica una migración nueva deja ambos historiales compatibles. Checksums diferentes, versiones desconocidas o un esquema existente sin historial verificable detienen el arranque; no se marcan tablas preexistentes como migradas a ciegas.

La migración 0002 conserva la protección original: una base con ventas MIXTO históricas sin desglose de efectivo exige conciliación antes de migrar. No se modifica ni se inventa ese dato.

## Dinero, validación e idempotencia

Los importes JSON siguen siendo **números enteros en centavos**, nunca cadenas ni decimales. En los campos de texto de formularios multipart se envían dígitos decimales enteros; los ítems JSON del formulario conservan números enteros. `1550` representa S/ 15.50. Los importes recibidos se validan con Zod estricto e integridad segura de JavaScript. Los cuerpos rechazan campos desconocidos, incluyendo campos de precio enviados al POS.

El parser `pg.types.setTypeParser(20, ...)` convierte BIGINT únicamente si `Number.isSafeInteger` se cumple. También se controlan números dentro de JSON/JSONB, porque `to_jsonb` y `jsonb_agg` no pasan por el parser int8. Las operaciones monetarias usan `BigInt` intermedio; costo promedio ponderado redondea mitad hacia arriba al centavo. No se usan decimales ni punto flotante para cálculos monetarios.

**Límite intencional de esta implementación:** Rust/Kotlin admiten todo `i64`/`Long`, mientras que este contrato Node limita los números a ±`Number.MAX_SAFE_INTEGER` (9 007 199 254 740 991 centavos), según lo exigido para `pg`. Una entrada fuera del rango se rechaza con 400; una fila BIGINT/JSONB fuera de ese rango produce `500` con código explícito `unsafe_integer`, sin redondear ni filtrar datos de la base. La representación JSON y los nombres de campos permanecen iguales dentro del rango soportado. La validación del texto JSON detecta además fracciones o exponentes en campos monetarios antes de que `JSON.parse` pueda redondearlos.

Compras, ajustes de inventario, ventas y pagos al personal requieren `operation_id`. Confirmación web manual también lo requiere; el asiento manual admite UUID opcional. La huella SHA-256 reproduce la tupla serializada por Rust `(actor, store, kind, input)`, con campos opcionales explícitamente `null` y el mismo orden de estructura. Los ítems se agrupan/ordenan por UUID antes de calcularla; productos duplicados de compra exigen el mismo costo. Un replay devuelve el cuerpo original con 200; un UUID reutilizado con otra solicitud/tienda/actor/tipo devuelve 409. La respuesta original de creación no se reescribe después de una anulación.

Cada escritura usa un cliente adquirido con `pool.connect()` y `BEGIN/COMMIT/ROLLBACK`. El orden es bloqueo contable `72026001`, usuario/version de sesión, tienda, caja/pedido y productos por UUID ascendente. El actor SQL se establece con `set_config(..., true)` dentro de la transacción. Los permisos de tienda se vuelven a resolver antes de escribir. Los dashboards usan una transacción `REPEATABLE READ READ ONLY`. El checkout toma el bloqueo contable y su referencia idempotente, pero no bloquea ni reserva stock; sus consultas de disponibilidad son informativas.

## API interna `/api/v2`

Todas las rutas salvo `auth/login`, `auth/google/login` y `auth/google/recover-password` requieren `Authorization: Bearer <JWT>`. Se valida HS256, issuer, audience, expiración, `iat` y `session_version`/actividad en la base en cada petición. La versión también se comprueba dentro de cada escritura. Cambio/reset de contraseña y cambios de actividad revocan sesiones mediante el mismo trigger PostgreSQL.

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

`SUPER_ADMIN` es el Administrador General. Sus pantallas efectivas proceden de `global_role_id` o de `global_screens`: `sucursales`, `usuarios`, `finanzas_globales`, `auditoria`. Sin rol ni pantallas explícitas, un administrador nuevo recibe acceso total. La cuenta bootstrap es `is_root_admin=true` y siempre conserva todas las funciones: nadie puede desactivarla, eliminarla, degradarla o asociarla a un rol global. La migración marca como raíz al administrador activo más antiguo en bases existentes. `ECONOMISTA` sigue siendo compatible con la pantalla `finanzas_globales`; sus rutas de gobernanza anteriores permanecen disponibles. Los colaboradores siguen sujetos a su única sucursal activa y no pueden conceder permisos o pantallas que no poseen.

EFECTIVO y MIXTO requieren caja abierta propia; MIXTO requiere efectivo entre cero y el total. Caja esperada = apertura + efectivo de ventas completadas − gastos de caja. Los pagos de personal tienen libro/asiento propios y no alteran implícitamente la caja POS. Las anulaciones restauran stock con costo histórico y crean el contra-asiento exacto; devolver efectivo exige que la caja original siga abierta y tenga fondos. Los períodos cerrados bloquean efectos nuevos, manteniendo replays ya confirmados.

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

Helmet está activo. JSON tiene límite de 1 MiB; uploads y validación de archivos comparten un límite de 5 MiB (5 242 880 bytes). Los errores de negocio conservan `{error:{code,message}}`; un 500 genérico nunca devuelve stack trace, SQL ni credenciales. No hay trazas de bodies, teléfonos ni secretos.

## Verificación

```bash
npm run build
TEST_DATABASE_URL=postgres://erp_test:secret@127.0.0.1:5432/retail_erp_test npm test
npm run format:check
```

Las pruebas no omiten integración silenciosamente: sin `TEST_DATABASE_URL`, ésta falla con un mensaje explícito. Cada escenario crea un esquema `ts_test_<UUID>`, inicia HTTP real sobre puerto efímero y elimina solo ese esquema y sus imágenes de prueba al terminar. Nunca usa la base runtime como sustituto. La cuenta de pruebas necesita CREATE SCHEMA; la base debe ser desechable.

La suite cubre dominio/overflow/hash/gobernanza/partida doble, migraciones nuevas/adoptadas/checksums, login/revocación, aislamiento y roles, costo promedio, replays/concurrencia, cajas y arqueo, anulaciones, pagos, dashboards redaccionados, diario/cierre, imágenes, privacidad pública, checkout, webhook, alertas y carreras POS/web. También verifica los SHA-256 de las cuatro migraciones anteriores (0001–0004) sin depender de prototipos retirados. La prueba `tests/ecosystem-e2e.test.ts` recorre el ciclo empresarial completo por HTTP y PostgreSQL reales; está incluida en `npm test`.

La consolidación se verifica con build, formato y la suite completa sobre PostgreSQL real. Las pruebas de compatibilidad previas confirmaron adopción SQLx, Argon2/JWT y replays entre implementaciones; su conservación no requiere mantener el prototipo en el repositorio. Los resultados reproducibles actuales se registran en [verificación integral](../docs/VERIFICACION-v2.md).

## Refinamiento de acceso y conexiones

El servidor HTTP usa keep-alive de 65 segundos, timeout de cabeceras de 66 segundos y timeout de recepción de petición de 30 segundos. Android/Desktop comparten un único pool OkHttp de cinco conexiones inactivas durante un máximo de 30 segundos; habilitan recuperación de conexión y consumen/cierran los cuerpos, también en errores. Los timeouts no sustituyen los UUID y cuerpos durables de operaciones idempotentes.

Las rutas `/accounting/global-dashboard`, `/accounting/journal`, `/accounting/periods`, `/accounting/adjustments` y `/accounting/periods/close` exigen la pantalla global `finanzas_globales` (incluye raíz y ECONOMISTA legado). La autorización también se valida en los triggers de ajustes y cierre. `/stores/{store}/dashboard` muestra el desglose completo a estos administradores y a colaboradores con el permiso `dashboard.finanzas_tienda` o la pantalla explícita `finanzas_tienda`. Los administradores sin finanzas mantienen respuestas estructurales sin importes, salvo operaciones autorizadas de catálogo/inventario, gastos y auditoría. Los importes siguen siendo centavos enteros seguros respaldados por BIGINT; los ajustes conservan `operation_id` y las fechas America/Lima.

`GET /api/v2/governance/status` requiere sesión. Ante SuperAdmin devuelve solo `{has_active_economista}`; el economista también recibe el objeto `economista` con `id`, `username`, `full_name` e `is_active`, o `null` si falta uno activo.

`GET /api/v2/users` exige la pantalla global `usuarios` o el permiso local `tienda.gestionar_usuarios`. Admite `q`, `store_id` UUID o `unassigned`, `system_role`, `is_active` y paginación. Incluye `is_root_admin`, `global_role_id`, `global_screens`, `has_google_linked`, `google_email` y asignaciones sin sueldos ni hashes. `/auth/me` devuelve `{ user, accessible_stores }` con los mismos datos de acceso y vinculación. Los gestores locales solo ven cuentas y asignaciones de su propia sucursal.

### Bloque 1: sesión y gobernanza

La sesión dura 604800 segundos por defecto (7 días); `JWT_TTL_SECONDS` admite hasta
2592000 segundos (30 días). Cada solicitud sigue verificando `is_active` y
`session_version` en PostgreSQL. Cambiar la contraseña o desactivar la cuenta revoca
sus tokens anteriores.

Los administradores generales y economistas confirman sus operaciones de escritura
mediante `POST /api/v2/auth/verify-elevation` con `{ "password": "…" }`. La respuesta
incluye `elevated_until` y `elevation_token`; este último se envía en
`X-Elevation-Token` durante exactamente 300 segundos. No sirve como token de sesión.
La contraseña propia se cambia en el endpoint habitual, que ya verifica la actual.

La migración aditiva `0004_governance_and_single_store.sql` conserva los historiales
y protege al último administrador o economista activo. Si existen varias
asignaciones activas para una cuenta, la migración se detiene con un mensaje de
conciliación: hay que desactivar las asignaciones adicionales antes de reintentar.
No elige ni elimina asignaciones automáticamente. Crear un colaborador con
`role_id` y contexto de sucursal crea la cuenta y su asignación en una transacción.
Para trasladarlo, primero desactiva su asignación anterior.

`GET /api/v2/admin/audit-feed` permite al administrador consultar ventas con sus
costos históricos, inventario, arqueos, gastos de caja, pagos al personal, pedidos web y cambios administrativos. Admite
`store_id`, `event_type`, `from`, `to`, `limit` y `offset`; las fechas usan días de
Lima, ambos extremos incluidos. Es estrictamente de lectura. Los economistas y
sus eventos de gestión no aparecen ante el administrador; gobernanza solo expone
si falta un economista activo para habilitar su creación inicial.


## Arquitectura v2.2

La nueva migración `0005_unified_admin_google_screens.sql` es aditiva. No modifica 0001–0004 y se verifica en ambos historiales de migración. Los cambios de contraseña, actividad, pantallas globales, rol global y vínculo Google revocan sesiones anteriores; editar las pantallas de un rol global revoca las sesiones de sus integrantes. Eliminar un rol deja a sus integrantes sin pantallas globales, evitando recuperar concesiones antiguas.

| Ruta | Acceso y cuerpo |
| --- | --- |
| `GET/POST /api/v2/global-roles` | Pantalla `usuarios` y `X-Elevation-Token`, incluso GET. POST `{ name, screens }`. |
| `PATCH/DELETE /api/v2/global-roles/{id}` | Mismo acceso. PATCH `{ name?, screens? }`. |
| `POST/PATCH /api/v2/users` / `/users/{id}` | `global_role_id` o `global_screens` para SUPER_ADMIN; son alternativas. `global_role_id: null` desvincula el rol. |
| `PATCH /api/v2/users/{id}/status` | `{ is_active }`; requiere elevación de cinco minutos para administradores. El raíz nunca puede desactivarse. |
| `POST /api/v2/auth/google/link` | Sesión propia y `{ id_token }`; sin elevación adicional. 409 si sub/correo ya están vinculados a otra cuenta. |
| `DELETE /api/v2/auth/google/link` | Desvinculación propia autenticada. |
| `DELETE /api/v2/users/{id}/google-link` | Pantalla `usuarios` y elevación; revoca el vínculo y sesiones del usuario. |
| `POST /api/v2/auth/google/login` | Público, `{ id_token }`; exige una cuenta activa ya vinculada por `sub`. Devuelve la misma sesión que login normal (604800 segundos por defecto). |
| `POST /api/v2/auth/google/recover-password` | Público, `{ id_token, new_password }`; contraseña mínima de ocho caracteres, hash Argon2id y revocación de sesiones. |
| `PATCH /api/v2/products/{id}/global-price` | Pantalla `sucursales` y elevación, `{ price_cents }`; acción opcional que reemplaza el precio en todas las sucursales configuradas, sin crear configuraciones nuevas. |

El cliente web `GOOGLE_CLIENT_ID` y el cliente Android opcional `GOOGLE_ANDROID_CLIENT_ID` sirven de configuración inicial. `GET /api/v2/auth/google/config` publica el estado y la audiencia habilitada. Un administrador con acceso a Usuarios puede consultar `GET /api/v2/settings/google` y guardar con elevación `PUT /api/v2/settings/google` (`enabled`, `client_id` y opcionalmente `android_client_id`). Esta configuración prevalece sobre el entorno. Sin Google habilitado el acceso por contraseña sigue funcionando. Se valida firma RS256 con el JWKS oficial de Google, audiencia, emisor, expiración y correo verificado. La vinculación y recuperación nunca crean usuarios ni buscan cuentas por correo. Al vincular o desvincular hay que renovar la sesión mediante login, porque cambia `session_version`. Las pruebas usan claves RSA de prueba y verifican firmas reales sin depender de una cuenta Google ni de Internet.

Los roles locales aceptan `screens` en creación/edición, independientemente de `permission_keys`: `pos`, `productos`, `inventario_catalogo`, `gastos`, `caja`, `personal`, `usuarios`, `roles`, `precios`, `dashboard`, `finanzas_tienda`, `pedidos_web`. Se aceptan también los alias históricos `inventario`, `catalogo_precios` y `compras`. Una pantalla habilita sus permisos de acceso; los permisos de acciones adicionales siguen configurándose en `permission_keys`.

`../scripts/start-lan.sh` inicia migraciones y bootstrap al arrancar el backend sin ejecutar semillas. Una base nueva contiene solo el Administrador General configurado en `.env`, sin sucursales, productos ni usuarios demo. Las bases existentes se conservan. La semilla de desarrollo solo se ejecuta manualmente con `npm run seed:demo`.


## Actualización v2.3: catálogo unificado y gastos

`0006_expenses_brand_and_unified_catalog.sql` añade marca, actividad del vínculo de producto por sucursal, gastos con comprobante y salidas de caja asociadas. Las migraciones 0001–0005 permanecen intactas y sus hashes están fijados en las pruebas. La migración conserva stock, costos, identidad y contraseña del administrador raíz; convierte las pantallas locales anteriores a sus nombres canónicos.

| Pantalla | Acciones concedidas |
| --- | --- |
| `inventario_catalogo` — Inventario y Catálogo | Consultar/crear/editar productos globales, configurar precios por sucursal, consultar inventario/kárdex y ajustar stock. Alias: `inventario`, `catalogo_precios`. |
| `gastos` — Gastos | `gastos.ver`, `gastos.registrar`, ingreso de compras y gastos de caja. Alias: `compras`. |

Los alias también se reconocen al resolver roles antiguos persistidos. El administrador con pantalla global `sucursales` puede administrar catálogo, inventario y gastos; sus escrituras requieren la elevación vigente de 300 segundos. `finanzas_globales` y `auditoria` permiten consultar gastos y comprobantes. Los colaboradores necesitan asignación activa y los permisos correspondientes. Los gestores locales no pueden conceder acciones que ellos mismos no tengan.

### Productos

`POST /api/v2/products` recibe `name`, `barcode` obligatorio (3–64 caracteres tras recortar espacios), `sku?` (por defecto el barcode), `internal_code?` (código interno independiente), `brand?`, `description?`, `category_id?`. Nombre se guarda como `name.trim().toUpperCase()`; descripción conserva espacios, mayúsculas y saltos de línea. El código de barras es único. `PATCH /api/v2/products/{id}` admite los mismos datos editables y `is_active`; omitir un campo lo conserva y `brand: null` o `internal_code: null` elimina el dato correspondiente. El barcode no puede borrarse ni dejarse corto.

`POST /api/v2/stores/{store}/products/full` acepta además:

```json
{
  "operation_id": "612fd069-b0ad-441e-8664-e39b94ada123",
  "name": "Café molido",
  "barcode": "7751234567890",
  "internal_code": "CAF-001",
  "brand": "Mi marca",
  "purchase_price_cents": 850,
  "sale_price_cents": 1200,
  "initial_stock": 10,
  "min_stock": 2,
  "is_available_web": true
}
```

El alta completa exige `operation_id`, costo, precio e inventario inicial. La sucursal puede dar de alta productos hasta 168 horas después de su creación, inclusive. `GET /api/v2/stores/{store}/products/setup` devuelve la hora del servidor y `within_initial_setup`. El escáner usa `products/lookup?barcode=...` y `products/next-barcode` bajo la misma ruta de sucursal. Con `master_product_id` se puede editar la identidad compartida con permiso global. El movimiento de apertura es `AJUSTE_POSITIVO` y el asiento debita Mercaderías (201) y acredita Capital de apertura (501). Un reintento idéntico de una operación confirmada funciona aun después del vencimiento.

En compras, `expenses/next-barcode` sigue disponible. `POST /api/v2/stores/{store}/expenses` acepta por ítem `product_id` y un nuevo `sale_price_cents` opcional, o bien `product` con `barcode`, `name`, `category_id` opcional y `image_base64` opcional (JPEG), además del precio de venta obligatorio. Ambos formatos exigen `quantity` y `unit_cost_cents`. La compra, el vínculo local, el movimiento y los asientos se confirman juntos.

`PATCH /api/v2/stores/{store}/products/{product}` y PUT conservan los campos omitidos. Para un producto vinculado se puede editar el precio, el mínimo y la visibilidad web en cualquier momento. `POST /api/v2/stores/{store}/inventory/adjust` y `inventory/adjustments` exigen `operation_id`, `product_id`, `quantity_delta` y `notes`. Fuera de la ventana de apertura, ni la edición local ni los ajustes de conteo pueden crear un vínculo de sucursal.

Catálogos internos y públicos incluyen `brand` y permiten buscar por ella con `q`. Los catálogos internos también buscan por `internal_code` y `barcode`. La tienda pública y el checkout solo muestran/aceptan vínculos activos y disponibles para web. Los catálogos públicos conservan la exclusión de costos privados.

### Gastos y comprobantes

`POST /api/v2/stores/{store}/expenses` acepta **application/json** o **multipart/form-data**. El archivo `receipt` es opcional y se envía mediante multipart. Los campos comunes son `operation_id`, `expense_type`, `description`, `payment_source` (`CAJA_CHICA` por defecto o `ADMINISTRACION`).

| Tipo | Campos específicos |
| --- | --- |
| `COMPRA_MERCADERIA` | `items`: arreglo JSON (texto JSON en multipart) de `{ "product_id": "UUID", "quantity": 2, "unit_cost_cents": 850 }`. Categoría fija `MERCADERIA`; descripción por defecto «Compra de mercadería». `total_cents` opcional, si se envía debe coincidir con los ítems. |
| `GASTO_OPERATIVO` | `category`, `description`, `total_cents` obligatorio mayor que cero. Categorías: `PASAJES`, `ENVIOS`, `LIMPIEZA`, `ALQUILER`, `AGUA`, `LUZ`, `SERVICIOS`, `OTROS`; se aceptan nombres en minúsculas/con acentos y se normalizan. |

Las compras activan/configuran los productos válidos, incrementan stock y costo promedio, registran sus ítems y movimientos, y debitan Mercaderías (201). Los gastos operativos debitan Gasto operativo (659). Ambos acreditan Efectivo (101) para `CAJA_CHICA` o Bancos administración (104) para `ADMINISTRACION`, siempre en la misma transacción del gasto.

Si el actor tiene una caja abierta propia y paga desde `CAJA_CHICA`, se vincula y bloquea esa caja, se verifica efectivo suficiente y se registra una sola `SALIDA` en `cash_movements`, también para compras. Sin caja propia abierta se permite el gasto con `cash_session_id: null`; no afecta cajas de otras personas ni cajas cerradas. El cierre resta `cash_expenses` históricos y los nuevos `cash_movements` una sola vez. Los reportes suman gastos operativos de caja en `petty_cash_expenses_cents` y los de administración en `administration_expenses_cents`; ambos reducen utilidad neta. Las compras incrementan inventario y solo afectan costo de ventas al vender.

`GET /api/v2/stores/{store}/expenses` pagina gastos con `items` y con los datos del comprobante (nulos si no se adjuntó uno), admite `from`, `to`, `limit`, `offset` y usa días de Lima (por defecto hoy). Auditoría incluye eventos `GASTO`. `GET /api/v2/receipts/{filename}` requiere sesión y permiso `gastos.ver` en la sucursal del comprobante; una sesión autenticada de otra sucursal no basta. No hay ruta estática pública.

Productos y comprobantes aceptan JPG, PNG y WebP de hasta **5 MiB (5 242 880 bytes)**; comprobantes también aceptan PDF. Se valida firma/MIME y se decodifican las imágenes antes de convertirlas a PNG sin metadatos. PDF exige encabezado y terminador coherentes, se entrega como adjunto con `nosniff` y CSP sandbox; no se interpreta en el servidor. Esta validación de formato no es un análisis antivirus. Nombres UUID generados por el servidor impiden usar rutas del cliente; los comprobantes viven en `UPLOAD_DIR/receipts/`. Los archivos se eliminan al fallar la transacción o repetir una operación. La huella idempotente incluye el contenido y MIME del comprobante: reintentar exige reenviar el mismo archivo.

### Ventas por vendedor

`GET /api/v2/stores/{store}/sales` filtra colaboradores (`system_role=NONE`) por su `user_id`, la columna de vendedor existente en este esquema, tanto en la consulta de filas como en el total paginado. Se aplica incluso si tienen finanzas de tienda. Auditoría y reportes autorizados del Administrador General conservan la vista completa.

### Verificación

La prueba de ciclo completo en `tests/branch-lifecycle-e2e.test.ts` usa el cliente HTTP y la validación de respuestas de `web-storefront`. Instala primero las dependencias de ambos módulos. Ejecuta la suite con una base de pruebas desechable.

```bash
cd backend-ts
npm run build
TEST_DATABASE_URL=postgres://usuario@127.0.0.1:5432/base_desechable npm test
```

La suite usa HTTP y PostgreSQL reales, sin omitir integración. Incluye actualización desde 0005 con datos, protección del raíz, alias de pantallas, códigos obligatorios/marcas, reintentos concurrentes, venta inmediata, activación de vínculos, asientos balanceados, conciliación de caja/reportes, permisos de comprobantes, JPG/PNG/WebP/PDF, límite exacto de 5 MiB y rollback sin archivos ni efectos parciales.

### Contrato v2.4

La migración `0007_product_code_customer_sale_and_expense_cart.sql` copia el detalle anterior de gastos a `items_json` e inicializa `internal_code` de los productos existentes con su SKU. A los registros antiguos cuyo barcode era nulo les asigna un identificador único con prefijo `LEGACY-`.

`POST /api/v2/stores/{store}/sales` acepta `customer_type` con valor predeterminado `RAPIDA`, además de `customer_name`, `customer_doc` y `customer_address`. `PERSONA` requiere nombre y admite DNI o CE opcional. `EMPRESA` requiere razón social y un RUC de 11 dígitos. El listado y `GET /api/v2/stores/{store}/sales/{sale}` devuelven los datos de cliente y un arreglo `items`, incluso si el registro histórico no tiene líneas. Los vendedores solo acceden a sus propias ventas.

La subida de imagen de producto admite `image` o `file` mediante multipart y mantiene la subida directa para los clientes existentes. Los errores de validación devuelven JSON en español. Un archivo multipart que excede 5 242 880 bytes recibe 413. Si una foto de producto crece por encima del límite al convertirla a PNG, el servidor reduce sus dimensiones conservando la proporción.

### Integración entre sucursales y clientes

La migración `0009_relative_product_images.sql` quita el origen HTTP o HTTPS de las fotos antiguas que apuntan a archivos gestionados por el sistema. Una ruta desconocida detiene la migración para preservar el dato. Las fotos quedan en `/uploads/products/{uuid}.png` y los comprobantes en `/uploads/receipts/{uuid}.png` o `.pdf`. Las aplicaciones resuelven los endpoints de descarga contra el servidor configurado. Los comprobantes requieren permiso en la sucursal de origen.

Para el punto de venta, `GET /api/v2/stores/{store}/products?for_sale=true` filtra los productos activos con vínculo activo y stock positivo antes de paginar. El servidor vuelve a validar existencias y precio dentro de la transacción de venta. En web se descuenta el inventario y se contabiliza la venta al confirmar el pago. La entrega comprueba la venta y la salida de cada artículo en el Kardex de esa sucursal sin duplicar el descuento.

`GET /api/v2/auth/google/config` conserva `enabled` y añade `googleEnabled` y `reason`. Si falta el identificador en la configuración efectiva devuelve `missing_client_id`. Si el administrador deshabilitó Google devuelve `disabled_by_admin`. Los ajustes guardados desde Perfil prevalecen sobre las variables de entorno.

## Marcas, alias y exportaciones de inventario

La migración aditiva `0010_brands_and_product_aliases.sql` reúne las marcas anteriores sin distinguir mayúsculas y mantiene la columna de texto para clientes previos. `brand_id` y `search_aliases` pertenecen al producto maestro. Para quitar la marca envía `brand_id: null`. Para vaciar los alias envía `search_aliases: []`. La búsqueda pública por `q` se resuelve en SQL sin devolver los alias.

- En `/api/v2/categories` y `/api/v2/brands` se puede listar y crear. Cada recurso admite GET, PATCH y DELETE por identificador. El borrado desvincula los productos en la misma transacción.
- `PATCH /api/v2/{categories|brands}/{id}/products` recibe `{"product_ids":["..."],"assign":true}`. Con `false` quita los vínculos de ese grupo. La operación acepta hasta 1000 identificadores y comprueba su pertenencia a la sucursal cuando hay contexto local.
- `POST /api/v2/brands/{id}/logo` acepta una imagen en el campo multipart `image` o en el cuerpo binario. DELETE retira el logo. Solo se sirven públicamente rutas de logos vigentes.
- `GET /api/v2/branches/{branchId}/products/export?format=xlsx|pdf` requiere autorización para productos o inventario de la sucursal. Los filtros opcionales son `q` y `status` (`ALL`, `EN_STOCK`, `STOCK_BAJO` o `SIN_STOCK`). El costo y la valorización se calculan para la cuenta raíz o los permisos financieros o de ingreso de compras. Los archivos usan la zona horaria de Lima y se generan en memoria.
