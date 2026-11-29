# H19 — Resolución de Problemas (incidencias reales en dispositivo)

## Objetivo

Hito abierto el 2026-11-29 por petición de Miguel Ángel al cerrar S037: las sesiones recientes han sido, sobre todo, diagnóstico y corrección de fallos reales que aparecen en uso. Cada sesión de este tipo arranca de los logs que la app sube a Drive (botón «subir logs») y de lo que Miguel Ángel cuenta.

## Cómo se trabaja en este hito

- La sesión parte de la tarea (la incidencia que Miguel Ángel indica). Se diagnostica con logs reales; nunca se proponen causas solo leyendo código.
- **Cada arreglo se anota en el anexo del hito al que pertenece** el código tocado (H07 actualizaciones/llamadas, H15 miMooutCast, H17 letras, etc.). Este anexo no duplica esa información: solo registra incidencias que no encajan en ningún otro hito.
- Commits atómicos, push a `main`, esperar el build y comprobar que incluye el commit.

## COMPLETADAS EN S038

Pendiente de la primera sesión.

## Hoja de Ruta para la Siguiente Sesión que retome H19

1. Pedir a Miguel Ángel qué falla ahora si no lo ha dicho; si hay logs recientes en la carpeta de Drive de intercambio, leerlos primero.
2. Verificar en el móvil lo anotado como pendiente en H15 (miMooutCast) y H07 (llamada con música en el 796+).
