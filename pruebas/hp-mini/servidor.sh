#!/usr/bin/env bash
# Prepara y arranca un Hop Server de prueba en un equipo Linux con Java 21. No necesita sudo.
#
#   bash servidor.sh instala            descarga Apache Hop 2.20.0, lo verifica y lo deja en ~/hop-server
#   bash servidor.sh clave              pide la contraseña del servidor, sin mostrarla, y la guarda
#   bash servidor.sh arranca [IP]       lo deja en marcha en el puerto 8181, solo en esa dirección
#   bash servidor.sh estado             dice si está en marcha y cuánta memoria usa
#   bash servidor.sh para               lo detiene
set -euo pipefail

VERSION=2.20.0
PUERTO=${PUERTO:-8181}
OPCIONES=${OPCIONES:--Xmx256m}
CARPETA=${CARPETA:-$HOME/hop-server}
HOP=$CARPETA/hop
ZIP=apache-hop-client-$VERSION.zip
ORIGEN=https://downloads.apache.org/hop/$VERSION

falla() { echo "$*" >&2; exit 1; }
hay() { command -v "$1" > /dev/null; }
procesos() { pgrep -f "org\.apache\.hop\.www\.HopServer [^ ]+ $PUERTO\$" || true; }

baja() {
  if hay curl; then curl -fL --retry 3 -o "$2" "$1"; else wget -O "$2" "$1"; fi
}

instala() {
  hay java || falla "Falta Java 21. En Debian: sudo apt install openjdk-21-jre-headless"
  [ ! -x "$HOP/hop-server.sh" ] || { echo "Apache Hop ya está en $HOP"; return; }
  mkdir -p "$CARPETA"
  cd "$CARPETA"
  baja "$ORIGEN/$ZIP.sha512" "$ZIP.sha512"
  sha512sum -c --status "$ZIP.sha512" 2> /dev/null || baja "$ORIGEN/$ZIP" "$ZIP"
  sha512sum -c "$ZIP.sha512"
  if hay unzip; then unzip -q "$ZIP"; else python3 -m zipfile -e "$ZIP" .; fi
  chmod +x "$HOP"/*.sh
  echo "Instalado en $HOP"
}

clave() {
  local una otra linea
  read -rsp "Contraseña nueva del servidor: " una; echo
  read -rsp "Repítela: " otra; echo
  [ -n "$una" ] && [ "$una" = "$otra" ] || falla "No coinciden o está vacía. No se ha cambiado nada."
  [[ $una != *[![:ascii:]]* ]] || falla "Hop Server no admite la ñ ni las tildes en su contraseña. No se ha cambiado nada."
  echo "Convirtiendo la contraseña. En un equipo lento tarda más de un minuto."
  linea=$(cd "$HOP" && HOP_OPTIONS=-Xmx128m ./hop-encrypt.sh -server "$una" 2> /dev/null | grep '^OBF:' | tail -1)
  [ -n "$linea" ] || falla "Hop no pudo convertir la contraseña. No se ha cambiado nada."
  (umask 077; printf 'cluster: %s,default\n' "$linea" > "$HOP/pwd/hop.pwd.nuevo")
  mv "$HOP/pwd/hop.pwd.nuevo" "$HOP/pwd/hop.pwd"
  echo "Guardada para el usuario cluster. Si el servidor estaba en marcha, reinícialo."
}

arranca() {
  local ip=${1:-$(ip -4 route get 1.1.1.1 | sed -n 's/.* src \([0-9.]*\).*/\1/p')}
  [ -n "$ip" ] || falla "No encuentro la dirección de este equipo. Indícala: bash servidor.sh arranca 192.168.1.50"
  [ -z "$(procesos)" ] || falla "Ya hay un Hop Server en el puerto $PUERTO."
  ! grep -q 'OBF:1v8w1uh21z7k1ym71z7i1ugo1v9q' "$HOP/pwd/hop.pwd" ||
    falla "Sigue la contraseña inicial de Hop. Cámbiala antes: bash servidor.sh clave"
  cd "$HOP"
  # La dirección concreta, y no 0.0.0.0, para no abrirlo en otras redes ni en direcciones IPv6 públicas
  HOP_OPTIONS=$OPCIONES nohup ./hop-server.sh "$ip" "$PUERTO" > "$CARPETA/servidor.log" 2>&1 < /dev/null &
  echo "Arrancando. En un equipo lento puede tardar un par de minutos."
  for _ in $(seq 1 300); do
    if (exec 3<> "/dev/tcp/$ip/$PUERTO") 2> /dev/null; then
      echo "En marcha en $ip:$PUERTO"
      return
    fi
    kill -0 $! 2> /dev/null || break
    sleep 1
  done
  tail -15 "$CARPETA/servidor.log" >&2
  falla "No arrancó. Arriba está el final de $CARPETA/servidor.log"
}

estado() {
  local p
  p=$(procesos)
  [ -n "$p" ] || { echo "Detenido"; return; }
  echo "En marcha en el puerto $PUERTO"
  awk '/VmRSS/{printf "Memoria: %d MB\n", $2/1024} /VmSwap/{printf "En swap: %d MB\n", $2/1024}' "/proc/$(echo "$p" | tail -1)/status"
}

para() {
  local p
  p=$(procesos)
  [ -n "$p" ] || { echo "No estaba en marcha"; return; }
  # shellcheck disable=SC2086
  kill $p
  for _ in $(seq 1 30); do [ -n "$(procesos)" ] || { echo "Detenido"; return; }; sleep 1; done
  falla "No se detuvo en 30 segundos."
}

case "${1:-}" in
  instala | clave | estado | para) "$1" ;;
  arranca) arranca "${2:-}" ;;
  *) sed -n '2,8p' "$0" | sed 's/^# \{0,1\}//'; exit 1 ;;
esac
