# Clientes internos v2.3 — Android y Desktop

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

El colaborador entra directamente en su única sucursal activa. Sin asignación ve «Usuario no asignado». El Administrador General entra a sus pantallas globales; las cuentas ECONOMISTA anteriores conservan acceso a Finanzas Globales. Los cambios de permisos se aplican en el servidor en cada petición; la lista de sucursales de la sesión se obtiene al iniciar sesión.

Toda llamada privada adjunta Bearer y, cuando existe, `X-Store-Id`. Las rutas de tienda se construyen con ese mismo identificador. La descarga de imagen siempre usa `products/{id}/image`; no se publica ni se usa una ruta estática de uploads. Coil no mantiene caché de imágenes privadas entre sesiones. El interceptor no envía credenciales a hosts externos ni sigue redirecciones.

Un contador de generación protege contra `401` tardíos de logins anteriores, incluso si dos logins reciben el mismo token. Las respuestas exitosas de una tienda anterior tampoco se aceptan como datos de la tienda actual.

## Operación

Las pantallas y acciones dependen de `PermissionChecker`, las pantallas globales recibidas y los permisos de la sucursal. `SUPER_ADMIN` con `finanzas_globales` y el Administrador Principal tienen acceso al consolidado, diario, ajustes, cierres y desglose financiero por sucursal. `is_root_admin` identifica la cuenta protegida: la interfaz oculta su desactivación y cambios de funciones. Los administradores mantienen separados los permisos de gestión y las operaciones de POS/caja. Las cuentas `ECONOMISTA` anteriores se presentan como Administrador General con Finanzas.

- **POS y ventas:** catálogo buscable y paginado, código exacto por escáner, carrito persistido, EFECTIVO/YAPE_PLIN/TARJETA/TRANSFERENCIA/MIXTO. Efectivo y mixto requieren la caja propia abierta; la tarjeta de inicio de turno permite abrirla sin salir de POS. El componente mixto se valida entre cero y el total. El vuelto se calcula en centavos y no se envía como precio al backend. Ventas admite fechas y anulación autorizada.
- **Cajas:** apertura, cajas activas propias y las visibles por historial, gastos, cierre con efectivo declarado y resultado del arqueo. El esperado/diferencia definitivos son los devueltos al cerrar; el valor almacenado de una caja abierta no sustituye ese cálculo. Solo el dueño o el superadministrador ve las acciones sobre una caja ajena.
- **Catálogo** muestra los productos vinculados a la sucursal. El escáner consulta la identidad compartida y permite registrar inventario de apertura durante los primeros siete días. El stock, el precio de venta, el costo, el mínimo y la visibilidad web pertenecen a cada sucursal. La foto es global.
- **Inventario:** compra con varias líneas y costo unitario exacto, ajustes con motivo, Kardex paginado con fechas/producto/movimiento. Compras y ajustes conservan su UUID de operación para reintentar.
- **Pedidos web:** estado, búsqueda y paginación, expiración de vencidos, cancelación pendiente y avance a listo/entregado. La confirmación manual exige permiso de vender, referencia externa y medio digital, y conserva `operation_id`. Un pedido pagado se cancela anulando su venta vinculada, no cambiando arbitrariamente el estado.
- **Administración:** alta/edición de sucursales, primer economista por superadministrador (el backend valida la excepción), usuarios/estado/reset, asignaciones con overrides anulables y roles con casillas para ocho pantallas del sistema. Un administrador local solo puede marcar permisos que posee. Retirar un rol respeta la eliminación/desactivación decidida por la API.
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

## Navegación inferior y directorio global

Android y Desktop comparten una barra inferior Material 3. El Administrador Principal tiene Sucursales, Usuarios, Finanzas Globales, Auditoría y Perfil. Cada administrador adicional recibe únicamente sus pantallas globales asignadas, más Perfil. Los roles globales se crean y editan desde Usuarios; su consulta también requiere la confirmación de cinco minutos que establece el servidor.

Las once pantallas de sucursal son Ventas (POS), Historial de Ventas, Pedidos Web, Caja y Gastos, Inventario, Compras, Kardex, Catálogo y Precios, Finanzas de Tienda, Personal y Pagos, y Perfil. Se muestran como destinos independientes. Hasta cuatro pantallas totales se muestran directamente; desde cinco, la barra contiene las tres primeras, Más y Perfil. Más abre una cuadrícula con los otros destinos, sin mezclar sus contenidos ni duplicar Perfil. Sin sucursal se mantiene el bloqueo operativo, con acceso al perfil.

Los detalles administrativos abren contexto de sucursal explícito; no son una pantalla previa obligatoria al login. Volver al ámbito global borra ese contexto de la sesión activa. Los borradores siguen aislados por servidor/usuario/tienda.

## Recuperación HTTP

`HttpPool` es compartido por ApiFactory, ErpClient, DesktopApi y descargas privadas. Usa `ConnectionPool(5, 30, TimeUnit.SECONDS)` y `retryOnConnectionFailure(true)`, antes del keep-alive de 65 segundos de Node. Las respuestas se consumen y cierran con `use`. Login y lecturas pueden recuperar conexiones cerradas; las escrituras con UUID durable conservan cuerpo/referencia. Las mutaciones sin idempotencia se marcan `isOneShot` para impedir que una recuperación de transporte las duplique automáticamente. Un resultado incierto conserva las reglas de conciliación ya existentes.

Las pruebas verifican las cinco pantallas del raíz, restricciones de roles globales, las diez pantallas locales y los límites de cuatro/cinco destinos, contraseña de ocho caracteres, contratos de Google, conservación de permisos parciales al editar roles y recuperación de conexiones. La compilación no sustituye un ensayo con lectores, impresoras y huella en dispositivos físicos.

## Paso 2 · Organización operativa y UX

La interfaz usa superficies neutras con bordes, jerarquía tipográfica Material 3, controles táctiles de al menos 48 dp y color semántico reservado a estados. No se incorporaron logos ni branding comercial. En listados las acciones son secundarias; el formulario o detalle concentra su acción principal. Anulaciones, desactivaciones, retiros de roles y cierres muestran impacto y una segunda confirmación explícita antes de enviar. Los roles se editan seleccionando pantallas independientes. Las acciones existentes conservan sus permisos y los accesos parciales anteriores no se amplían al cambiar solo el nombre del rol.

POS mantiene búsqueda con debounce, filtro de categorías y escaneo de coincidencia exacta. En móvil el resumen y cobro permanecen en una barra inferior sobre la navegación; en Desktop ancho, catálogo y carrito se separan en paneles. Cantidades, recibido/vuelto, medios y UUID durable conservan las reglas de dinero existentes. El acceso al historial es secundario; los usuarios autorizados pueden abrir el detalle y solicitar la anulación con confirmación.

Pedidos Web abre en Pagados / Por preparar y sigue con Listos, Pendientes, Entregados e Historial (combina vencidos/anulados con paginación). El detalle ofrece el siguiente paso válido y la confirmación manual solo aparece con permiso de venta. Inventario, Compras y Kardex tienen pantallas separadas. Inventario muestra nombre, precio, cantidad y detalles; los ajustes manuales mantienen su motivo y referencia de operación.

Sucursales y Usuarios tienen listado y detalle lateral en Desktop ancho, y navegación vertical en móvil. El detalle de sucursal distingue Roles, Usuarios, Productos y Stock, y Finanzas propias, respetando los accesos globales. Finanzas muestra KPIs globales y comparativas por sucursal con estado de ganancia/pérdida.

### Límite del contrato actual de caja

La API de caja abierta entrega fondo inicial y un campo esperado almacenado, pero **no expone lista ni total de gastos de un turno, ni un esperado recalculado en tiempo real**. Para no cambiar el backend ni mostrar un saldo falso, la vista muestra apertura e ingresos consultables por ventas, y marca los gastos registrados desde esta pantalla como información parcial. Actualizar vuelve a consultar ventas; no es un flujo de eventos en tiempo real. La consulta tiene un límite defensivo: si no se puede completar el resumen, se informa y no se presenta un subtotal como total.

El arqueo oficial llega al cerrar: esperado, declarado y diferencia exacta. Se presenta como cuadra/sobrante/faltante. Para completar el resumen en tiempo real y recuperar gastos anteriores/de otros dispositivos se necesita ampliar el contrato del backend en una fase autorizada. Igualmente, el listado de ventas actual no entrega sus líneas de productos: el detalle presenta los campos del comprobante disponibles, sin inventar líneas.

Los componentes de escaneo, HID, comprobantes, impresión y elevación conservan su implementación. Los importes permanecen en `Long` y los borradores conservan sus referencias para reintentar sin duplicar operaciones.

### Bloque 1: acceso persistente y administración

Android guarda la sesión completa y su vencimiento absoluto en las preferencias
privadas `store_session`, excluidas del respaldo y la transferencia. Cerrar la app
conserva el acceso hasta su vencimiento; cerrar sesión, cambiar de servidor o
recibir una respuesta de sesión revocada lo borra. Los colaboradores ingresan a su
única sucursal; sin asignación ven «Usuario no asignado».

El administrador dispone de las pantallas globales asignadas y Perfil; el principal incluye también Finanzas Globales. Las sucursales
agrupan roles por pantallas, colaboradores y productos con precio y ajuste de
stock. La auditoría es de lectura y conserva importes en centavos.

Las escrituras de cuentas supremas solicitan confirmación durante cinco minutos.
Android permite activar la huella desde Perfil: una clave de AndroidKeyStore exige
biometría fuerte en cada uso para cifrar o descifrar la credencial. La credencial
cifrada queda ligada a la cuenta y al servidor. Se elimina al cerrar sesión o
cambiar la contraseña. Si cambia el registro biométrico, falla la huella o se usa
Desktop, se confirma con contraseña. El token temporal nunca se guarda en disco.
La validación física del sensor requiere un teléfono Android con huella registrada.

### Bloque 2: lectores físicos y comprobantes

En **Ventas (POS)** el selector junto al título permite probar el lector USB o Bluetooth en modo teclado. El dispositivo debe enviar Enter o Tab tras el código. Se reconocen ráfagas con pausas de hasta 60 ms y un promedio máximo de 35 ms entre caracteres. Si pasas a una entrada manual, vuelve a tocar la zona del lector para recuperar el foco. Cada lectura busca una coincidencia exacta de código de barras, código interno o SKU y comprueba el stock local, incluidas las unidades del carrito.

Al cobrar, se archiva el detalle confirmado por el servidor antes de limpiar el
borrador. Si falla el guardado local, se conserva la operación pendiente para
reintentar con la misma referencia. La reimpresión nunca repite ni anula una venta.
Los comprobantes muestran sucursal, dirección/teléfono registrados, correlativo,
hora de Lima, productos, total y desglose del pago mixto en centavos exactos.

- **Android:** selecciona una impresora Bluetooth clásica emparejada que admita
  ESC/POS por SPP. Se recuerda la última selección. Los permisos de dispositivos
  cercanos se solicitan al imprimir; sin permiso, Bluetooth disponible o equipos
  emparejados se ofrece el servicio de impresión de Android. También puede
  elegirse manualmente ese servicio. La exportación usa PDF nativo, caché privada
  y un proveedor limitado a la carpeta `comprobantes/` para abrir o compartir.
- **Desktop:** el diálogo del sistema permite elegir impresoras térmicas USB o
  estándar mediante sus controladores. El PDF se guarda en Descargas/Documentos y
  se abre con el lector asociado; si no hay lector, se muestra su ruta.
- **Papel:** el selector de 58 mm/32 columnas o 80 mm/48 columnas se recuerda.
  Configura el mismo ancho en la impresora o su controlador. El formato ESC/POS
  utiliza inicialización, página de códigos PC850, alineación, totales en negrita,
  avance y corte parcial; las impresoras sin cortador pueden ignorar el corte.

**Límite del contrato actual:** el listado de ventas del backend no incluye sus
ítems y no existe un endpoint de detalle de venta de solo lectura. Los comprobantes
completos quedan disponibles para ventas confirmadas y archivadas por esta cuenta
en este dispositivo. Para ventas históricas sin archivo local se permite imprimir
un **Resumen de venta**, identificado claramente y sin inventar productos o usar
precios actuales. La reimpresión completa de cualquier venta desde otro dispositivo
requiere que el backend exponga los ítems históricos; este bloque no lo modifica.

Las pruebas cubren ráfagas HID, paginación de coincidencias exactas, stock acumulado,
conservación de la operación ante fallo local, formato ESC/POS, desbordamientos y
PDF con varias páginas. Las muestras se generan en
`app/androidApp/build/receipt-previews/`. La validación física requiere el lector y
la impresora que se usarán en caja.

## Google opcional

Usuario y contraseña siguen siendo el acceso principal. Creación, cambio, restablecimiento y recuperación exigen al menos ocho caracteres y hasta 1024 bytes UTF-8. El perfil consulta `/auth/me` sin extender el vencimiento persistido de la sesión. Vincular o desvincular Google cierra la sesión revocada y explica que hay que ingresar nuevamente.

El Administrador General con acceso a Usuarios puede activar Google en **Perfil → Ajustes del sistema · Google** tras confirmar su contraseña. Android y Desktop consultan `auth/google/config` antes de iniciar sesión, recuperar el acceso o vincular una cuenta. El servidor usa `GOOGLE_CLIENT_ID` como valor inicial. Los ajustes guardados tienen prioridad.

- En Android, registra el paquete `com.example.sistema_tienda` y el SHA-1 del certificado de firma en el mismo proyecto que el cliente web. Si Google incluye un identificador Android distinto en `azp`, configura ese cliente en el perfil o con `GOOGLE_ANDROID_CLIENT_ID`.
- En Desktop, registra `http://localhost:8765` como origen JavaScript autorizado del cliente web. El navegador del sistema devuelve el ID token a un receptor temporal en `127.0.0.1:8765` con ruta aleatoria y comprobaciones de origen y nonce.

Las APK de desarrollo usan `keystore/shared-debug.keystore`. El alias es `androiddebugkey`. Esta clave se destina exclusivamente a depuración. Cada equipo debe contar con el mismo archivo para conservar la identidad de firma. Android solo admite la actualización directa de una instalación que tenga una firma compatible.

El servidor valida el ID token y vinculación previa; la aplicación no crea cuentas por correo ni acepta tokens como sesiones locales. Los endpoints usados son `auth/google/login`, `auth/google/recover-password`, `auth/google/link` y `users/{id}/google-link`. Las pruebas de Desktop comprueban el receptor local sin contactar cuentas Google reales; completar el consentimiento requiere las credenciales del despliegue.

Referencias de integración: [Credential Manager](https://developer.android.com/identity/sign-in/credential-manager-siwg-implementation) y [botón web de Google](https://developers.google.com/identity/gsi/web/guides/display-button).

## Compatibilidad de roles y precios

El contrato actual representa algunas pantallas independientes mediante `permission_keys`, además de `store_roles.screens`. La aplicación solo envía nombres de pantalla que el servidor admite; Compras, Historial de Ventas y Kardex se conservan mediante sus permisos correspondientes. Los permisos compartidos de lectura de productos no abren otras pantallas por sí solos. Los roles anteriores con permisos parciales se conservan al editar datos sin cambiar sus selecciones.

El precio local se guarda con `PUT stores/{store}/products/{product}`. El interruptor opcional del administrador llama después a `PATCH products/{product}/global-price`, sin crear configuraciones de productos en otras sucursales. Los ajustes de stock conservan `operation_id`. Ambas escrituras administrativas usan la confirmación de cinco minutos existente.

Las pruebas de acceso están en `AccessV22Test.kt`, las de navegación en `WorkspaceNavigationTest.kt` y las del retorno del navegador en `DesktopGoogleSignInTest.kt`. Para incluir las pruebas específicas de Desktop:

```bash
./gradlew :app:androidApp:assembleDebug :app:androidApp:testDebugUnitTest :app:desktopApp:compileKotlin :app:desktopApp:test --no-configuration-cache
```


## Actualización v2.3

Esta actualización modifica únicamente los clientes; usa el backend v2.3 y su migración 0006 ya preparada. Los archivos de backend y las migraciones se verificaron sin cambios durante este trabajo.

La URL y la sesión completa (JWT, vencimiento, usuario y sucursal) se leen antes de componer la primera pantalla. `UserPreferencesManager.write` usa `commit()` síncrono; la preferencia de huella y sus datos cifrados usan el mismo almacenamiento. El inicio de una actividad nueva prepara el bloqueo de entrada sin cerrar ni reemplazar la sesión. No se persiste el desbloqueo ni el token temporal de elevación.

Al restaurar una sesión SUPER_ADMIN vigente aparece **Desbloqueo rápido**, con nombre, contraseña y cambio de cuenta. Con huella habilitada se abre automáticamente BiometricPrompt y queda disponible la alternativa por contraseña. La verificación consulta al servidor y actualiza los permisos sin extender el vencimiento guardado del JWT. La elevación conserva sus 300 segundos. Un colaborador NONE restaura su sucursal directamente, sin huella. Una sesión vencida o revocada vuelve al login.

Usuarios tiene dos botones de igual ancho/altura: **Usuarios** y **Administradores**. La primera vista filtra únicamente colaboradores por sucursal/estado y crea cuentas NONE junto con su asignación a una sucursal y rol. La segunda lista SUPER_ADMIN, incluido el conectado, crea administradores y contiene el acceso a Roles Globales. Una tarjeta compacta muestra identidad, rol/sucursal, estado y un solo **Ver más**. La ficha y sus acciones se abren en modales. Se mantienen el mínimo de ocho caracteres y la protección de la cuenta raíz.

En **Inventario y Catálogo** y en **Sucursales → Productos y Stock**, pulsa **Nuevo producto** para escanear o ingresar un código. Si ya existe, se muestra la ficha maestra con el código bloqueado. Durante las primeras 168 horas desde la creación de la sucursal, incluida la hora límite, **Código y producto** abre el mismo formulario con un EAN-13. Puedes regenerar el código o elegir EAN-8. En Gastos esta opción sigue disponible después del plazo. La entrada queda registrada al confirmar la compra.

**Categorías y Marcas** permite gestionar nombres, logos y vínculos. Los cambios de nombre, alias, categoría, marca, descripción y foto se comparten entre las sucursales vinculadas. Las etiquetas de **Ver más** muestran el precio de venta local. **Exportar** aplica la búsqueda actual y permite filtrar el estado de stock al descargar Excel o PDF. Android 10 y posteriores guardan en Descargas/SistemaTienda. En versiones anteriores se abre el selector del sistema. Desktop usa Descargas o Downloads.

En **Sucursales → Usuarios de la sucursal → Crear usuario**, la sucursal queda fija y hay que elegir un rol local. **Quitar de esta sucursal** conserva la cuenta.

Después de ese plazo registra las entradas con **Gastos → Gastos en productos**. Puedes escanear o generar un código y completar el producto, la cantidad, el costo y el precio de venta antes de confirmar la compra. El ajuste manual de conteo o merma exige un motivo. En **Usuarios** puedes asignar y quitar colaboradores. Quitar el vínculo conserva la cuenta y eliminarla mantiene el historial.

**Gastos** sustituye Compras, con líneas de mercadería o categoría/descripción/monto de gasto operativo, origen Caja chica o Administración y comprobante obligatorio. Android ofrece **Tomar foto**, galería y PDF; Desktop ofrece archivos de imagen/PDF. Las imágenes admitidas son JPG, PNG y WebP, con el mismo límite de 5 242 880 bytes. Se comprueban tamaño, MIME y firma; el backend realiza la validación final. La solicitud y los bytes/MIME del comprobante se guardan juntos, aislados por servidor/usuario/sucursal. Los reintentos conservan la referencia y el archivo. El historial permite fechas y abre comprobantes mediante descarga autenticada y un archivo privado de la plataforma; nunca transmite el JWT a una URL externa.

En roles, se emiten `inventario_catalogo` y `gastos`; se reconocen también `inventario`, `catalogo_precios` y `compras`. Kárdex mantiene su acceso de consulta. Los importes nuevos, incluido el costo multiplicado por cantidades y el vuelto, usan `Long` y operaciones comprobadas.

En POS, **Nueva venta** limpia el borrador editable y abre directamente el método guardado en este dispositivo. Android usa la cámara por defecto si está disponible. Desktop abre el carrito con el lector HID enfocado. Una venta de resultado incierto permanece protegida hasta confirmarla o conciliarla. El pago efectivo/mixto pide efectivo recibido y destaca el vuelto/faltante; en mixto calcula frente al componente en efectivo y muestra el resto digital. La tarjeta **Abre tu turno de caja para cobrar** permite iniciar el turno sin salir de POS si el rol tiene permiso de caja. Historial de Ventas es un destino separado y consume el filtro por vendedor del backend; mantiene detalle, reimpresión y PDF.

Verificación ejecutada con Java 21:

```bash
cd mobile
./gradlew :app:androidApp:assembleDebug :app:androidApp:testDebugUnitTest :app:desktopApp:compileKotlin :app:desktopApp:test --no-configuration-cache
```

Las pruebas cubren sesión restaurada y vencimiento, desbloqueo, alias de pantallas, marcas/código obligatorio, formularios monetarios, límites/MIME, comprobantes multipart persistidos, reintentos y aislamiento de descargas. El escáner, acumulador HID, impresión ESC/POS, PDF y gestor de elevación conservan sus archivos originales. La cámara, huella y periféricos físicos requieren una prueba de aceptación en dispositivo.
