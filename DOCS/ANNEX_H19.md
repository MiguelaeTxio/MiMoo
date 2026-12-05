# H19 — Resolución de Problemas (incidencias reales en dispositivo)

## Objetivo

Hito abierto el 2026-11-29 por petición de Miguel Ángel al cerrar S037: las sesiones recientes han sido, sobre todo, diagnóstico y corrección de fallos reales que aparecen en uso. Cada sesión de este tipo arranca de los logs que la app sube a Drive (botón «subir logs») y de lo que Miguel Ángel cuenta.

## Cómo se trabaja en este hito

- La sesión parte de la tarea (la incidencia que Miguel Ángel indica). Se diagnostica con logs reales; nunca se proponen causas solo leyendo código.
- **Cada arreglo se anota en el anexo del hito al que pertenece** el código tocado (H07 actualizaciones/llamadas, H15 miMooutCast, H17 letras, etc.). Este anexo no duplica esa información: solo registra incidencias que no encajan en ningún otro hito.
- Commits atómicos, push a `main`, esperar el build y comprobar que incluye el commit.

## COMPLETADAS EN S038

Sesión del 2026-11-29 al 2026-12-05 (builds 795 a 825), siempre desde logs subidos a Drive. Los arreglos de miMooutCast están en H15 y los de llamadas/dictado en H07; aquí, solo lo que no encaja en otro hito:

- **Menú lateral: Ajustes arriba del todo** (`7150aac`, build 806), a petición de Miguel Ángel.
- **«Cerrar aplicación» = cierre total** (`5c46f70`, `1728fb6`, build 808): última entrada del menú lateral, con confirmación («Se vacía la cola y MiMoo se cierra del todo…»). Vacía la cola, borra `queue_state.json`, detiene el servicio, quita la tarea y termina el proceso: al abrir no hay cola ni tema. Es distinto del cierre a medias (quitar la app de recientes), que conserva la cola. Confirmado en los logs del 04/12 07:32 y 08:15 (cola 0/0, arranque sin restaurar).
- **Registro de diagnóstico de miMooutCast** (`f84095b`, `2b3c849`): 2000 líneas, escritura añadiendo al final con el documento cacheado (antes reescribía el archivo entero en cada línea y frenaba el primer tema 1,4 s).

## Hoja de Ruta para la Siguiente Sesión que retome H19

1. Leer primero los logs más recientes de la carpeta de Drive de intercambio (manifiesto antes que nada; si la subida es anterior al aviso, no se diagnostica).
2. Atender la incidencia que indique Miguel Ángel; el trabajo de miMooutCast sigue en H15 (arreglo integral) y el del dictado con el M80 en H07.
