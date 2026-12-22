# Cerca · Tienda pública

Next.js App Router, TypeScript estricto y Tailwind CSS 4. Aplicación independiente para clientes: selección de sucursal, catálogo, carrito, checkout y seguimiento. Todos los archivos nuevos están en esta carpeta.

## Arrancar

Requisitos: Node.js 20.9 o superior y npm. Se verificó con Node.js 24.

```bash
cd web-storefront
npm ci
cp .env.example .env.local
npm run dev
```

Abre http://localhost:3000. Con `NEXT_PUBLIC_API_URL` vacío o apuntando a un host local, el navegador usa el nombre del equipo de la página y el puerto 3001 por HTTP. En producción configura un origen HTTP o HTTPS explícito, sin rutas ni credenciales. Si el script de LAN dejó una IP privada en `NEXT_PUBLIC_API_BASE_URL` con HTTP y puerto 3001, el navegador sustituye esa IP por el host actual. Si la API se aloja en un equipo separado, usa `NEXT_PUBLIC_API_URL` con su origen explícito. Reconstruye la web al cambiar estas variables. El origen de la tienda debe estar autorizado en el CORS público del backend.

Configura **manualmente** en `backend-ts/.env`:

```dotenv
PUBLIC_CORS_ALLOWED_ORIGINS=http://localhost:3000
```

Arranca el backend según su README. Este proyecto no modifica su configuración. Para otro origen de frontend (dirección LAN o producción), autoriza ese origen exacto en el backend. Usa HTTPS en producción para disponer de UUID seguro y portapapeles.

## Rutas y contrato

- `/`: sucursales activas y acceso a la última seleccionada, si sigue disponible.
- `/tienda/[storeId]`: categorías y productos consultados en paralelo, búsqueda con 300 ms de espera, filtros y páginas de 12 productos. Imagen pública o ilustración de respaldo.
- `/tienda/[storeId]/checkout`: datos de cliente, elección de medio de pago y confirmación del pedido.
- `/seguimiento`: consulta con código y teléfono; actualización manual o cada 15 segundos en estados activos y pestaña visible.

El cliente usa exclusivamente GET de sucursales, categorías, productos, imágenes y pedidos, y POST de pedidos bajo `/api/public/v1`. Las consultas son sin credenciales y sin caché. Los datos recibidos se validan con Zod; los errores de red o de contrato aparecen en pantalla. No existe catálogo ficticio en producción. Los archivos de `tests/` son datos y herramientas de prueba independientes.

El checkout envía los nombres exactos del contrato: `client_order_ref`, `customer_name`, `customer_phone`, `customer_doc`, `delivery_notes`, `payment_provider`, `items[].product_id` y `items[].quantity`. Normaliza el teléfono a 7–15 dígitos, admite sus separadores públicos y limita nombre/documento/notas a 200/64/2000 caracteres. Los campos opcionales vacíos se envían como `null`. Medios: `YAPE`, `TARJETA`, `TRANSFERENCIA`.

## Persistencia y pagos

El carrito se aísla por origen de API y `store_id`. Un único registro local por sucursal contiene carrito, referencia, solicitud pendiente y hasta diez comprobantes. Guarda la última sucursal por separado. Al abrir checkout se crea UUIDv4; antes de enviar se persiste el cuerpo completo. Una respuesta perdida, timeout (20 segundos), error 5xx o respuesta inesperada conserva ese cuerpo inmutable para reintentar con la misma referencia. La UI bloquea cambios mientras hay una solicitud incierta, incluso al volver al catálogo o recargar. Si el navegador no permite guardar el pedido, no se envía.

Una primera respuesta definitiva 400/404/422/429 o 409 por stock permite corregir con la misma referencia. Un reintento de una solicitud incierta conserva el bloqueo incluso si recibe un rechazo: no se puede asumir que el primer intento falló. Otros 409 conservan el cuerpo para no sobrescribir una referencia existente. En 200/201, guardar el comprobante y vaciar **solo este carrito** es una única escritura; si falla, el siguiente reintento recupera el mismo pedido. La referencia nueva se crea al iniciar otro checkout después de un pedido confirmado.

Los pedidos recientes guardan código, teléfono, sucursal, medio e importes en este navegador para facilitar su consulta. No uses esta opción en un dispositivo compartido si no deseas conservar esos datos; puedes borrarlos desde los datos del sitio del navegador. La persistencia depende del dispositivo: no se sincroniza entre dispositivos y no es un mecanismo de autenticación. Las pestañas del mismo origen actualizan el carrito mediante eventos de almacenamiento.

Crear el pedido no reserva stock ni cobra. El pago se coordina con la sucursal; la web no inventa cuentas bancarias, QR o procesos de cobro. La reserva ocurre cuando el backend confirma el pago. El temporizador solo muestra el plazo: al llegar a cero solicita actualizar y nunca cambia por sí mismo el estado del servidor.

Todos los importes son centavos enteros seguros. `formatPEN` usa división y resto de `BigInt`; totales y multiplicaciones se comprueban antes de convertir a `number`. No se utiliza aritmética decimal para dinero.

## Verificar

```bash
npm run build
npm run typecheck
npm test
npx playwright install chromium
npm run test:e2e
```

Para usar Google Chrome ya instalado, ejecuta `PLAYWRIGHT_CHANNEL=chrome npm run test:e2e`. Las pruebas usan servidores locales de prueba y perfiles temporales.

La compilación usa Webpack, compatible con entornos donde los procesos auxiliares de Turbopack no pueden abrir sockets. `npm start` sirve el build en el puerto 3000.

Las pruebas unitarias cubren dinero exacto, desbordamientos, teléfonos y claves de aislamiento. Las pruebas de navegador arrancan el build en 3000 y una API pública de prueba en 3001; ambos puertos deben estar libres. Cubren móvil y escritorio, selección y aislamiento de sucursal, stock agotado, pérdida de respuesta **después** de crear el pedido, replay con cuerpo idéntico, confirmación y seguimiento. Las capturas se guardan en `test-results/`. Esta suite comprueba el frontend con el contrato público; no sustituye las pruebas de transacciones y persistencia del backend real.

Documentación consultada: [Next.js App Router](https://nextjs.org/docs/app), [instalación de Tailwind](https://tailwindcss.com/docs/installation/framework-guides/nextjs).

Para ejecutar Chromium mientras un backend real ocupa 3001, usa puertos de fixture separados y construye con su URL (sin cambiar `.env.local`):

```bash
NEXT_PUBLIC_API_BASE_URL=http://127.0.0.1:3101 npm run build
E2E_API_PORT=3101 E2E_WEB_PORT=3100 npm run test:e2e
# Reconstruir con la URL real antes de usar normalmente la tienda:
npm run build
```

El botón «Seguir mi pedido ahora» recupera teléfono y código del comprobante guardado en ese navegador; el teléfono no viaja en parámetros URL. El pie muestra los datos de sucursal recibidos de la API y permite seguimiento o cambio de sucursal. La copia del código y el UUID del checkout tienen compatibilidad con HTTP LAN en Android.


## Separación por sucursal · v2.2

Catálogo, categorías y creación de pedidos usan rutas públicas con el identificador de la sucursal seleccionada. Carritos y solicitudes pendientes se guardan por origen de API y sucursal. Las páginas de catálogo y pago reinician su estado al cambiar ese identificador; una respuesta de pedido de otra sucursal se rechaza y conserva la solicitud pendiente para su conciliación.

`tests/branch-isolation.test.ts` verifica rutas, precios, cantidades, almacenamiento y rechazo de comprobantes ajenos. Playwright comprueba en vistas de escritorio y móvil dos catálogos distintos, el mismo producto con precio y stock diferentes, el límite de compra, un pedido en la segunda sucursal y la conservación del carrito de la primera. Las respuestas de prueba pertenecen exclusivamente a la suite de pruebas.


## Catálogo v2.3

El contrato público admite `brand_name` y `brand_logo_url` y mantiene `brand` para compatibilidad. Las tarjetas muestran el nombre principal y, cuando existe, el logo resuelto contra el servidor configurado. La categoría permite filtrar. La búsqueda por alias se ejecuta en PostgreSQL y la respuesta pública omite esos nombres. La validación sigue descartando costos privados. Los precios, existencias y pedidos permanecen aislados por sucursal y origen de API. Las pruebas unitarias y los escenarios Chromium de móvil/escritorio comprueban estos datos, incluidos productos compartidos con precios y stock distintos.
