#!/bin/sh
# wrtcontrol: recupera internet cuando se cae. Lo escribe la app WrtControl: cámbialo o quítalo
# desde ella. Lo lanza cron cada minuto. Si el router tenía internet y deja de tenerlo, reinicia la
# conexión (no el router), cada vez más espaciado, y apunta el corte.
# En una función: sh la lee entera antes de empezar, y la app puede reescribir el fichero mientras.
main() {
C='system.@SECTION@'
DIR=/tmp/wrtc-recover
LOCK=$DIR/lock
WAN=$DIR/wan
SINCE=$DIR/since
TRIES=$DIR/tries
NOLINK=$DIR/nolink
LAST=$DIR/last
DOWN=$DIR/down

opt() { uci -q get "$C${1:+.$1}"; }
is_on() { [ "$(opt)" = '@SECTION@' ]; }
status() { ubus call "network.interface.$1" status 2>/dev/null | jsonfilter -e "@.$2" 2>/dev/null; }
note() { logger -t wrtcontrol "Recuperar internet: $1"; }
forget() { rm -f "$SINCE" "$TRIES" "$NOLINK"; }
# Levanta lo que este script haya bajado, si la última vez se quedó a medias.
raise() {
	[ -e "$DOWN" ] || return 0
	for I in $(cat "$DOWN"); do
		ubus call "network.interface.$I" up || return 1
	done
	rm -f "$DOWN"
}
# Tres maneras de saberlo: hay redes que no dejan salir el ping y no por eso están sin internet.
online() {
	ping -c 1 -W 3 1.1.1.1 >/dev/null 2>&1 || ping -c 1 -W 3 9.9.9.9 >/dev/null 2>&1 ||
		nslookup -timeout=3 -retry=1 openwrt.org 1.1.1.1 >/dev/null 2>&1
}
# Añade a FOUND las interfaces con salida a internet por la tarjeta $1. Nunca una red de casa (en un
# punto de acceso se sale por ella: reiniciarla cortaría la casa entera) ni un túnel.
add_by_device() {
	ubus call network.interface dump | jsonfilter -e "@.interface[@.l3_device=\"$1\"]" > "$DIR/dump"
	for I in $(jsonfilter -i "$DIR/dump" -a -e '@[*].interface'); do
		case " $HOME_NETS " in *" $I "*) return ;; esac
	done
	while read -r J; do
		[ -n "$(jsonfilter -s "$J" -e '@.route[@.mask=0].mask')" ] || continue
		I=$(jsonfilter -s "$J" -e '@.interface')
		# Las que crea netifd (wwan_4 de un módem, wan_6 de un PPPoE) se reinician con la suya.
		[ "$(uci -q get "network.$I")" = interface ] || I=${I%_*}
		[ "$(uci -q get "network.$I")" = interface ] || continue
		[ "$(uci -q get "network.$I.proto")" = wireguard ] && continue
		case " $FOUND " in *" $I "*) continue ;; esac
		FOUND="${FOUND:+$FOUND }$I"
	done < "$DIR/dump"
	rm -f "$DIR/dump"
}
find_wan() {
	FOUND=
	HOME_NETS=$(opt home)
	# La que usa el kernel; si es un túnel, la siguiente ruta por defecto.
	for D in $({ ip -4 route get 1.1.1.1; ip -4 route show default; } 2>/dev/null | sed -n 's/.* dev \([^ ]*\).*/\1/p'); do
		add_by_device "$D"
		[ -n "$FOUND" ] && break
	done
	[ -n "$FOUND" ] || return
	D=$(ip -6 route get 2606:4700:4700::1111 2>/dev/null | sed -n 's/.* dev \([^ ]*\).*/\1/p' | head -n 1)
	[ -n "$D" ] && add_by_device "$D"
}

# Reiniciar cron puede matar lo que ha lanzado (procd, después de 25.12). Fuera de su grupo, no: que
# la conexión no se quede bajada a mitad de un reinicio.
echo $$ 2>/dev/null > /sys/fs/cgroup/cgroup.procs

if ! is_on; then
	[ -d "$DIR" ] && raise && rm -rf "$DIR"
	# Un cambio a medias dejó esto puesto: se quita solo. La app lo reescribe si lo enciende.
	if [ -n "$(find "$0" -mmin +10 2>/dev/null)" ]; then
		sed -i '/@SECTION@/d' /etc/crontabs/root
		rm -f "$0"
	fi
	exit 0
fi
mkdir -p "$DIR"
if ! mkdir "$LOCK" 2>/dev/null; then
	PID=$(cat "$LOCK/pid" 2>/dev/null)
	[ -d "/proc/${PID:-self}" ] && [ -z "$(find "$LOCK" -mmin +3 2>/dev/null)" ] && exit 0
	# El que lo puso ya no está, o no acaba.
	rm -rf "$LOCK"
	mkdir "$LOCK" 2>/dev/null || exit 0
fi
echo $$ > "$LOCK/pid"
trap 'rm -rf "$LOCK"' EXIT
raise

UP=$(cut -d. -f1 /proc/uptime)
# Recién encendido, o tras un rato sin que cron lo lanzara, lo de antes ya no vale.
if [ "$(opt ready)" != 1 ] || { [ -s "$LAST" ] && [ $((UP - $(cat "$LAST"))) -gt 300 ]; }; then
	forget
	if [ -n "$(opt down)" ]; then
		uci -q delete "$C.down"
		uci commit system
	fi
fi
echo "$UP" > "$LAST"

if online; then
	# Se mide con el tiempo encendido, no con el reloj, que puede cambiar de hora a mitad.
	NOW=$(date +%s)
	BEGAN=$(opt down)
	if [ -s "$SINCE" ]; then
		LASTED=$((UP - $(cat "$SINCE")))
	else
		LASTED=0
	fi
	if [ -n "$BEGAN" ] || [ "$LASTED" -ge @MIN_SECONDS@ ]; then
		N=0
		AT=0
		[ -s "$TRIES" ] && read -r N AT < "$TRIES"
		FIXED=0
		[ "$N" -gt 0 ] && [ $((UP - AT)) -le @FIXED_SECONDS@ ] && FIXED=1
		START=$((NOW - LASTED))
		# Si el router se reinició durante el corte, empezó antes de lo que él recuerda.
		[ -n "$BEGAN" ] && [ "$BEGAN" -lt "$START" ] && START=$BEGAN
		uci add_list "$C.event=$START-$NOW-$N-$FIXED"
		while [ "$(opt event | wc -w)" -gt @MAX_EVENTS@ ]; do
			uci del_list "$C.event=$(opt event | cut -d' ' -f1)" || break
		done
		uci -q delete "$C.down"
		uci commit system
		note "volvió después de $(((NOW - START) / 60)) minutos (reinicios: $N)"
	fi
	forget
	# Por dónde se sale: es lo que se reiniciará. Se mira cada vez, por si cambia.
	find_wan
	[ -n "$FOUND" ] && echo "$FOUND" > "$WAN"
	# Se guarda también para después de un reinicio del router. Y la app espera a verlo: el router
	# sabe reconocer que hay internet.
	if [ -n "$FOUND" ] && [ "$(opt ready)" != 1 ] && is_on; then
		uci set "$C.wan=$FOUND"
		uci set "$C.ready=1"
		uci commit system
	fi
	exit 0
fi

MAX=0
if [ ! -s "$WAN" ]; then
	# Sin internet desde que arrancó el router. Se intenta pocas veces: puede que ahora esté en una
	# red que no deja comprobarlo, y se cortaría una conexión que funciona.
	[ "$(opt ready)" = 1 ] || exit 0
	opt wan > "$WAN.boot"
	WAN=$WAN.boot
	MAX=4
fi
MAIN=$(cut -d' ' -f1 "$WAN")
[ "$(uci -q get "network.$MAIN")" = interface ] || exit 0
# La paró alguien a propósito.
if [ "$(status "$MAIN" autostart)" = false ]; then
	forget
	exit 0
fi
[ -s "$SINCE" ] || echo "$UP" > "$SINCE"
LASTED=$((UP - $(cat "$SINCE")))
if [ "$LASTED" -ge @FIRST_SECONDS@ ] && [ -z "$(opt down)" ] && is_on; then
	uci set "$C.down=$(($(date +%s) - LASTED))"
	uci commit system
fi
# Con el cable suelto o el módem apagado, reiniciar la conexión no arregla nada. Al volver el enlace
# se empieza a contar otra vez: el módem tarda unos minutos en tener servicio.
DEV=$(status "$MAIN" device)
DEV=${DEV:-$(uci -q get "network.$MAIN.device")}
if [ -n "$DEV" ] && [ "$(cat "/sys/class/net/$DEV/carrier" 2>/dev/null)" = 0 ]; then
	echo "$UP" > "$NOLINK"
	exit 0
fi

N=0
AT=$(cat "$SINCE")
[ -s "$TRIES" ] && read -r N AT < "$TRIES"
FROM=$AT
[ -s "$NOLINK" ] && [ "$(cat "$NOLINK")" -gt "$FROM" ] && FROM=$(cat "$NOLINK")
case $N in
0) WAIT=@FIRST_SECONDS@ ;;
1) WAIT=900 ;;
2) WAIT=1800 ;;
*) WAIT=3600 ;;
esac
[ $((UP - FROM)) -ge "$WAIT" ] || exit 0
[ "$MAX" -gt 0 ] && [ "$N" -ge "$MAX" ] && exit 0
is_on || exit 0
note "sin internet desde hace $((LASTED / 60)) minutos, se reinicia la conexión"
echo "$((N + 1)) $UP" > "$TRIES"
cp "$WAN" "$DOWN"
OK=1
# Seguidos, como /sbin/ifup: netifd la levanta en cuanto acaba de bajar.
for I in $(cat "$DOWN"); do
	ubus call "network.interface.$I" down
	ubus call "network.interface.$I" up || OK=0
done
if [ $OK = 1 ]; then rm -f "$DOWN"; else sleep 2; raise; fi
}
main
exit
