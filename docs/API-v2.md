# Contrato HTTP interno v2

Contrato vigente de `backend-ts/`, consumido por `mobile/`. Los cuerpos se verifican en `backend-ts/src/routes/`; el canal público y sus pagos están documentados en [backend](../backend-ts/README.md#canal-público-apipublicv1).

## Autenticación y selección de tienda

Todas las rutas `/api/v2/*` requieren `Authorization: Bearer <token>`, salvo `POST /api/v2/auth/login`.

```http
POST /api/v2/auth/login
Content-Type: application/json

{"username":"admin","password":"<contraseña configurada>"}
```

La respuesta contiene `token`, `token_type`, `expires_in`, `user` y `accessible_stores[]` con rol local y `permissions[]`. Nunca devuelve `password_hash`. El JWT contiene `sub`, `session_version`, `system_role`, `iat`, `exp`, `iss`, `aud`; utiliza HS256. La autorización usa el rol actual de la base, no el rol declarado por el token. Cada petición comprueba actividad y versión de sesión en PostgreSQL. Cada escritura vuelve a comprobarlas dentro de su transacción.

`POST /api/v2/auth/change-password` acepta `current_password` y `new_password`. Devuelve una sesión nueva. El trigger incrementa `session_version` exactamente una vez y los tokens anteriores dejan de funcionar. Reset y desactivación también revocan sesiones. Argon2id se ejecuta en hilos bloqueantes con un límite de concurrencia; contraseñas de 12 caracteres como mínimo y hasta 1024 bytes.

Para rutas `/api/v2/stores/{store_id}/...`, el UUID de la ruta define la tienda. Si además se envía `X-Store-Id`, debe coincidir; de lo contrario, 400. Un colaborador sin asignación/rol activo recibe 403. En las rutas globales de catálogo/usuarios, los colaboradores `NONE` deben enviar `X-Store-Id` para resolver el permiso local que autoriza su consulta o escritura. Los roles de sistema pueden operar globalmente sin ese header.

## Matriz de autorización

| Actor | Acceso |
|---|---|
| `SUPER_ADMIN` | Capacidades operativas y administrativas, sucursales y lectura contable. No crea ajustes contables manuales ni cierra períodos; no modifica economistas. |
| `ECONOMISTA` | Lectura global de productos, inventario/Kardex, personal, historial de cajas, dashboards y contabilidad. Crea economistas, ajustes contables manuales y cierres. No vende, anula ventas ni administra roles operativos. |
| `NONE` | Permisos de su asignación y rol activos, resueltos por tienda en cada petición. |

`POST /governance/economistas` permite al superadministrador crear el **primer** economista si no existe ninguno activo. Posteriormente solo un economista crea otro. La excepción se serializa en API y SQL; no existe un header ni variable que salte la gobernanza. La identidad, rol y actividad del economista siguen protegidos, y solo él cambia su contraseña desde la ruta propia.

El último superadministrador activo no puede desactivarse ni eliminarse. Un administrador local no puede conceder permisos que no posee ni asignar un rol con capacidades superiores. La gestión local de cuentas globales compartidas con otras tiendas se reserva al superadministrador; los gestores locales solo resetean/desactivan colaboradores exclusivos de su tienda.

## Rutas

Todos los caminos de esta tabla se prefijan con `/api/v2`.

| Método y ruta | Autorización / comportamiento |
|---|---|
| `POST /auth/login`, `POST /auth/change-password` | Login / contraseña propia |
| `POST /governance/economistas` | Primer economista por superadministrador; después, economista |
| `GET /stores` | Tiendas accesibles; superadministrador también ve inactivas |
| `POST /stores`, `PATCH /stores/{store_id}` | Solo superadministrador |
| `GET /permissions` | Catálogo fijo de 22 permisos; cualquier usuario autenticado |
| `GET, POST /stores/{store_id}/roles` | `tienda.gestionar_roles` |
| `PATCH, DELETE /stores/{store_id}/roles/{role_id}` | Mismo permiso; DELETE desactiva un rol con asignaciones y borra uno sin uso |
| `GET, POST /users` | `tienda.gestionar_usuarios`; colaboradores limitados por `X-Store-Id` |
| `PATCH /users/{user_id}/status`, `POST /users/{user_id}/reset-password` | Mismo permiso; protege economistas y último superadministrador |
| `GET /stores/{store_id}/staff` | `personal.ver` o `tienda.gestionar_usuarios` |
| `POST /stores/{store_id}/assignments`, `PATCH /stores/{store_id}/assignments/{assignment_id}` | `tienda.gestionar_usuarios` |
| `GET /categories`, `GET /products` | `productos.ver` |
| `POST /categories`, `POST /products` | `productos.crear` |
| `PATCH /products/{product_id}`, `POST /products/{product_id}/image` | `productos.editar_global` |
| `GET /products/{product_id}/image` | Descarga privada con `productos.ver` |
| `GET /stores/{store_id}/products` | `productos.ver`; incluye catálogo no configurado con `is_configured=false` |
| `PUT /stores/{store_id}/products/{product_id}` | `tienda.gestionar_precios`; nunca cambia stock o costo |
| `POST /stores/{store_id}/inventory/purchases` | `inventario.ingresar_compra` |
| `POST /stores/{store_id}/inventory/adjustments` | `inventario.ajustar` |
| `GET /stores/{store_id}/inventory/kardex` | `inventario.ver_kardex` |
| `POST /stores/{store_id}/cash-sessions/open` | `caja.abrir_cerrar` |
| `GET /stores/{store_id}/cash-sessions/active` | Caja propia; con `caja.ver_historial`, también todas las abiertas |
| `POST /stores/{store_id}/cash-sessions/{session_id}/expenses` | `caja.registrar_gasto` |
| `POST /stores/{store_id}/cash-sessions/{session_id}/close` | `caja.abrir_cerrar` |
| `GET /stores/{store_id}/cash-sessions` | `caja.ver_historial` |
| `POST /stores/{store_id}/sales` | `pos.vender` |
| `GET /stores/{store_id}/sales` | Permiso de vender, anular o dashboard de tienda |
| `POST /stores/{store_id}/sales/{sale_id}/void` | `pos.anular_venta`; nunca economista |
| `GET, POST /stores/{store_id}/staff-payments` | `personal.ver` / `personal.registrar_pago` |
| `GET /stores/{store_id}/dashboard` | Dashboard operativo o financiero; solo el financiero recibe costos, gastos y rentabilidad |
| `GET /accounting/global-dashboard` | `dashboard.consolidado_global` o economista |
| `GET /accounting/journal` | Superadministrador o economista |
| `POST /accounting/adjustments` | Solo economista |
| `GET /accounting/periods`, `POST /accounting/periods/close` | Solo economista |

## Cuerpos de solicitud y consultas

Las escrituras JSON rechazan campos desconocidos, fracciones monetarias, UUID inválidos, cantidades no positivas e importes fuera de los enteros seguros de JavaScript (±9 007 199 254 740 991). Los textos requeridos no pueden estar vacíos. Las listas paginadas devuelven `{items,total,limit,offset}`; `limit` es 1..200 (50 por defecto), `offset` 0..1000000. Productos admite `q` sobre SKU/barcode/nombre, `category_id`, `is_active`. Kardex admite `product_id`, `movement_type`; diario, `store_id`, `source_type`.

`from` y `to` son días inclusivos `YYYY-MM-DD` de Lima. Internamente se consulta `[inicio, día_siguiente_a_to)`. Sin fechas se usa el día comercial actual. Con solo `to`, `from` empieza en 1970-01-01. Rangos invertidos y fechas inexistentes devuelven 400.

```json
// POST /stores
{"code":"T001","name":"Sucursal Centro","receipt_series":"B001","address":"...","phone":"...","config":{}}
// POST /stores/{store_id}/roles
{"name":"Cajero","default_pay_amount_cents":10000,"pay_frequency":"DIARIO","permission_keys":["pos.vender","caja.abrir_cerrar","productos.ver"]}
// POST /users (ECONOMISTA se crea solo desde gobernanza)
{"username":"cajero1","full_name":"Colaborador","password":"<mínimo 12 caracteres>","system_role":"NONE"}
// POST /stores/{store_id}/assignments
{"user_id":"<uuid>","role_id":"<uuid>","custom_pay_amount_cents":null,"pay_frequency":null}
// POST /products
{"sku":"SKU-01","barcode":"7500000000001","name":"Producto","description":"...","category_id":"<uuid>"}
// PUT /stores/{store_id}/products/{product_id}
{"sale_price_cents":1550,"min_stock":2,"is_available_web":true}
// POST /stores/{store_id}/inventory/purchases
{"operation_id":"<uuid>","items":[{"product_id":"<uuid>","quantity":10,"unit_cost_cents":800}],"notes":"Factura proveedor"}
// POST /stores/{store_id}/inventory/adjustments
{"operation_id":"<uuid>","product_id":"<uuid>","quantity_delta":-1,"notes":"Merma verificada"}
// POST /stores/{store_id}/cash-sessions/open
{"opening_amount_cents":10000}
// POST /stores/{store_id}/cash-sessions/{session_id}/expenses
{"amount_cents":300,"category":"Movilidad","description":"Envío"}
// POST /stores/{store_id}/cash-sessions/{session_id}/close
{"declared_cash_cents":12700}
// POST /stores/{store_id}/sales
{"operation_id":"<uuid>","payment_method":"MIXTO","cash_session_id":"<uuid>","cash_amount_cents":500,"items":[{"product_id":"<uuid>","quantity":2}]}
// POST /stores/{store_id}/sales/{sale_id}/void (también admite cuerpo vacío)
{"notes":"Devolución del cliente"}
// POST /stores/{store_id}/staff-payments
{"operation_id":"<uuid>","user_id":"<uuid>","amount_cents":10000,"period_label":"Semana 1","payment_method":"TRANSFERENCIA","notes":"Pago fijo"}
// POST /accounting/adjustments (operation_id opcional)
{"operation_id":"<uuid>","store_id":"<uuid>","entry_date":"2026-12-02","description":"Regularización","lines":[{"account_code":"101","account_name":"Caja","debit_cents":100},{"account_code":"104","account_name":"Bancos","credit_cents":100}]}
// POST /accounting/periods/close (store_id=null cierra globalmente)
{"store_id":"<uuid>","year_month":"2026-12"}
```

Los comentarios de estos ejemplos sirven como etiquetas; cada petición lleva un único objeto JSON sin comentarios. PATCH acepta los campos editables presentes. `null` en dirección, teléfono, descripción, barcode, categoría u overrides de asignación elimina ese valor; omitir el campo lo conserva. Estado de usuario usa `{is_active: false}`; reset usa `{new_password: "..."}`; cambio propio usa `{current_password: "...", new_password: "..."}`.

