# Ejecutar en un Hop Server remoto

Desde la versión **2.7.0**, para Apache Hop **2.20.x** y Java **21**.

El agente configura desde tu PC un Hop Server de otro equipo, lanza allí tus flujos y lee su auditoría y su log para encontrar y corregir los fallos. También crea, prueba y corrige conexiones a bases de datos. Todo usa metadatos y servicios propios de Apache Hop.

```text
Tu PC                                          Equipo remoto
Agente → hop mcp → proyecto  ── HTTP(S) ──→    Hop Server → ejecuta el flujo
              ↑                                     ↓
              └────────── auditoría y log ──────────┘
```

El conector se instala solo en tu PC. El equipo remoto necesita un Apache Hop 2.20.x normal. No hace falta copiar el proyecto: Hop envía el flujo en cada ejecución.

## 1. Preparar el equipo remoto

1. Cambia la contraseña inicial, que es `cluster` para el usuario `cluster`. Este comando la convierte en una línea `OBF:…`:

   ```sh
   ./hop-encrypt.sh -server 'tu-contraseña'
   ```

   Pon el resultado en `pwd/hop.pwd`, conservando el final: `cluster: OBF:…,default`. Ese formato solo la disimula, así que protege el archivo. No uses `ñ` ni tildes en la contraseña: Hop Server la lee de otra forma y la rechaza aunque sea correcta.

2. Arranca el servidor con la dirección que ese equipo tiene en tu red, como `192.168.1.50`:

   ```sh
   HOP_OPTIONS="-Xmx512m" ./hop-server.sh 192.168.1.50 8181
   ```

   Así solo escucha en esa dirección. Con `localhost` no acepta conexiones de otros equipos, y con `0.0.0.0` queda abierto en todas sus redes. Sin `HOP_OPTIONS`, Java puede llegar a usar 2 GB. En una HP Mini con un Atom N455 y 1 GB de RAM, con `-Xmx256m`, el proceso ocupó unos 360 MB al ejecutar flujos pequeños.

3. Abre ese puerto en el firewall solo para tu red.

4. Comprueba que los dos equipos tienen la misma hora. La auditoría y el log usan el reloj del servidor.

`http` envía la contraseña y los datos sin cifrar. Úsalo en una red de confianza, a través de una VPN, o configura HTTPS en el servidor y activa `sslMode`.

## 2. Preparar tu PC

La contraseña nunca se escribe en el chat ni en el proyecto. Guárdala en un archivo de variables fuera del proyecto:

```json
{
  "variables": [
    {
      "name": "HP_MINI_PASSWORD",
      "value": "tu-contraseña",
      "description": "Hop Server de la HP Mini"
    }
  ]
}
```

Crea con él un entorno de Hop, desde la interfaz o con este comando:

```sh
./hop conf --environment-create --environment=casa --environment-project=mi-proyecto --environment-purpose=Development --environment-config-files=/ruta/casa.json
```

Registra el MCP con ese entorno. La opción `-e` ya elige el proyecto, por lo que no necesitas `--root`:

```json
{
  "mcpServers": {
    "apache-hop": {
      "command": "/opt/hop/hop",
      "args": [
        "mcp", "-e", "casa",
        "--allow-metadata-mutation", "--allow-deep-check",
        "--allow-mutation", "--allow-execution", "--allow-remote-execution"
      ]
    }
  }
}
```

| Opción | Para qué sirve aquí |
| --- | --- |
| `--allow-metadata-mutation` | Crear y cambiar servidores, configuraciones de ejecución, auditorías, perfiles de datos y conexiones |
| `--allow-deep-check` | Probar el servidor, la auditoría y las conexiones |
| `--allow-mutation` | Corregir los pipelines y workflows |
| `--allow-execution` | Ejecutar y leer ejecuciones |
| `--allow-remote-execution` | Usar los Hop Server del proyecto: ejecutar allí y crear allí su auditoría |

Cuando todo esté configurado, para ejecutar y revisar bastan las dos últimas.

## 3. Pídeselo al agente

> Configura el Hop Server de la HP Mini: 192.168.1.50, puerto 8181, usuario cluster y contraseña en la variable HP_MINI_PASSWORD. Incluye la auditoría y comprueba que todo responde.

> Ejecuta cargar-ventas.hwf en la HP Mini. Si falla, dime por qué, propón la corrección y vuelve a ejecutarlo.

> Muéstrame las ejecuciones de hoy en la HP Mini y el log de la última que falló.

Para configurarlo, el agente crea estos objetos con `hop_mutate_metadata`. Los nombres son un ejemplo:

| Objeto | Nombre | Contenido |
| --- | --- | --- |
| `server` | HP Mini | Dirección, puerto, usuario y `${HP_MINI_PASSWORD}` |
| `execution-info-location` | auditoria | Una carpeta **del servidor**, como `${user.home}/hop-audit` |
| La misma ubicación, en el servidor | auditoria | La crea allí el parámetro `server`: el servidor necesita tenerla para responder a las consultas |
| `pipeline-run-configuration` y `workflow-run-configuration` | en servidor | Motor `Local` con la auditoría `auditoria`. Es la que usa el servidor |
| Los mismos dos tipos | HP Mini | Motor `Remote`, con el servidor `HP Mini`, `run_config` igual a `en servidor` y `export_resources` activo. Es la que eliges al ejecutar |
| `execution-info-location` | auditoria HP Mini | Tipo `remote-location`: lee desde tu PC la ubicación `auditoria` del servidor |
| `execution-data-profile`, opcional | muestra | Filas que se guardan de cada transform. Se indica en `dataProfile` de `en servidor` |

`hop_resolve_configuration` dice qué falta para ejecutar o para leer la auditoría, y `hop_test_connection` prueba el servidor y cada ubicación. Todos los cambios tienen vista previa y se pueden deshacer durante la sesión con `hop_rollback_mutation`.

## 4. Ejecutar, leer y corregir

1. `hop_execute`, o `hop_start_execution` para no esperar, con la configuración `HP Mini`. Con `log_level` se pide más detalle.
2. La respuesta incluye un bloque `remote` con la ubicación de la auditoría y el identificador de la ejecución en ella.
3. Si falla, `hop_diagnose_execution` dice qué componente falló y por qué, y qué mirar después. `hop_execution_children` muestra qué devolvió cada acción y qué transform falló; `hop_execution_log`, el log completo del servidor. `hop_data_profile` muestra las filas guardadas, si hay un perfil de datos.
4. El agente corrige el flujo en tu proyecto y lo ejecuta de nuevo. No hay que copiar nada: Hop envía la versión corregida.

Mientras un flujo se ejecuta, el servidor actualiza la auditoría cada 5 segundos. Se cambia con `dataLoggingInterval`, en milisegundos.

### Si se corta la red

El flujo sigue en el servidor y el conector sigue preguntando por él:

- `hop_execution_status` dice en `server_silent_seconds` cuántos segundos lleva el servidor sin responder. Mientras aparece, el estado es el último que se supo.
- Una orden de parar se repite hasta que el servidor la recibe. Mientras tanto, el estado es `stopping`.
- `hop_execute` espera un minuto. Después responde `connection lost` con un `operation_id`: con él, `hop_execution_status` da el resultado cuando vuelve la red y `hop_stop_execution` detiene el flujo.

## Si algo falla

| Respuesta | Qué revisar |
| --- | --- |
| `HOP_SERVER_REFUSED` | El servidor no está arrancado, el puerto es otro o se inició en `localhost` |
| `HOP_SERVER_TIMEOUT` o `HOP_SERVER_UNREACHABLE` | El equipo está apagado, en otra red o detrás de un firewall |
| `HOP_SERVER_HOST_UNKNOWN` | El nombre del equipo no se resuelve; usa su IP |
| `HOP_SERVER_DISCONNECTED` | El servidor cortó la conexión sin responder; puede estar reiniciándose |
| `HOP_SERVER_UNAUTHORIZED` | El usuario o la contraseña: compara `pwd/hop.pwd` del servidor con la variable de tu PC, y no uses `ñ` ni tildes |
| `HOP_SERVER_TLS` | `sslMode` no coincide con el servidor, o Java no confía en su certificado |
| `HOP_SERVER_AUDIT_UNAVAILABLE` | El servidor no tiene esa ubicación de auditoría; créala allí con el parámetro `server` |
| `REMOTE_RUN_NOT_READY` | Falta un objeto o el valor de una variable; el mensaje dice cuál |
| `REMOTE_RUN_REJECTED` | El servidor no pudo arrancar el flujo. El mensaje dice qué componente falló y por qué; suele ser una conexión a una base de datos |
| `REMOTE_RUN_NOT_STOPPED` | El servidor responde que no puede detener el flujo. Míralo en su página de estado |
| Estado `connection lost` | El servidor no responde desde hace un minuto. El flujo puede seguir allí; continúa con su `operation_id` |
| Estado `unavailable` en el historial | Hop anotó la ejecución, pero no su estado: se detuvo antes de arrancar, o el servidor se apagó antes de guardarlo |

## Conexiones a bases de datos

> Crea la conexión ventas a PostgreSQL en 192.168.1.20, base ventas, usuario etl y contraseña en VENTAS_PASSWORD. Pruébala y corrige lo que falle.

- La contraseña solo se acepta como variable. Defínela en el mismo archivo del entorno.
- `hop_test_connection` prueba la conexión **desde tu PC** y, si falla, indica qué cambiar. Al ejecutar en remoto, la conexión se abre **desde el servidor**: allí `localhost` es el propio servidor, y la base de datos tiene que aceptar conexiones de ese equipo. Para comprobarlo, ejecuta en él un pipeline pequeño que la use.
- Hop incluye los drivers de PostgreSQL y SQL Server, entre otros, pero no los de MySQL ni Oracle. Copia su `.jar` en `lib/jdbc` de los dos equipos y reinicia Hop.
- Se admiten las opciones JDBC habituales de cifrado, tiempos de espera y zona horaria. Las demás se configuran en Hop, porque algunas permiten ejecutar código.

## Qué viaja al servidor y qué queda en él

En cada ejecución, Hop envía el flujo y lo que este referencia, los metadatos del proyecto y las variables **con sus valores, contraseñas incluidas**. Con `HOP_IMPORT_ENVIRONMENT_VARIABLES=Y` también viajan todas las variables de entorno de tu PC. Usa solo servidores de confianza.

En la carpeta de auditoría del servidor quedan una copia del flujo, los metadatos del proyecto, el log y, con un perfil de datos, filas de ejemplo. Las contraseñas definidas como variables aparecen solo por su nombre, salvo que el propio workflow las fije durante la ejecución. Protege esa carpeta y bórrala cuando ya no la necesites: el conector no elimina auditorías antiguas.

## Límites

- Una ejecución lanzada desde el MCP dura como máximo 15 minutos y se detiene si se cierra la sesión, también al cerrar la ventana de la terminal. Si en ese momento no hay red, o tu PC se apaga de golpe, sigue en el servidor: detenla en su página de estado, `http://192.168.1.50:8181/hop/status/`. Para procesos largos o programados, lánzalos con Hop y lee su auditoría con el MCP.
- Funcionan los motores `Local` y `Remote`.
- Del log se leen los primeros 4 millones de caracteres; si hay más, la respuesta trae `complete: false`.
- Hop anota como terminada una ejecución que se detuvo, y deja sin final la que se corta al apagar el servidor.
- No configura los objetos «Pipeline Log» y «Workflow Log» de Hop, que guardan el log en una base de datos con un pipeline propio.
- Los metadatos se cambian solo dentro de la carpeta del proyecto. En el servidor, el conector solo escribe ubicaciones de auditoría.
