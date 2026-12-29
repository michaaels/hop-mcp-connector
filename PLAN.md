# Plan de la nube

Lo que queda para integrar el conector en Apache Hop. Lo lleva la sesión de la **nube**; la del equipo local usa `CONTINUAR.md`. Aquí no se escriben contraseñas, direcciones, usuarios ni rutas personales.

Todo se prepara en ramas de [michaaels/hop](https://github.com/michaaels/hop). Nada se publica en `apache/hop`: lo decide el usuario al final, con un guion que pregunta entrega por entrega.

## Avance

| Entrega | Rama | Estado |
| --- | --- | --- |
| 1a. Parar un workflow que está arrancando | `stop-starting-workflow` | hecho: 2.169 pruebas; en un Hop Server 2.21 se perdían 40 de 40 paradas, ahora ninguna |
| 1b. Pedir el estado de un workflow sin resultado | `workflow-status-without-result` | hecho: 2.168 pruebas; el estado del servidor daba un error 500, ahora responde |
| 1c. Contraseñas con ñ o tildes en Hop Server | `server-login-utf8` | hecho: 2.170 pruebas; `hop run` recibía un 401 con «contraseña», ahora ejecuta |
| 2. Ejecutar y parar flujos en los motores locales ([apache/hop#10277](https://github.com/apache/hop/issues/10277)) | `mcp-run-scope`, encima de `mcp-read-executions` | hecho: 358 pruebas; ciclo completo en un Hop 2.21 real: falla, se corrige con el MCP y vuelve a ejecutarse bien |
| 3. Lo mismo en un Hop Server remoto | `mcp-run-remote`, encima de `mcp-run-scope` | hecho: 2.166 pruebas del motor y 370 del módulo; con servidores 2.21 y 2.20 reales: ciclo completo de arreglo, red cortada 20 s, 16 de 16 cierres y 40 de 40 paradas |
| 4. Probar conexiones y comprobaciones a fondo | `mcp-run-checks`, encima de `mcp-run-scope` | hecho: 370 pruebas; probado con PostgreSQL, un Hop Server y un servidor que no contesta, y ninguna contraseña sale en las respuestas ni en el registro |
| 5. Propuesta escrita de Live Sync | `mcp-drafts`, con los textos | hecho: propuesta en inglés; 9 pruebas de lo que afirma, todas bien, en la interfaz de Hop 2.21 real: hoy se pierden cambios sin avisar cuando otro toca un archivo abierto |
| 6. Guion de publicación y resumen | `mcp-drafts`, con el guion y el resumen | hecho: 19 pruebas con un GitHub simulado; las seis ramas que publica, descargadas del fork y compiladas desde cero, pasan 626 comprobaciones de integración y los tres arreglos en un Hop 2.21 real |

Antes de cada etapa se mira si hay comentarios nuevos en [apache/hop#10274](https://github.com/apache/hop/pull/10274), [apache/hop#10276](https://github.com/apache/hop/pull/10276) y apache/hop#10277, y si hay resultados de la HP Mini. Eso va primero.

## Decisiones tomadas

- El Marketplace dejaba la versión anterior al actualizar: ya está corregido en Apache Hop 2.21 (apache/hop#9610), así que no se prepara nada.

- 1b corrige también el orden: el workflow se marcaba como terminado un instante antes de tener resultado, y quien preguntara en ese momento lo vería bien aunque hubiera fallado.
- 1c lee la contraseña como UTF-8 si lo es, y como antes si no. Así siguen entrando los clientes que ya entraban.
- `PipelineExecutionContextTest.finishedListenerFailureStillCompletesAndRestoresContext` falla a ratos también en el código original de Apache Hop (64 de 600 veces). No se toca; se avisa en el texto del pull request de 1a.

- Etapa 2: solo se puede arrancar con una configuración de ejecución que use el motor local y guarde la auditoría. Sin auditoría no habría forma de saber cómo fue.
- Etapa 2: 4 ejecuciones a la vez por usuario y 16 en total. Son constantes, fáciles de cambiar si los responsables prefieren otras.
- Etapa 2: la rama parte de la de leer ejecuciones (apache/hop#10274), porque arrancar sirve de poco si no se puede leer el resultado.
- Etapa 2: Hop olvida también la parada de un pipeline que se está preparando. Las herramientas guardan esa orden y la repiten al arrancar; no se prepara un arreglo aparte en el motor.
- Etapa 2: leer la auditoría mientras Hop la escribe fallaba 3 de cada 568 veces. Ahora se vuelve a leer; el arreglo va en esta rama para no alterar la que ya está en revisión.

- Etapa 3: la configuración remota tiene que nombrar la ubicación de auditoría que se lee desde el proyecto. Es el mismo campo que ya usa la interfaz de Hop.
- Etapa 3: si esa ubicación no enseña la ejecución en 30 segundos, el flujo se para, porque nadie podría saber cómo fue.
- Etapa 3: si el servidor deja de contestar, se le sigue preguntando hasta 10 minutos. Los motores remotos de Hop se rinden al primer fallo; no se arregla en el motor, pero queda como posible aviso aparte.
- Etapa 3: Hop guardaba lo que ejecuta un servidor como si lo hubiera lanzado otra ejecución, y no salía en las listas. El arreglo va en esta rama, en un commit propio.

- Etapa 4: dos herramientas, `verify_file` (lo que hace el botón «Verificar» de Hop) y `test_connection` (bases de datos, servidores y auditorías). Los demás tipos de conexión no tienen en Hop una forma común de probarse, así que quedan fuera.
- Etapa 4: no aceptan propuestas sin aplicar, porque comprobar un archivo puede ejecutar el código que lleva dentro.
- Etapa 4: esperan 45 segundos como mucho. Lo que se queda colgado no bloquea lo demás.
- Etapa 5: la propuesta va en tres pasos que sirven por separado. El primero, no perder trabajo sin avisar, no necesita el MCP y podría enviarse antes como fallo.

- Etapa 6: el guion recomienda publicar ya los tres fallos y esperar con el resto. Lo que se apoya en otro pull request solo se puede publicar como borrador hasta que lo fusionen.
- Otros fallos de Hop encontrados y no preparados: un pipeline remoto deja a `hop run` esperando para siempre si el servidor no contesta una vez, y la interfaz pierde cambios sin avisar cuando otro programa toca un archivo abierto.

## Registro

- 2026-12-29 · Plan guardado. Sin comentarios nuevos en Apache Hop ni resultados de la HP Mini.
- 2026-12-29 · Etapa 1 hecha: tres ramas subidas, con sus textos en inglés. Se pueden fusionar en cualquier orden.
- 2026-12-29 · Etapa 2 hecha y subida, con su texto en inglés. Es un borrador hasta que se acuerde el permiso en apache/hop#10277.
- 2026-12-29 · Etapa 3 hecha y subida, con su texto en inglés.
- 2026-12-29 · Etapas 4 y 5 hechas. La 3 y la 4 se unen sin conflictos en el código, y juntas pasan las pruebas.
- 2026-12-29 · Etapa 6 hecha. Queda la parte del usuario: elegir qué publicar, contestar en apache/hop#10274 y repetir la prueba de la HP Mini.
- 2026-12-29 · Comprobado otra vez lo que está en el fork: descargado, compilado desde cero y probado en Hop 2.21, rama por rama. Todo pasa.
