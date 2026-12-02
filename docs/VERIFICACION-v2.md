# Verificación de consolidación v2 · 2 de diciembre de 2026

## Alcance

Se retiraron los dos prototipos y se conservaron los tres proyectos definitivos. No se cambió lógica de negocio ni interfaz de los clientes; se añadieron pruebas, documentación y configuración operativa. La prueba antigua que abría fuentes retiradas se sustituyó por comprobación de SHA-256 de migraciones. Sus bytes se compararon con el prototipo antes de eliminarlo.

| Migración en `backend-ts/migrations/` | SHA-256 |
|---|---|
| `0001_init_erp_v2.sql` | `2d9f4122976847aef9d429d0732cd7e3129b0ea8c5ceddccf1eba5612847d453` |
| `0002_operational_indexes.sql` | `5c5743c523c0096d9e264fe942818aa8ef4540572d5b40db3ce7140ca250ba9d` |
| `0003_web_orders_lifecycle.sql` | `9fecda5512f81c992139bf3b5cf7eac033b41bbee96c99915fc6ba33d7f2cb8f` |

Antes de retirar el prototipo, los datos operativos locales se respaldaron en un archivo privado **fuera del repositorio**, dentro de `/tmp/retail-legacy-backup-olxf5w7t/`. Incluye la base SQLite e imágenes existentes. Es una salvaguarda local temporal, no un backup permanente ni una importación a PostgreSQL. El propietario debe copiarlo a su destino de resguardo antes de que se limpie `/tmp`.

## Entorno y comandos ejecutados

Node.js 24.21.0 y PostgreSQL real 18.6, conexión loopback al puerto de pruebas 55432. Solo se utilizó la base desechable `retail_erp_test`; cada fixture creó y eliminó su propio esquema UUID. No se usó la conexión productiva `DATABASE_URL` como sustituto de `TEST_DATABASE_URL`.

| Verificación | Resultado |
|---|---|
| `backend-ts`: `npm run build` | OK |
| `backend-ts`: `npm test` con `TEST_DATABASE_URL` | 32 pruebas aprobadas, 0 fallos, 0 omitidas (incluye 5 subescenarios del E2E) |
| `backend-ts`: `npm run format:check` | OK |
| `web-storefront`: `npm run build` | OK |
| `web-storefront`: `npm run typecheck` | OK |
| `web-storefront`: `npm test` | 5 pruebas aprobadas, 0 fallos |
| Compose con contraseña sintética: `docker compose config --quiet` | OK |

El backend registra un mensaje genérico `ERP request failed: Error` durante una prueba que provoca deliberadamente un entero inválido en la base; la prueba valida el error HTTP esperado y pasa. No es una omisión de un fallo de suite.

El Compose define PostgreSQL **16**. Docker Compose está instalado, pero el daemon Docker no estaba disponible (`/var/run/docker.sock` inexistente), por lo que se validó su configuración sin levantar el contenedor. El E2E se ejecutó en PostgreSQL **18.6** real; no se afirma haber ejecutado ese contenedor ni la suite en PostgreSQL 16. El backend requiere PostgreSQL >=15.

## Ciclo completo reproducible

`backend-ts/tests/ecosystem-e2e.test.ts` inicia el servidor Express real y envía peticiones HTTP, no invoca directamente servicios de negocio. Solo utiliza consultas SQL de lectura para comprobar efectos y SQL de fixture para crear/eliminar su esquema. La secuencia cubre:

1. Bootstrap y login de `SUPER_ADMIN`; alta y login de `ECONOMISTA`.
2. Sucursal `T001`, rol dinámico `Cajero` con permisos específicos, colaborador y asignación. Comprueba su sesión y deniega el dashboard financiero sin permiso.
3. Producto global, precio web de 1550 centavos, compras de 3 × 800 y 2 × 1000: stock 5, promedio ponderado 880 y dos movimientos `COMPRA`.
4. Consulta de sucursales y catálogo públicos con CORS, pedido de 2 unidades por 3100 centavos y replay. Stock continúa en 5 y no existe venta.
5. Webhook autenticado y replay: una venta WEB por 3100, costo 1760, un movimiento `VENTA_WEB` de −2 y un asiento con debe/haber 4860. Stock queda en 3.
6. Cajero cambia a `LISTO_RECOJO` y `ENTREGADO`; seguimiento público confirma cada estado.
7. Cajero abre su caja con 10000, vende POS/EFECTIVO una unidad por 1550 (costo 880), reproduce la operación sin duplicarla y registra gasto de 210. Cierra con 11340 declarados, 11340 esperados y diferencia cero. Stock final 2.
8. Economista consulta dashboard local y consolidado, con los mismos importes y cinco asientos balanceados.

| Indicador | Centavos |
|---|---:|
| Ventas WEB + POS | 4650 |
| Costo de ventas | 2640 |
| Utilidad bruta | 2010 |
| Gastos de caja chica | 210 |
| Pagos a personal | 0 |
| Utilidad neta | 1800 |
| Valor del inventario final | 1760 |
| Caja esperada/declarada | 11340 |
| Diferencia de caja | 0 |

Estas cifras son del fixture sintético. La prueba cubre contratos y transacciones; no sustituye aceptación visual Android/Desktop, homologación con un proveedor de pagos real ni una prueba de carga. No se ejecutó despliegue productivo.

## Estado del repositorio

Las imágenes operativas previamente versionadas se retiraron del índice junto al código eliminado. Los entornos, bases, logs, dependencias y compilaciones están ignorados. El comprobador `node deploy/check-repository.mjs` inspecciona índice y archivos nuevos no ignorados, y rechaza rutas operativas, artefactos o prototipos retirados.

`git status` conserva los cambios de esta consolidación y los cambios de implementación previos, para revisión. Las eliminaciones del prototipo están preparadas en el índice; no se creó ningún commit ni se reescribió historial. Por tanto el árbol tiene **cambios pendientes**, y no se describe como limpio de modificaciones: está limpio de artefactos y secretos en las rutas comprobadas.
