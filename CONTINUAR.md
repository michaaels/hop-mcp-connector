# Continuar

Punto de encuentro entre dos sesiones de Claude: la de la **nube** y la del **equipo local**. Quien empieza lee este archivo; quien termina un paso lo actualiza.

**Turno: nube.** Actualizado el 2026-12-27 por el equipo local.

## Reglas

- Rama compartida: `claude/tender-thompson-e9kg6t`. Antes de empezar y antes de subir, `git pull --ff-only`. Si no se puede avanzar así, se une con `git pull --no-rebase`. Nunca se fuerza la subida.
- Cada paso terminado: cambiar su estado, añadir una línea al registro, confirmar y subir.
- Trabaja quien tiene el turno. Al terminar, le pasa el turno al otro en la línea de arriba.
- El equipo local ejecuta y anota. El código del conector lo cambia la nube, donde están todas sus pruebas.
- **Este repositorio es público.** Aquí no se escriben contraseñas, direcciones de red, nombres de usuario ni rutas personales. Se dice «HP Mini», «Fedora» o «la carpeta de Hop».

## Ahora: prueba con la HP Mini

Comprobar en dos equipos de verdad que el conector 2.7.1 ejecuta flujos en un Hop Server remoto, lee su auditoría y su log, ayuda a corregir un fallo y no deja nada en marcha al cerrar la sesión. Hasta ahora solo se había probado con servidores del mismo equipo.

| Paso | Dónde | Estado |
| --- | --- | --- |
| 1. Escribir y ensayar los guiones de `pruebas/hp-mini/` | nube | hecho |
| 2. HP Mini: instalar Apache Hop 2.20.0, cambiar la contraseña y arrancar el servidor | local | hecho |
| 3. Fedora: dejar Hop con el conector 2.7.1, crear el proyecto y el entorno, y guardar la contraseña | local | hecho |
| 4. Prueba automática, tres veces seguidas | local | hecho |
| 5. Lo mismo desde una conversación con Claude, usando el MCP | local | hecho |
| 6. Salir de Claude con `/exit` y un flujo en marcha, y comprobar que se detiene | local | hecho |
| 7. Cortar la red de la HP Mini 20 segundos con un flujo en marcha (opcional) | local | hecho |
| 8. Revisar los resultados y corregir lo que haga falta | nube | pendiente |

### Resultados

| Vuelta | Correctas | Duración | Memoria del servidor | Qué falló |
| --- | --- | --- | --- | --- |
| Ensayo de la nube, velocidad normal | 14 de 14, dos veces | 35 y 38 s | 405 MB | nada |
| Ensayo de la nube, servidor muy lento | 14 de 14, dos veces | 38 y 41 s | 288 MB | nada |
| HP Mini, 1 | 14 de 14 | 42 s | 324 MB | nada |
| HP Mini, 2 | 14 de 14 | 30 s | 336 MB | nada |
| HP Mini, 3 | 14 de 14 | 36 s | 339 MB | nada |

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

## Encontrado al preparar la prueba

1. **Al actualizar, el Marketplace de Hop deja también la versión anterior del conector.** Hay que borrar antes su carpeta, `plugins/misc/hop-mcp-connector`. Pasa igual al descomprimir el ZIP encima. En las pruebas Hop cargó la nueva, pero si después se desinstala vuelve la antigua. Falta decirlo en la guía de instalación.
2. **La contraseña de un Hop Server no puede llevar `ñ` ni tildes.** El cliente de Hop la envía en UTF-8 y su servidor la lee en Latin-1, así que responde que es incorrecta. Falta que el conector lo explique cuando ocurra.
3. **La guía propone arrancar el servidor con `0.0.0.0`**, que lo abre en todas las redes del equipo. Es mejor indicar solo su dirección en la red local, como hace `servidor.sh`. Falta cambiarlo en `docs/remote-hop-server.md`.
4. **Si el MCP se cierra de golpe, el flujo sigue en marcha en el servidor.** Pasa cuando el proceso de Java recibe directamente la orden de terminar, por ejemplo al cerrar la ventana de la terminal; en la simulación de la nube ocurrió siempre. Al salir de Claude Code de forma normal no pasa: se detuvo en 8 de 8. Falta corregirlo en el conector. Mientras tanto, hay que salir con `/exit`.

## Después

- Corregir los cuatro puntos de arriba en el conector y su documentación, empezando por el último.
- Avisar a Apache Hop de los dos primeros, y de que su servidor olvida la orden de parar un workflow que acaba de arrancar. El conector ya evita esto último.
- Esperar la revisión de [apache/hop#10274](https://github.com/apache/hop/pull/10274) y [apache/hop#10276](https://github.com/apache/hop/pull/10276), y la respuesta a la propuesta para ejecutar flujos, [apache/hop#10277](https://github.com/apache/hop/issues/10277).

## Registro

- 2026-12-27 · nube · Guiones escritos y ensayados con Apache Hop 2.20.0 y el conector 2.7.1 instalado desde el Marketplace. Simulado también el cierre de Claude Code con un flujo en marcha. Turno para el equipo local.
- 2026-12-26 · equipo local · Paso 2 hecho. Hop Server en marcha en la HP Mini (procesador Atom N455, 955 MB de RAM): responde 401 y el puerto solo escucha en su dirección. Arrancar tardó 50 s; memoria inicial, 276 MB. `servidor.sh clave` tardó unos 75 s en convertir la contraseña sin mostrar nada, y parecía colgado: conviene que avise de la espera.
- 2026-12-26 · equipo local · Paso 3 hecho. Hop 2.20.0 instalado aparte en la Fedora, con un solo conector, el 2.7.1, desde el Marketplace. El Java del sistema es el 25, así que se usa un Java 21 con `HOP_JAVA_HOME`. Al crear el entorno, Hop muestra un `ERROR` porque el archivo de variables no existe todavía, pero lo crea vacío y sigue bien.
- 2026-12-26 · equipo local · Paso 4 hecho: tres vueltas seguidas, 14 de 14 en cada una. MCP registrado solo para el usuario, para el paso 5.
- 2026-12-26 · equipo local · Paso 5 hecho desde una conversación con Claude Code en la terminal. Para que aparecieran las herramientas hubo que cerrar y volver a abrir la conversación.
- 2026-12-26 · equipo local · Paso 6 hecho: al salir con `/exit`, el flujo sin fin se detuvo en la HP Mini. Memoria del servidor, 363 MB, sin swap.
- 2026-12-26 · equipo local · Paso 7 hecho: el flujo sobrevivió a un corte de red de unos 55 s y se detuvo después con el MCP. Memoria del servidor, 364 MB, sin swap.
- 2026-12-27 · equipo local · Servidor de la HP Mini detenido con `servidor.sh para`; Hop queda instalado en los dos equipos. Pasos 2 a 7 hechos. Turno para la nube: paso 8.
