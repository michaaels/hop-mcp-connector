#!/usr/bin/env python3
"""Prueba el MCP Connector contra un Hop Server de otro equipo, de principio a fin.

Configura el servidor y su auditoría con las herramientas del MCP, ejecuta allí un flujo que va
bien y otro que falla, busca la causa en la auditoría, lo corrige y lo repite. Al final termina
sesiones a mitad de un flujo, también de golpe, y comprueba que no queda nada en marcha en el
servidor.

Solo usa la biblioteca estándar de Python. Lo que imprime no lleva la dirección ni la contraseña
del servidor, así que se puede copiar en CONTINUAR.md.

    python3 prueba_remota.py --guarda-clave
    python3 prueba_remota.py --hop ~/hop --servidor 192.168.1.50
"""

import argparse
import base64
import getpass
import json
import os
import re
import signal
import subprocess
import sys
import threading
import time
import urllib.request

SERVIDOR = "HP Mini"
VARIABLE = "HP_MINI_PASSWORD"
EN_SERVIDOR = "en servidor"
AUDITORIA = "auditoria"
AUDITORIA_REMOTA = "auditoria HP Mini"
VIVOS = ("Running", "Waiting", "Halting", "Initializing", "Preparing executing")
OPCIONES = ["--allow-metadata-mutation", "--allow-deep-check", "--allow-mutation",
            "--allow-execution", "--allow-remote-execution"]

args = None
clave = ""
fallos = []
reloj = time.time()


def limpio(texto):
    """Sin la dirección ni la contraseña, para poder publicarlo."""
    texto = str(texto)
    for secreto, nombre in ((clave, "[contraseña]"), (args.servidor, "[HP Mini]")):
        if secreto:
            texto = texto.replace(secreto, nombre)
    return texto


def comprueba(bien, que, detalle=""):
    global reloj
    ahora = time.time()
    print("%s %5.1f s  %s" % ("OK   " if bien else "FALLO", ahora - reloj, limpio(que)), flush=True)
    reloj = ahora
    if not bien:
        fallos.append(limpio(que))
        if detalle:
            print("               " + limpio(detalle)[:1500], flush=True)
    return bien


class Error(Exception):
    """Lo que responde una herramienta cuando no puede hacer lo que se le pide."""


class Sesion:
    """Una sesión MCP como la que abre un agente: el proceso hop mcp por su entrada y su salida."""

    def __init__(self):
        orden = [os.path.join(args.hop, "hop"), "mcp", "-e", args.entorno] + OPCIONES
        self.registro = open(os.path.join(args.proyecto, "prueba-mcp.log"), "a", encoding="utf-8")
        self.proceso = subprocess.Popen(
            orden, cwd=args.hop, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
            stderr=self.registro, text=True, encoding="utf-8", start_new_session=True)
        self.numero = 0
        self.respuestas = {}
        self.aviso = threading.Condition()
        self.terminada = False
        threading.Thread(target=self._lee, daemon=True).start()
        inicio = self.pide("initialize", {
            "protocolVersion": "2025-11-25", "capabilities": {},
            "clientInfo": {"name": "prueba-hp-mini", "version": "1"}}, 180)
        self.version = inicio["result"]["serverInfo"].get("version", "?")
        self._escribe({"jsonrpc": "2.0", "method": "notifications/initialized"})

    def _lee(self):
        for linea in self.proceso.stdout:
            try:
                mensaje = json.loads(linea)
            except ValueError:
                continue
            with self.aviso:
                self.respuestas[mensaje.get("id")] = mensaje
                self.aviso.notify_all()
        with self.aviso:
            self.terminada = True
            self.aviso.notify_all()

    def _escribe(self, mensaje):
        self.proceso.stdin.write(json.dumps(mensaje) + "\n")
        self.proceso.stdin.flush()

    def manda(self, metodo, parametros):
        self.numero += 1
        self._escribe({"jsonrpc": "2.0", "id": self.numero, "method": metodo, "params": parametros})
        return self.numero

    def pide(self, metodo, parametros, segundos=420):
        numero = self.manda(metodo, parametros)
        with self.aviso:
            self.aviso.wait_for(lambda: numero in self.respuestas or self.terminada, segundos)
            if numero not in self.respuestas:
                raise Error("hop mcp no respondió a " + metodo
                            + ("; terminó antes" if self.terminada else " a tiempo")
                            + ". Mira prueba-mcp.log en la carpeta del proyecto.")
            return self.respuestas[numero]

    def lanza(self, nombre, argumentos):
        """Pide una herramienta sin esperar su respuesta."""
        return self.manda("tools/call", {"name": nombre, "arguments": argumentos})

    def error_de(self, numero):
        """El error de una herramienta lanzada, o None mientras no lo haya."""
        resultado = (self.respuestas.get(numero) or {}).get("result") or {}
        return json.dumps(resultado, ensure_ascii=False) if resultado.get("isError") else None

    def usa(self, nombre, argumentos, segundos=420):
        respuesta = self.pide("tools/call", {"name": nombre, "arguments": argumentos}, segundos)
        if "error" in respuesta:
            raise Error(nombre + ": " + json.dumps(respuesta["error"], ensure_ascii=False))
        resultado = respuesta["result"]
        datos = resultado.get("structuredContent")
        if datos is None:
            texto = resultado["content"][0]["text"]
            try:
                datos = json.loads(texto)
            except ValueError:
                datos = {"text": texto}
        if resultado.get("isError"):
            raise Error(nombre + ": " + json.dumps(datos, ensure_ascii=False))
        return datos

    def cierra(self, de_golpe=False):
        """Cierra la entrada, como hace un agente al terminar, y dice cuánto tarda el proceso.

        De golpe, le manda la señal que reciben los programas al cerrar la ventana de su terminal.
        """
        inicio = time.time()
        if de_golpe:
            os.killpg(self.proceso.pid, signal.SIGHUP)
        else:
            self.proceso.stdin.close()
        try:
            self.proceso.wait(30)
        except subprocess.TimeoutExpired:
            self.proceso.kill()
            return None
        finally:
            self.registro.close()
        return time.time() - inicio


def en_marcha():
    """Los flujos de esta prueba que el servidor tiene en marcha, según su propia página."""
    credencial = base64.b64encode(("cluster:" + clave).encode()).decode()
    peticion = urllib.request.Request(
        "http://%s:%d/hop/status/?xml=Y" % (args.servidor, args.puerto),
        headers={"Authorization": "Basic " + credencial})
    abre = urllib.request.build_opener(urllib.request.ProxyHandler({})).open
    texto = abre(peticion, timeout=20).read().decode("utf-8", "replace")
    pares = re.findall(
        r"<(?:pipeline_name|workflowname)>([^<]*)</(?:pipeline_name|workflowname)>.*?"
        r"<status_desc>([^<]*)</status_desc>", texto, re.S)
    return [nombre for nombre, estado in pares if nombre.startswith("prueba-") and estado in VIVOS]


def espera(condicion, segundos, pausa=0.2):
    limite = time.time() + segundos
    while time.time() < limite:
        if condicion():
            return True
        time.sleep(pausa)
    return condicion()


def componente(tipo, nombre, **propiedades):
    operacion = {"operation": "add_component", "plugin_id": tipo, "name": nombre}
    if propiedades:
        operacion["properties"] = propiedades
    return operacion


def configura(mcp):
    def guarda(tipo, nombre, objeto, servidor=None):
        argumentos = {"type": tipo, "name": nombre, "object": objeto}
        if servidor:
            argumentos["server"] = servidor
        previa = mcp.usa("hop_mutate_metadata", argumentos)
        if previa["target_exists"]:
            # Puede cambiar respecto a la última vez, por ejemplo si el servidor tiene otra dirección
            argumentos["expected_sha256"] = previa["old_sha256"]
        mcp.usa("hop_mutate_metadata", dict(argumentos, apply=True))

    guarda("server", SERVIDOR, {
        "hostname": args.servidor, "port": str(args.puerto), "username": "cluster",
        "password": "${%s}" % VARIABLE})
    prueba = mcp.usa("hop_test_connection",
                     {"type": "server", "name": SERVIDOR, "timeout_seconds": 60})
    if not comprueba(prueba.get("status") == "success", "El servidor responde y acepta la contraseña",
                     json.dumps(prueba, ensure_ascii=False)):
        raise Error("Sin el servidor no se puede seguir.")

    carpeta = {"dataLoggingInterval": 2000, "executionInfoLocation": {
        "local-folder": {"rootFolder": "${user.home}/hop-audit"}}}
    guarda("execution-info-location", AUDITORIA, carpeta)
    guarda("execution-info-location", AUDITORIA, carpeta, SERVIDOR)
    guarda("execution-info-location", AUDITORIA_REMOTA, {"executionInfoLocation": {
        "remote-location": {"server": SERVIDOR, "location": AUDITORIA}}})
    for tipo in ("pipeline", "workflow"):
        guarda(tipo + "-run-configuration", EN_SERVIDOR, {
            "engineRunConfiguration": {"Local": {}}, "executionInfoLocationName": AUDITORIA})
        guarda(tipo + "-run-configuration", SERVIDOR, {"engineRunConfiguration": {"Remote": {
            "hop_server": SERVIDOR, "run_config": EN_SERVIDOR, "export_resources": True}}})
    guarda("rdbms", "memoria", {"rdbms": {"H2": {
        "databaseName": "mem:prueba", "port": "", "username": "sa"}}})
    prueba = mcp.usa("hop_test_connection", {
        "type": "execution-info-location", "name": AUDITORIA_REMOTA, "timeout_seconds": 60})
    comprueba(prueba.get("status") == "success", "La auditoría del servidor se lee desde aquí",
              json.dumps(prueba, ensure_ascii=False))


def crea_flujos(mcp):
    def flujo(ruta, *operaciones):
        return mcp.usa("hop_mutate_definition", {
            "path": ruta, "operations": list(operaciones), "apply": True})["new_sha256"]

    def workflow(ruta, hija):
        flujo(ruta, componente("SPECIAL", "Start"),
              componente("PIPELINE", "Cargar", filename="${PROJECT_HOME}/" + hija,
                         run_configuration=EN_SERVIDOR),
              {"operation": "add_hop", "from": "Start", "to": "Cargar", "unconditional": True})

    flujo("prueba-bien.hpl", componente("RowGenerator", "Filas", limit="10"),
          componente("Dummy", "Fin"), {"operation": "add_hop", "from": "Filas", "to": "Fin"})
    hija = flujo("prueba-hija.hpl",
                 componente("TableInput", "Leer", CONNECTIONNAME="memoria", SQL="SELEC 7 AS TOTAL"),
                 componente("Dummy", "Fin"), {"operation": "add_hop", "from": "Leer", "to": "Fin"})
    workflow("prueba-carga.hwf", "prueba-hija.hpl")
    flujo("prueba-sinfin.hpl",
          componente("RowGenerator", "Filas", never_ending=True, interval_in_ms="500"))
    workflow("prueba-sinfin-w.hwf", "prueba-sinfin.hpl")
    return hija


def ejecuta(mcp, ruta):
    return mcp.usa("hop_execute", {
        "path": ruta, "run_configuration": SERVIDOR, "timeout_seconds": 300})


def falla_y_corrige(mcp, sha_hija):
    bien = ejecuta(mcp, "prueba-bien.hpl")
    comprueba(bien.get("ok") is True, "Un pipeline termina bien en el servidor",
              json.dumps(bien, ensure_ascii=False))

    mal = ejecuta(mcp, "prueba-carga.hwf")
    ejecucion = (mal.get("remote") or {}).get("audit_execution_id", "")
    comprueba(mal.get("ok") is False and ejecucion,
              "Un workflow con un error falla allí y queda en la auditoría",
              json.dumps(mal, ensure_ascii=False))
    if ejecucion:
        donde = {"location": AUDITORIA_REMOTA, "execution_id": ejecucion}
        log = mcp.usa("hop_execution_log", donde).get("text", "")
        comprueba("SELEC" in log, "El log del servidor dice por qué: la consulta está mal escrita",
                  log[-1200:])
        diagnostico = json.dumps(mcp.usa("hop_diagnose_execution", donde), ensure_ascii=False)
        comprueba("Leer" in diagnostico and "Syntax error" in diagnostico,
                  "El diagnóstico dice qué paso falló, «Leer», y por qué", diagnostico)
        historia = mcp.usa("hop_execution_history", {"location": AUDITORIA_REMOTA, "limit": 20})
        texto = json.dumps(historia, ensure_ascii=False)
        comprueba("prueba-carga" in texto and "prueba-bien" in texto,
                  "El historial muestra las dos ejecuciones", texto)

    mcp.usa("hop_mutate_definition", {
        "path": "prueba-hija.hpl", "expected_sha256": sha_hija, "apply": True, "operations": [{
            "operation": "update_component", "component": "Leer",
            "properties": {"SQL": "SELECT 7 AS TOTAL"}}]})
    comprueba(ejecuta(mcp, "prueba-carga.hwf").get("ok") is True,
              "Corregido con el MCP, el mismo workflow termina bien")


def detiene(mcp):
    operacion = mcp.usa("hop_start_execution", {
        "path": "prueba-sinfin.hpl", "run_configuration": SERVIDOR, "timeout_seconds": 300})
    comprueba(espera(en_marcha, 120), "Un flujo sin fin se pone en marcha en el servidor")
    mcp.usa("hop_stop_execution", {"operation_id": operacion["operation_id"]})
    comprueba(espera(lambda: not en_marcha(), 60), "hop_stop_execution lo detiene allí",
              "Sigue en marcha: %s" % en_marcha())


def corta_sesiones():
    for herramienta, de_golpe in (("hop_execute", False), ("hop_start_execution", False),
                                  ("hop_start_execution", True)):
        for ruta in ("prueba-sinfin.hpl", "prueba-sinfin-w.hwf"):
            mcp = Sesion()
            numero = mcp.lanza(herramienta, {
                "path": ruta, "run_configuration": SERVIDOR, "timeout_seconds": 300})
            arranca = espera(lambda: en_marcha() or mcp.error_de(numero), 120)
            problema = mcp.error_de(numero)
            tardo = mcp.cierra(de_golpe)
            parado = espera(lambda: not en_marcha(), 15)
            comprueba(
                arranca and not problema and parado and tardo is not None,
                "Sesión %s a mitad de %s con %s: no queda nada en marcha"
                % ("terminada de golpe" if de_golpe else "cerrada", ruta, herramienta),
                problema or "arrancó: %s; el proceso tardó %s s; en marcha: %s"
                % (bool(arranca), tardo, en_marcha()))


def guarda_clave(ruta):
    """Pide la contraseña sin mostrarla y la deja en el archivo de variables del entorno de Hop."""
    if os.path.exists(ruta):
        with open(ruta, encoding="utf-8") as archivo:
            datos = json.load(archivo)
    else:
        os.makedirs(os.path.dirname(ruta), mode=0o700, exist_ok=True)
        datos = {}
    una = getpass.getpass("Contraseña del Hop Server de la HP Mini: ")
    if not una:
        sys.exit("Está vacía. No se ha guardado nada.")
    if not una.isascii():
        sys.exit("Hop Server no admite la ñ ni las tildes en su contraseña. No se ha guardado nada.")
    datos["variables"] = [v for v in datos.get("variables", []) if v.get("name") != VARIABLE]
    datos["variables"].append(
        {"name": VARIABLE, "value": una, "description": "Hop Server de la HP Mini"})
    nuevo = ruta + ".nuevo"
    with open(os.open(nuevo, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "w",
              encoding="utf-8") as archivo:
        json.dump(datos, archivo, indent=2, ensure_ascii=False)
    os.replace(nuevo, ruta)
    print("Guardada en " + ruta)


def main():
    global args, clave, reloj
    casa = os.path.expanduser("~")
    lee = argparse.ArgumentParser(description="Prueba el MCP contra un Hop Server de otro equipo.")
    lee.add_argument("--guarda-clave", action="store_true",
                     help="pide la contraseña del servidor y la guarda en el archivo del entorno")
    lee.add_argument("--hop", help="carpeta de Hop 2.20 con el conector instalado")
    lee.add_argument("--servidor", help="dirección de la HP Mini en tu red")
    lee.add_argument("--puerto", type=int, default=8181)
    lee.add_argument("--entorno", default="casa", help="entorno de Hop con la contraseña")
    lee.add_argument("--proyecto", default=os.path.join(casa, "prueba-hp-mini"))
    lee.add_argument("--variables", default=os.path.join(casa, ".config/hop-mcp/casa.json"),
                     help="archivo del entorno, de donde se lee la contraseña sin mostrarla")
    args = lee.parse_args()
    args.variables = os.path.expanduser(args.variables)
    if args.guarda_clave:
        return guarda_clave(args.variables)
    if not args.hop or not args.servidor:
        lee.error("faltan --hop y --servidor")
    args.hop = os.path.abspath(os.path.expanduser(args.hop))
    args.proyecto = os.path.abspath(os.path.expanduser(args.proyecto))
    with open(args.variables, encoding="utf-8") as archivo:
        clave = next(v["value"] for v in json.load(archivo)["variables"] if v["name"] == VARIABLE)
    # Solo los archivos que crea esta prueba, para poder repetirla
    for nombre in os.listdir(args.proyecto):
        if re.fullmatch(r"prueba-[a-z-]+\.(hpl|hwf|log)", nombre):
            os.remove(os.path.join(args.proyecto, nombre))

    inicio = reloj = time.time()
    try:
        mcp = Sesion()
        print("Conector %s" % mcp.version)
        configura(mcp)
        sha_hija = crea_flujos(mcp)
        falla_y_corrige(mcp, sha_hija)
        detiene(mcp)
        mcp.cierra()
        corta_sesiones()
    except Error as problema:
        comprueba(False, "La prueba no pudo seguir", problema)
    except OSError as problema:
        comprueba(False, "No se pudo hablar con el servidor o con hop mcp", problema)
    print("\n%s en %d s" % ("Todo correcto" if not fallos else "%d fallos" % len(fallos),
                            time.time() - inicio))
    sys.exit(1 if fallos else 0)


if __name__ == "__main__":
    main()
