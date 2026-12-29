# Plan de la nube

Lo que queda para integrar el conector en Apache Hop. Lo lleva la sesión de la **nube**; la del equipo local usa `CONTINUAR.md`. Aquí no se escriben contraseñas, direcciones, usuarios ni rutas personales.

Todo se prepara en ramas de [michaaels/hop](https://github.com/michaaels/hop). Nada se publica en `apache/hop`: lo decide el usuario al final, con un guion que pregunta entrega por entrega.

## Avance

| Entrega | Rama | Estado |
| --- | --- | --- |
| 1a. Parar un workflow que está arrancando | `stop-starting-workflow` | hecho: 2.169 pruebas; en un Hop Server 2.21 se perdían 40 de 40 paradas, ahora ninguna |
| 1b. Pedir el estado de un workflow sin resultado | `workflow-status-without-result` | hecho: 2.168 pruebas; el estado del servidor daba un error 500, ahora responde |
| 1c. Contraseñas con ñ o tildes en Hop Server | `server-login-utf8` | hecho: 2.170 pruebas; `hop run` recibía un 401 con «contraseña», ahora ejecuta |
| 2. Ejecutar y parar flujos en los motores locales ([apache/hop#10277](https://github.com/apache/hop/issues/10277)) | — | en curso |
| 3. Lo mismo en un Hop Server remoto | — | pendiente |
| 4. Probar conexiones y comprobaciones a fondo | — | pendiente |
| 5. Propuesta escrita de Live Sync | — | pendiente |
| 6. Guion de publicación y resumen | — | pendiente |

Antes de cada etapa se mira si hay comentarios nuevos en [apache/hop#10274](https://github.com/apache/hop/pull/10274), [apache/hop#10276](https://github.com/apache/hop/pull/10276) y apache/hop#10277, y si hay resultados de la HP Mini. Eso va primero.

## Decisiones tomadas

- El Marketplace dejaba la versión anterior al actualizar: ya está corregido en Apache Hop 2.21 (apache/hop#9610), así que no se prepara nada.

- 1b corrige también el orden: el workflow se marcaba como terminado un instante antes de tener resultado, y quien preguntara en ese momento lo vería bien aunque hubiera fallado.
- 1c lee la contraseña como UTF-8 si lo es, y como antes si no. Así siguen entrando los clientes que ya entraban.
- `PipelineExecutionContextTest.finishedListenerFailureStillCompletesAndRestoresContext` falla a ratos también en el código original de Apache Hop (64 de 600 veces). No se toca; se avisa en el texto del pull request de 1a.

## Registro

- 2026-12-29 · Plan guardado. Sin comentarios nuevos en Apache Hop ni resultados de la HP Mini.
- 2026-12-29 · Etapa 1 hecha: tres ramas subidas, con sus textos en inglés. Se pueden fusionar en cualquier orden.
