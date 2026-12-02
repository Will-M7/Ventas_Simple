# Clientes internos ERP v2 — Android y Desktop

Los dos clientes internos consumen el contrato TypeScript/Express/PostgreSQL de `backend-ts/` bajo `/api/v2/`. Configura en el login la raíz del servidor, por ejemplo `http://192.168.1.20:3001/` o `https://erp.example/`. Una IP sin puerto usa `3001`. El emulador Android puede usar `http://10.0.2.2:3001/`. La prueba de conexión consulta `/health`; no guarda credenciales ni cambia el servidor hasta ingresar.

## Código compartido

`app/erp/src/main/kotlin/com/example/sistema_tienda/erp/` contiene dominio, sesión, transporte, permisos, estado de venta y pantallas Compose. Android y Desktop compilan exactamente estas fuentes JVM compatibles; los source sets se registran en sus respectivos Gradle. El proyecto KMP y sus destinos iOS/Web permanecen disponibles, sin migrar esos clientes al ERP.

- `Domain.kt`: UUIDs, importes `Long`, parser decimal sin redondeo, permisos y borradores.
- `ErpClient.kt`: pool OkHttp por proceso, snapshots de sesión/tienda, errores `{error:{code,message}}`, imágenes privadas y solicitudes persistidas.
- `PosScreen.kt`: carrito, cinco medios de pago, caja propia, vuelto entero y recuperación de ventas.
- `Workspace.kt`: navegación por permisos, listados, filtros, dashboards y acciones de los módulos.
- `Forms.kt`: formularios tipados, selectores de referencias, constructor de roles y líneas de compra/asiento.
- Android conserva `ApiFactory`, `StoreApi`, `AppContainer` único y un ImageLoader Coil con el mismo cliente autenticado. `BarcodeScanner.kt` conserva íntegros algoritmo, ROI y logging acotado.
- Desktop usa un `AppContainer` único y descarga bytes autenticados antes de decodificar imágenes. Admite lector USB como entrada de código.

## Sesión y sucursales

El login usa `auth/login`. Los identificadores son cadenas UUID. El backend devuelve tiendas con `id`, `code`, `name`, `role_id`, `role_name`, `permissions`; el modelo también admite los alias `store_id`, `store_code`, `store_name`. Se conserva `expires_in`; la revocación/expiración efectiva la valida el servidor en cada llamada.

`NONE` con una tienda se selecciona automáticamente. Los usuarios con varias tiendas y los roles de sistema pasan por el selector. Sin asignación se informa explícitamente. El botón superior cambia de sucursal y recrea el estado de las pantallas, cancelando sus consultas y eliminando resultados en memoria. Los borradores persistidos se conservan por tienda. El selector de roles de sistema vuelve a consultar las sucursales activas, incluyendo las recién creadas. Los cambios de asignaciones/permisos de colaboradores se obtienen al ingresar de nuevo; el servidor aplica sus permisos actuales en cada petición aunque un menú de una sesión anterior siga visible.

Toda llamada privada adjunta Bearer y, cuando existe, `X-Store-Id`. Las rutas de tienda se construyen con ese mismo identificador. La descarga de imagen siempre usa `products/{id}/image`; no se publica ni se usa una ruta estática de uploads. Coil no mantiene caché de imágenes privadas entre sesiones. El interceptor no envía credenciales a hosts externos ni sigue redirecciones.

Un contador de generación protege contra `401` tardíos de logins anteriores, incluso si dos logins reciben el mismo token. Las respuestas exitosas de una tienda anterior tampoco se aceptan como datos de la tienda actual.

## Operación

Las pestañas y acciones dependen de `PermissionChecker`, nunca de nombres de roles locales. `SUPER_ADMIN` tiene las 22 capacidades operativas/administrativas y lectura del diario; ajustes/cierres manuales son exclusivos del economista. `ECONOMISTA` recibe lectura operativa/global, dashboards, diario, ajustes y períodos; no vende, anula ni crea roles.

- **POS y ventas:** catálogo buscable y paginado, código exacto por escáner, carrito persistido, EFECTIVO/YAPE_PLIN/TARJETA/TRANSFERENCIA/MIXTO. Efectivo y mixto requieren la caja propia abierta; un acceso directo lleva a abrirla. El componente mixto se valida entre cero y el total. El vuelto se calcula en centavos y no se envía como precio al backend. Ventas admite fechas y anulación autorizada.
- **Cajas:** apertura, cajas activas propias y las visibles por historial, gastos, cierre con efectivo declarado y resultado del arqueo. El esperado/diferencia definitivos son los devueltos al cerrar; el valor almacenado de una caja abierta no sustituye ese cálculo. Solo el dueño o el superadministrador ve las acciones sobre una caja ajena.
- **Catálogo:** productos configurados/no configurados, alta/edición global, categoría, actividad, precio/stock mínimo/visibilidad web locales. El alta guarda primero el producto y abre la subida de imagen si tiene permiso; la imagen tiene un reintento independiente de hasta 5 MiB JPEG/PNG/WebP. Editar precio no modifica existencias ni costo.
- **Inventario:** compra con varias líneas y costo unitario exacto, ajustes con motivo, Kardex paginado con fechas/producto/movimiento. Compras y ajustes conservan su UUID de operación para reintentar.
- **Pedidos web:** estado, búsqueda y paginación, expiración de vencidos, cancelación pendiente y avance a listo/entregado. La confirmación manual exige permiso de vender, referencia externa y medio digital, y conserva `operation_id`. Un pedido pagado se cancela anulando su venta vinculada, no cambiando arbitrariamente el estado.
- **Administración:** alta/edición de sucursales, primer economista por superadministrador (el backend valida la excepción), usuarios/estado/reset, asignaciones con overrides anulables y roles con checkboxes del catálogo real de 22 permisos. Un administrador local solo puede marcar permisos que posee. Retirar un rol respeta la eliminación/desactivación decidida por la API.
- **Personal:** sueldo/frecuencia efectivos, registro de pago con UUID y componente mixto, historial por fechas.
- **Dashboard:** operativo y financiero según permisos, consolidado por sucursal con resultado, inventario actual y arqueos. El libro diario muestra líneas; el economista puede crear asientos de varias líneas con debe/haber balanceado y cerrar períodos de tienda o globales. El cierre advierte su efecto antes de confirmar.

Los permisos de lectura necesarios para un flujo también deben concederse al rol: por ejemplo, POS necesita `productos.ver` para elegir productos, y descubrir caja activa requiere `caja.abrir_cerrar` o `caja.ver_historial`. Los selectores respetan los endpoints y permisos del servidor; si no puede leer un catálogo, un administrador puede facilitar una referencia existente. No se amplía autorización desde el cliente.

Los importes se introducen como `15.50` o `15,50`, sin separadores de miles y con hasta dos decimales. Se rechazan desbordamientos de `Long` y precisión adicional. Las fechas corresponden a Lima; sin filtros la API usa el día comercial actual. Los listados paginados muestran 30 registros por página.

## Persistencia y resultados inciertos

Antes de enviar una venta se guarda sincrónicamente el UUID y **todo el cuerpo inmutable**, incluyendo medio, caja, efectivo mixto e ítems. La clave se deriva de `(serverUrl, userId, storeId)`. Ante timeout, desconexión, 401, 409 o 5xx el carrito permanece bloqueado; reintentar envía exactamente el cuerpo guardado. No se genera otra venta. Un éxito solo limpia el borrador cuando la escritura local confirma su persistencia. Errores definitivos 400/403/422 permiten corregir datos. Un borrador dañado bloquea la venta y pide conciliación, sin reemplazarlo silenciosamente.

La conciliación manual exige verificar en Ventas el identificador de operación antes de descartar un borrador confirmado. Compras, ajustes, pagos y confirmación web también guardan cuerpo y UUID. Las escrituras sin idempotencia de backend no se reenvían automáticamente después de incertidumbre: se revisa el listado y el operador confirma expresamente que no se aplicaron para desbloquear el formulario.

Android usa `store_session` con `MODE_PRIVATE` y `commit()`, excluido de cloud backup y transferencia por ambos archivos XML, además de `allowBackup=false`. Desktop usa archivos privados en `~/.sistematienda/v2/`, permisos 0700/0600 donde están disponibles y reemplazo atómico tras sincronizar el archivo. Cerrar sesión o cambiar servidor no borra borradores. Los datos anteriores de API v1 no se reinterpretan como UUIDs ni se envían al backend v2; se requiere ingresar al servidor nuevo.

## Compilación y pruebas

Desde `mobile/`, con JDK 21 y Android SDK 36 instalados:

```bash
./gradlew :app:androidApp:assembleDebug --no-configuration-cache
./gradlew :app:androidApp:testDebugUnitTest --no-configuration-cache
./gradlew :app:desktopApp:compileKotlin --no-configuration-cache
```

APK: `app/androidApp/build/outputs/apk/debug/androidApp-debug.apk`.

Ejecutar Desktop: `./gradlew :app:desktopApp:run --no-configuration-cache`.

Las pruebas Android ejercitan el mismo dominio/transporte usado por Desktop: 10 000 valores `Long` aleatorios más extremos, overflow/entrada inválida, permisos por rol y tienda, persistencia previa al envío, aislamiento/recreación/borrador dañado, formas de pago y contratos HTTP con MockWebServer, imágenes privadas, invalidación actual y tardía, y cambio de tienda durante una petición. No requieren un backend ni una base reales.

Para aceptación en un entorno de pruebas: ingresar como cada rol; cambiar de tienda con un carrito; abrir caja; comprar existencias; vender mixto; cortar la red al confirmar y reintentar; verificar una sola venta; anular; cerrar con diferencia; gestionar un pedido web y comprobar el diario/cierre. Las verificaciones automatizadas de este cambio cubren compilación y pruebas de dominio/transporte; no sustituyen esa aceptación visual con dispositivos y servidor desplegado.
