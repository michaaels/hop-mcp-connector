# Continuar

Punto de encuentro entre dos sesiones de Claude: la de la **nube** y la del **equipo local**. Quien empieza lee este archivo; quien termina un paso lo actualiza.

**Prueba terminada: no le toca a nadie.** Actualizado el 2026-12-30 por la nube. La 2.7.2 pasó en la HP Mini todo lo que se pidió, y no hace falta otra versión. Lo que sigue está en «Después».

## Reglas

- Rama compartida: `claude/tender-thompson-e9kg6t`. Antes de empezar y antes de subir, `git pull --ff-only`. Si no se puede avanzar así, se une con `git pull --no-rebase`. Nunca se fuerza la subida.
- Cada paso terminado: cambiar su estado, añadir una línea al registro, confirmar y subir.
- Trabaja quien tiene el turno. Al terminar, le pasa el turno al otro en la línea de arriba.
- El equipo local ejecuta y anota. El código del conector lo cambia la nube, donde están todas sus pruebas.
- **Este repositorio es público.** Aquí no se escriben contraseñas, direcciones de red, nombres de usuario ni rutas personales. Se dice «HP Mini», «Fedora» o «la carpeta de Hop».

## Prueba con la HP Mini

Comprobar en dos equipos de verdad que el conector ejecuta flujos en un Hop Server remoto, lee su auditoría y su log, ayuda a corregir un fallo y no deja nada en marcha al cerrar la sesión. Antes solo se había probado con servidores del mismo equipo.

| Paso | Dónde | Estado |
| --- | --- | --- |
| 1. Escribir y ensayar los guiones de `pruebas/hp-mini/` | nube | hecho |
| 2. HP Mini: instalar Apache Hop 2.20.0, cambiar la contraseña y arrancar el servidor | local | hecho |
| 3. Fedora: dejar Hop con el conector 2.7.1, crear el proyecto y el entorno, y guardar la contraseña | local | hecho |
| 4. Prueba automática, tres veces seguidas | local | hecho |
| 5. Lo mismo desde una conversación con Claude, usando el MCP | local | hecho |
| 6. Salir de Claude con `/exit` y un flujo en marcha, y comprobar que se detiene | local | hecho |
| 7. Cortar la red de la HP Mini 20 segundos con un flujo en marcha (opcional) | local | hecho |
| 8. Revisar los resultados y corregir lo que haga falta | nube | hecho: versión 2.7.2 |
| 9. Publicar la 2.7.2 | nube y usuario | hecho |
| 10. Fedora: cambiar el conector a la 2.7.2 | local | hecho |
| 11. Repetir la prueba automática, tres veces: ahora son 16 comprobaciones | local | hecho |
| 12. Cerrar la ventana de la terminal con un flujo en marcha, y comprobar que se detiene | local | hecho |
| 13. Cortar la red más de un minuto con un flujo en marcha (opcional) | local | hecho |
| 14. Revisar los pasos 10 a 13 y corregir lo que haga falta | nube | hecho: guion de prueba y guía |

### Cómo hacer los pasos 10 a 13

Solo el equipo Fedora lleva el conector. La HP Mini no necesita cambios: basta con arrancar el servidor.

**Paso 10.** Con Hop y las demás sesiones de Claude que usen el MCP cerradas, desde la carpeta de Hop de la prueba y con la misma `HOP_CONFIG_FOLDER` que la otra vez:

```bash
./hop marketplace repo import https://raw.githubusercontent.com/michaaels/hop-mcp-connector/main/marketplace/hop-marketplace-repo.yaml
rm -r plugins/misc/hop-mcp-connector
./hop marketplace install hop-mcp-connector
ls plugins/misc/hop-mcp-connector/*.jar
```

La primera orden actualiza el catálogo del conector y contesta `Updated repository 'hop-mcp-connector'`. Es necesaria: Hop guarda la versión que había el día en que se dio de alta, y sin ella volvería a instalar la 2.7.1.

Tiene que quedar un solo archivo, `hop-mcp-connector-2.7.2.jar`. Sin borrar antes la carpeta quedarían las dos versiones.

**Paso 11.** Arrancar el servidor en la HP Mini con `servidor.sh arranca` y su dirección, y lanzar `prueba_remota.py` como en el paso 4. La primera línea dice qué conector se usa: `Conector 2.7.2`. Las dos comprobaciones nuevas terminan la sesión de golpe. Anotar las tres vueltas tal como salgan.

**Paso 12.** Es lo que fallaba con la 2.7.1. Desde una conversación con Claude, lanzar `prueba-sinfin.hpl` con `hop_start_execution` y la configuración «HP Mini»; cerrar la ventana de la terminal con la ✕, sin `/exit`; y mirar la página de estado del servidor. El flujo tiene que detenerse en pocos segundos. Al volver, pedir también a `hop_diagnose_execution` la causa del último fallo: ahora debe dar el motivo, no solo la primera línea.

**Paso 13.** Con el mismo flujo en marcha, quitar la red de la HP Mini unos 90 segundos. Mientras tanto, `hop_execution_status` debe decir en `server_silent_seconds` cuánto lleva el servidor sin responder. Al volver la red, el flujo sigue y `hop_stop_execution` lo detiene.

### Resultados

| Vuelta | Correctas | Duración | Memoria del servidor | Qué falló |
| --- | --- | --- | --- | --- |
| Ensayo de la nube, velocidad normal | 14 de 14, dos veces | 35 y 38 s | 405 MB | nada |
| Ensayo de la nube, servidor muy lento | 14 de 14, dos veces | 38 y 41 s | 288 MB | nada |
| HP Mini, 1 | 14 de 14 | 42 s | 324 MB | nada |
| HP Mini, 2 | 14 de 14 | 30 s | 336 MB | nada |
| HP Mini, 3 | 14 de 14 | 36 s | 339 MB | nada |
| 2.7.2 en la nube, servidor lento | 16 de 16 | 46 s | — | nada |
| 2.7.2 publicada, en la nube | 16 de 16 | 56 s | — | nada |
| 2.7.2 instalada con el paso 10 corregido, en la nube | 16 de 16 | 37 s | 421 MB | nada |
| HP Mini con la 2.7.2, 1 | 0: no pudo empezar | 2 s | 286 MB | el guion, porque el servidor había cambiado de dirección |
| HP Mini con la 2.7.2, 2 | 0: no pudo empezar | 2 s | 286 MB | lo mismo |
| HP Mini con la 2.7.2, 3 | 0: no pudo empezar | 2 s | 286 MB | lo mismo |
| HP Mini con la 2.7.2, 4 | 16 de 16 | 62 s | 335 MB | nada |
| HP Mini con la 2.7.2, 5 | 16 de 16 | 41 s | 340 MB | nada |
| HP Mini con la 2.7.2, 6 | 16 de 16 | 38 s | 348 MB | nada |
| Guion corregido, en la nube: el servidor cambia de dirección | 16 de 16 | 62 s | — | nada |
| Guion corregido, en la nube: proyecto vacío | 16 de 16 | 60 s | — | nada |
| Guion corregido, en la nube: sin cambios | 16 de 16 | 43 s | — | nada |

Visto en las tres vueltas, sin que ninguna comprobación fallara:

- El registro del servidor tiene dos `NullPointerException` en `/hop/workflowStatus/`, una en cada una de las dos primeras vueltas: `Workflow.getStatusDescription` (`Workflow.java:1442`) usa `getResult()` cuando todavía es nulo. Es de Hop Server, no del conector.
- La primera consulta de la ubicación `auditoria`, antes de crearla, deja en el servidor una `HopApiNotFoundException` con toda su traza. No afecta, pero ensucia el registro.
- El diagnóstico tardó 2,0, 3,0 y 6,2 s. Con tres datos no se sabe si crece con el número de auditorías guardadas; conviene mirarlo.
- El reloj de la HP Mini va unos 65 s por detrás del de la Fedora, así que las horas de la auditoría y las del log local no coinciden.
- El servidor no usó swap.

Notas de los pasos 5, 6 y 7:

Paso 5, solo con las herramientas del MCP:

- **Funcionó.** Leer las 24 ejecuciones del día y sus 3 fallos; crear un workflow con un pipeline que ordena por un campo que no existe; ejecutarlo en la HP Mini; encontrar la causa en el log; corregirlo y repetirlo bien. El historial muestra las dos ejecuciones. Cada ejecución tardó entre 1,1 y 1,5 s.
- **El diagnóstico corta la causa.** `hop_diagnose_execution` solo devuelve la primera línea del error: «SQL query failed. Please verify…:» en un caso y «Unexpected error» en el otro. La causa está en las líneas siguientes, que solo da `hop_execution_log`. Dice qué paso falló, pero no por qué. Es lo más importante que mejorar.
- **Sus consejos no ayudan aquí.** Propone `hop_environment_diff` o `hop_execution_metrics`; lo útil habría sido leer el log. Da `error_count: 0` en la ejecución aunque falló, y no encuentra ni la definición ni las métricas (`DEFINITION_EVIDENCE_UNAVAILABLE`), aunque el archivo está en el proyecto con el mismo nombre.
- **Los pipelines detenidos salen como `unavailable`**, sin hora de fin: los 9 de `prueba-sinfin`. Los workflows detenidos sí salen como `stopped`. No se distingue un pipeline detenido de uno del que se perdió la pista. Las acciones terminadas también salen como `unavailable` en `hop_execution_children`.
- **La ruta no es la del proyecto.** El historial muestra `<exported-package>!ventas_diarias.hwf`, con guion bajo, y el archivo es `ventas-diarias.hwf`. El filtro encuentra las dos formas, pero hay que deducir a qué archivo corresponde.
- **`hop_validate` da por válido** el pipeline con el campo inexistente. Es lo que promete (solo estructura), pero podría sugerir `hop_deep_check`, que no se probó.
- **Hubo que adivinar:** que el valor fijo de un campo de `RowGenerator` se llama `nullif`; y que «hoy» se pide calculando milisegundos a mano, con el reloj del servidor. Las claves van en minúsculas en `RowGenerator` y en mayúsculas en `SortRows`; hay que copiarlas del esquema.
- **Respuestas largas.** Cada ejecución del historial trae unos 20 campos, varios vacíos.

Paso 6:

- **Funcionó.** Se lanzó `prueba-sinfin.hpl` con `hop_start_execution` y un límite de 900 s, y se salió con `/exit`. El usuario vio en la página del servidor esa misma ejecución como `Finished`, y ninguna otra en marcha. El registro del servidor confirma que paró a los 82 s, mucho antes del límite.
- La página se abrió por primera vez unos 32 s antes de que el flujo parase. No quedó registrada la hora exacta de `/exit`, así que no se sabe cuánto tardó en pararse desde la salida.
- Hop Server muestra el pipeline detenido como `Finished`, y los workflows detenidos como `Stopped`.

Paso 7:

- **Funcionó, con un corte más largo de lo previsto.** Se quitó el cable de red de la HP Mini. Medido desde la Fedora cada pocos segundos, el servidor dejó de responder unos 55 s, no 20.
- El flujo no se paró: generó 220 filas en 110 s, justo las 2 por segundo que le tocan.
- Al volver la red, `hop_execution_status` y el historial seguían dando `running`, y `hop_stop_execution` lo detuvo en el servidor en menos de 7 s.
- El corte quedó muy cerca del minuto en que el conector da la conexión por perdida. No se probó qué pasa al superarlo.
- `hop_execution_status` no dice que hubo un corte. Tras pararlo, el estado es `stopped`, pero trae también un error `InterruptedException` que puede confundir: fue una parada pedida.

Paso 11, con la 2.7.2:

- **Las tres primeras vueltas fallaron por el guion, no por el conector.** La HP Mini tenía otra dirección, y `prueba_remota.py` intenta cambiar el servidor ya guardado sin enviar `expected_sha256`. El conector lo rechazó con `INVALID_INPUT` y un mensaje claro. Con la misma dirección no pasa, porque no hay cambio. Ya está corregido: el guion pide la vista previa y envía su `old_sha256`.
- Se cambió solo la dirección con `hop_mutate_metadata`, con vista previa, y se hizo otra serie de tres con el guion sin modificar.
- Las sesiones terminadas de golpe no dejaron nada en marcha: 6 de 6.
- El diagnóstico tardó entre 3,1 y 3,3 s en las tres vueltas, mientras las auditorías guardadas pasaban de 102 a 216. Ya no crece.
- Hop Server sigue registrando el `NullPointerException` de `Workflow.getStatusDescription`: 6 veces en las tres vueltas buenas. Es de Hop y no hizo fallar nada.
- El reloj de la HP Mini sigue unos 67 s por detrás, y ese equipo no tiene `timedatectl`. La Fedora sí usa la hora de la red.

Paso 12, con la 2.7.2:

- **Primer cierre, con la conversación en pausa: se detuvo.** Claude Code y su MCP habían quedado suspendidos por la terminal, y el flujo seguía en marcha en el servidor. Al cerrar con la ✕ la pestaña de terminal de la aplicación de escritorio, el flujo se detuvo en el mismo segundo, medido desde la Fedora una vez por segundo. La página del servidor lo muestra como `Finished`.
- **Segundo cierre, con la conversación activa: se detuvo.** Esta vez se cerró con la ✕ la ventana de la aplicación Terminal de la Fedora, sin `/exit`. El flujo llevaba 261 s en marcha, con un límite de 900, y se detuvo en el mismo segundo del cierre, con la misma medida. El usuario también lo vio parado en la página del servidor.
- El conector que usaba la conversación era el 2.7.2, según `hop_config`.
- `hop_diagnose_execution` da ya la causa del último fallo de `prueba-carga`: el paso «Leer» y su error de sintaxis, `SELEC` en vez de `SELECT`. Con la 2.7.1 solo daba la primera línea.

Paso 13, con la 2.7.2:

- **Funcionó, con un corte de 96 s** medidos desde la Fedora. No se quitó el cable: un script en la HP Mini apagó y encendió la red con `connmanctl`, sin `sudo`. Antes se apagó la WiFi, porque ese equipo tiene cable y WiFi a la vez y podía responder por la otra. Se manejó con una sesión MCP lanzada por un guion, no desde la conversación.
- `hop_execution_status` siguió contestando al instante durante el corte, con el estado `running`. `server_silent_seconds` apareció a los pocos segundos y subió con el tiempo real: 8, 21, 33, 47, 61, 74, 87, hasta 98. Al volver la red, desapareció en la misma lectura.
- El flujo no se paró: generó 293 filas en 147 s, las 2 por segundo que le tocan.
- `hop_stop_execution` lo detuvo 1 s después de pedirlo. El estado final es `stopped`, sin el `InterruptedException` que salía con la 2.7.1. El registro del servidor confirma la parada.
- Durante el corte el estado es solo `running`. Quien no mire `server_silent_seconds` no sabrá que es el último estado conocido. Ahora lo dice la guía. En Hop 2.21 no pasa: `get_execution` responde con un error de conexión, no con un estado antiguo.

## Qué se corrigió en la 2.7.2

| Lo que se vio | Qué hace ahora |
| --- | --- |
| Al cerrar la ventana de la terminal, el flujo seguía en el servidor | Se detiene. En la nube, 12 de 12 veces |
| No se había probado un corte de más de un minuto | Con la 2.7.1 el conector se rendía y el flujo quedaba suelto: ni parar ni cerrar la sesión lo detenían. Ahora lo sigue, repite la orden de parar hasta que llega y dice en `server_silent_seconds` cuánto lleva el servidor en silencio |
| El diagnóstico cortaba la causa | Da cada error con su motivo, sin el volcado de Java, y recomienda leer el log y ver qué acción falló |
| El diagnóstico tardaba cada vez más | Hacía una consulta por cada auditoría guardada. Ahora dedica como mucho unos 3 segundos a las ejecuciones anteriores |
| `error_count: 0`, y no encontraba la definición | Cuenta los errores del log y encuentra el archivo del proyecto |
| Una conexión a una base de datos que falla se rechazaba sin decir por qué | Dice qué componente falló, el motivo y qué revisar |
| La ruta era `<exported-package>!ventas_diarias.hwf` | Es la del proyecto, `ventas-diarias.hwf`, salvo que haya dos posibles |
| Pipelines detenidos como `unavailable` | No llegaron a arrancar: Hop los apunta al prepararlos y no guarda su estado. El detalle de la ejecución ya lo explica |
| Acciones terminadas como `unavailable` | Muestran su estado y lo que devolvieron, en `action_result` |
| `InterruptedException` tras una parada pedida | Ya no aparece como error |
| La contraseña con `ñ` o tildes | El conector lo explica cuando el servidor la rechaza |
| Un error en el registro del servidor al crear la auditoría | Ya no lo provoca |
| La guía proponía `0.0.0.0`, y no decía que al actualizar queda la versión anterior | Corregidas la guía y las instrucciones de instalación |

Sin cambios: `nullif` sí aparece en el esquema del componente como «Value», y Hop sigue llamando `Finished` a un pipeline detenido.

Los relojes de los dos equipos difieren en 65 s. `timedatectl` dice en cada uno si usa la hora de la red; se activa con `sudo timedatectl set-ntp true`.

## Después

El conector se queda en la 2.7.2. Lo nuevo va a Apache Hop 2.21, en ramas de [michaaels/hop](https://github.com/michaaels/hop). Lo publica el usuario, con un guion que pregunta entrega por entrega.

- **Fallos de Hop ya corregidos en esas ramas.** El servidor no entiende contraseñas con `ñ`. Olvida la orden de parar un workflow o un pipeline que está arrancando. `Workflow.getStatusDescription` falla cuando aún no hay resultado, que es el `NullPointerException` de esta prueba. `hop run` espera para siempre si el servidor deja de contestar. Parar un flujo antes de su primera fila puede vaciar la tabla de destino.
- **Herramientas nuevas para `hop mcp serve`.** Ejecutar y parar flujos, también en otro servidor; probar conexiones; ver y poner todas las opciones de transforms, acciones y conexiones; crear proyectos y entornos; e instalar plugins.
- El Marketplace dejaba la versión anterior al actualizar. En Hop 2.21 ya está corregido.
- [apache/hop#10274](https://github.com/apache/hop/pull/10274), leer ejecuciones y logs: revisado por un responsable, que pidió una corrección. Ya está subida; falta que la vuelva a mirar.
- [apache/hop#10276](https://github.com/apache/hop/pull/10276), cambiar conexiones, servidores y auditorías: puesto al día con lo que Apache Hop fusionó el 27; falta su revisión.
- [apache/hop#10277](https://github.com/apache/hop/issues/10277), propuesta para ejecutar flujos: sin respuesta todavía.

## Registro

- 2026-12-27 · nube · Guiones escritos y ensayados con Apache Hop 2.20.0 y el conector 2.7.1 instalado desde el Marketplace. Simulado también el cierre de Claude Code con un flujo en marcha. Turno para el equipo local.
- 2026-12-26 · equipo local · Paso 2 hecho. Hop Server en marcha en la HP Mini (procesador Atom N455, 955 MB de RAM): responde 401 y el puerto solo escucha en su dirección. Arrancar tardó 50 s; memoria inicial, 276 MB. `servidor.sh clave` tardó unos 75 s en convertir la contraseña sin mostrar nada, y parecía colgado: conviene que avise de la espera.
- 2026-12-26 · equipo local · Paso 3 hecho. Hop 2.20.0 instalado aparte en la Fedora, con un solo conector, el 2.7.1, desde el Marketplace. El Java del sistema es el 25, así que se usa un Java 21 con `HOP_JAVA_HOME`. Al crear el entorno, Hop muestra un `ERROR` porque el archivo de variables no existe todavía, pero lo crea vacío y sigue bien.
- 2026-12-26 · equipo local · Paso 4 hecho: tres vueltas seguidas, 14 de 14 en cada una. MCP registrado solo para el usuario, para el paso 5.
- 2026-12-26 · equipo local · Paso 5 hecho desde una conversación con Claude Code en la terminal. Para que aparecieran las herramientas hubo que cerrar y volver a abrir la conversación.
- 2026-12-26 · equipo local · Paso 6 hecho: al salir con `/exit`, el flujo sin fin se detuvo en la HP Mini. Memoria del servidor, 363 MB, sin swap.
- 2026-12-26 · equipo local · Paso 7 hecho: el flujo sobrevivió a un corte de red de unos 55 s y se detuvo después con el MCP. Memoria del servidor, 364 MB, sin swap.
- 2026-12-27 · equipo local · Servidor de la HP Mini detenido con `servidor.sh para`; Hop queda instalado en los dos equipos. Pasos 2 a 7 hechos. Turno para la nube: paso 8.
- 2026-12-27 · nube · Paso 8 hecho. Reproducido aquí todo lo anotado, con servidores reales, y corregido en la 2.7.2. 347 pruebas automáticas sin fallos, instalación comprobada en un Hop limpio y la prueba de la HP Mini, 16 de 16 con un servidor lento.
- 2026-12-27 · nube · 2.7.2 fusionada en `main` con todas las comprobaciones de GitHub en verde, también en Windows. La revisión encontró dos defectos en el cambio, corregidos antes de fusionar.
- 2026-12-29 · nube · Paso 9 hecho. El primer intento de publicar falló porque el repositorio de Maven rechazó una descarga por exceso de peticiones; repetido, salió bien. Comprobada la versión publicada en un Hop limpio: descarga, sumas, Marketplace, actualización desde la 2.7.1, la prueba de la HP Mini, 16 de 16, y 8 cierres de sesión sin nada en marcha después. Turno para el equipo local: pasos 10 a 13.
- 2026-12-30 · nube · Ensayados otra vez los pasos 10 y 11 desde la situación en que quedó la Fedora el 26. Tal como estaba escrito, el paso 10 volvía a instalar la 2.7.1, porque Hop guarda la versión del catálogo que se dio de alta. Añadida la orden que lo actualiza. Con ella queda la 2.7.2, y la prueba automática da 16 de 16.
- 2026-12-29 · equipo local · Paso 10 hecho. La orden de importar contestó `Updated repository` y, tras borrar la carpeta, se instaló la 2.7.2: queda un solo archivo, `hop-mcp-connector-2.7.2.jar`. La HP Mini había cambiado de dirección desde la última vez; el servidor se arrancó en la nueva y responde 401. Memoria inicial, 279 MB.
- 2026-12-29 · equipo local · Paso 11 hecho. Primera serie: tres fallos del guion por el cambio de dirección de la HP Mini. Segunda serie, con la dirección corregida en el proyecto: 16 de 16 las tres veces, sin swap.
- 2026-12-29 · equipo local · Paso 12 hecho: dos cierres con la ✕, uno de una pestaña y otro de la ventana de la Terminal, y las dos veces el flujo se detuvo en el mismo segundo. Memoria del servidor, 352 MB, sin swap.
- 2026-12-29 · equipo local · Paso 13 hecho: el flujo sobrevivió a un corte de red de 96 s, el conector avisó del silencio del servidor y después lo detuvo en 1 s. Memoria del servidor, 355 MB, sin swap.
- 2026-12-29 · equipo local · Servidor de la HP Mini detenido con `servidor.sh para`. Las otras instalaciones de Hop se quedan como estaban, por decisión del usuario. Turno para la nube.
- 2026-12-30 · nube · Paso 14 hecho. Repetido aquí el fallo del guion con un servidor que cambia de dirección, y corregido: 16 de 16 así, con un proyecto vacío y sin cambios. La guía explica qué significa el estado durante un corte. Quien ya dio de alta el catálogo del conector tiene que importarlo una vez más; desde entonces Hop encuentra solo las versiones nuevas.
