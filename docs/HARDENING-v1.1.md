# Nota histórica · v1.1 retirada

La evaluación del prototipo v1.1 quedó reemplazada por la consolidación v2.0. Este archivo se conserva solo para no romper enlaces históricos; no es una guía de despliegue vigente.

Consulta la [guía maestra](../README.md), el [backend PostgreSQL](../backend-ts/README.md), los [clientes internos](../mobile/README.md), la [tienda pública](../web-storefront/README.md) y el [despliegue Ubuntu](../deploy/README.md). La versión vigente conserva idempotencia, saneamiento de imágenes, permisos y partida doble, con pruebas HTTP/PostgreSQL reales.

Los datos locales del prototipo no se transforman automáticamente a PostgreSQL. Respaldar, diseñar una importación explícita y conciliar resultados es un trabajo independiente de retirar su código.
