# Bitácoras de sesión — MiMoo (NewFlow Android)

Modelo de trabajo vigente desde 2026-11-29, decisión de Miguel Ángel:
**cada sesión se orienta a una tarea** (y a sus tareas relacionadas), no
a un hito. Puede haber **varias sesiones abiertas a la vez** (las
antiguas «invasoras»).

Esta carpeta es la **bitácora general**: hay un archivo por cada sesión
abierta y nada más. La propia carpeta dice qué sesiones hay abiertas; no
existe un archivo común que editen todas, para que dos sesiones a la vez
no choquen en git.

## Para qué sirve

- Si la conversación se compacta o se comparte y se pierde el PAH, la
  bitácora tiene todo lo necesario para seguir y para cerrar: PAH,
  tareas, hitos, commits y decisiones.
- Al arrancar, una sesión lista esta carpeta para saber qué número de
  sesión le toca.
- Al cerrar, cada sesión **borra su propia bitácora** en el commit de
  cierre (queda en el historial de git y en el mensaje de ese commit).

Tocar solo esta carpeta **no compila la APK** (`build-and-deploy.yml`,
`paths-ignore`).

## Nombre del archivo

`S{N}.md` — p. ej. `S038.md`.

## Número de sesión

El siguiente al mayor de (a) las bitácoras de esta carpeta y (b) el
último `COMPLETADAS EN S…` de los anexos. **No hay SWAP en este
proyecto: la centena no aplica.**

## Formato

```markdown
# Bitácora S{N} — MiMoo

| Campo | Valor |
|---|---|
| Sesión | S{N} |
| Abierta | AAAA-MM-DD HH:MM |
| Última actualización | AAAA-MM-DD HH:MM |
| Commit de arranque | {hash} |
| Tarea inicial | … |
| Hito de la tarea inicial | H{xx} — {anexo} |

## PAH (Momento 1)
{caja de texto tal cual se entregó: prefijo --- título --- descripción}

## Tareas
| # | Tarea | Hito | Estado | Commits |
|---|---|---|---|---|
| 1 | … | H{xx} | hecha / en curso / pendiente | abc1234, … |

## Registro
- AAAA-MM-DD HH:MM — qué se hizo, qué se decidió (con palabras de
  Miguel Ángel si es una decisión suya), qué queda.

## Pendiente para el cierre
- Anexos a actualizar: H{xx}, H{yy}…
- Lo que haya que comprobar antes de cerrar.
```

## Reglas

- Se crea en el arranque y se actualiza tras cada bloque de trabajo
  (commit propio `docs(bitácora):`, con `git pull --rebase` antes del
  push).
- Una bitácora sin tocar en más de 2 días es sospechosa de sesión
  abandonada: la sesión que arranque lo avisa a Miguel Ángel, que
  decide si se cierra.
- Tras cada push que compila, comprobar que el build desplegado que de
  verdad corrió incluye el commit (si otra sesión empujó justo después,
  el primero puede cancelarse); si falta, relanzarlo.
- Nunca secretos (tokens, claves): la bitácora va al repositorio.
