#!/bin/sh
# wrtcontrol: bloqueo de sitios peligrosos por DNS. Lo escribe la app WrtControl: cámbialo o
# quítalo desde ella. Lo lanza cron cada minuto; casi siempre no hay nada que hacer. Baja una lista
# pública en formato de dnsmasq a la memoria y se la da al dnsmasq de la casa. Si algo falla (no hay
# internet, la lista llega rota, dnsmasq no arranca con ella) no bloquea nada: nunca deja sin DNS.
# En una función: sh la lee entera antes de empezar, y la app puede reescribir el fichero mientras.
main() {
S='dhcp.@SECTION@'
URL='@URL@'
STATE=/tmp/wrtc-threat-sites
FAIL=$STATE.fail
TMP=$STATE.new
LOCK=$STATE.lock

DIR=$(sed -n 's/^conf-dir=\([^,]*\).*/\1/p' '/var/etc/dnsmasq.conf.@SECTION@' 2>/dev/null | head -n 1)
[ -n "$DIR" ] && [ -d "$DIR" ] || exit 0
LIST=$DIR/wrtc_threat_sites.conf

is_on() { [ "$(uci -q get "$S.@MARK@")" = 1 ]; }
drop() {
	rm -f "$STATE" "$FAIL"
	[ -e "$LIST" ] || return 0
	rm -f "$LIST"
	/etc/init.d/dnsmasq restart
}
PORT=$(uci -q get "$S.port")
PORT=${PORT:-53}
if ! is_on || [ "$PORT" = 0 ]; then
	drop
	exit 0
fi

# Hay que bajarla si no está (al encender o tras reiniciar el router), si cambió lo permitido o si
# toca la de cada noche, en un minuto distinto en cada router. Si falla, se
# prueba cada 10 minutos, menos si la app lo acaba de encender (reescribe este fichero).
ALLOW=$(uci -q get "$S.@ALLOW@")
NOW=$(date +%s)
if [ -e "$LIST" ] && [ -s "$STATE" ] && [ "$(tail -n +2 "$STATE")" = "$ALLOW" ]; then
	AGE=$((NOW - $(head -n 1 "$STATE")))
	NIGHT=$(printf '04:%02d' $((0x$(md5sum /proc/sys/kernel/random/boot_id | cut -c 1-4) % 60)))
	if [ "$AGE" -ge 0 ] && [ "$AGE" -le 129600 ]; then
		[ "$AGE" -gt 43200 ] && [ "$(date +%H:%M)" = "$NIGHT" ] || { rm -f "$FAIL"; exit 0; }
	fi
fi
[ "$FAIL" -nt "$0" ] && [ "$(cat "$FAIL")" = "$ALLOW" ] && [ $((NOW / 60 % 10)) -ne 0 ] && exit 0

if ! mkdir "$LOCK" 2>/dev/null; then
	[ -n "$(find "$LOCK" -mmin +10 2>/dev/null)" ] && rmdir "$LOCK"
	exit 0
fi
trap 'rm -f "$TMP"; rmdir "$LOCK"' EXIT
fail() {
	printf '%s' "$ALLOW" > "$FAIL"
	logger -t wrtcontrol "Sitios peligrosos: $1"
	exit 1
}

# Sin memoria libre no se baja: dnsmasq sin memoria es la casa sin DNS. La lista que hubiera, se queda.
FREE=$(sed -n 's/^MemAvailable: *\([0-9]*\).*/\1/p' /proc/meminfo)
[ "${FREE:-@MIN_FREE_KB@}" -ge @MIN_FREE_KB@ ] || fail "poca memoria libre para la lista (${FREE} kB)"

{ wget -q -T 20 -O - "$URL" 2>/dev/null || echo '#cortada'; } | head -c @MAX_BYTES@ | tr -d '\r' > "$TMP"
tail -n 1 "$TMP" | grep -q '#cortada$' && fail 'no se pudo bajar la lista'
# Solo entran líneas "local=/dominio/": una lista rota o cambiada no puede configurar nada más.
sed -i '/^local=\/[A-Za-z0-9._-]*\/$/!d' "$TMP"
N=$(wc -l < "$TMP")
[ "$N" -ge @MIN_LINES@ ] || fail "la lista no llegó entera ($N)"
for D in $ALLOW; do
	E=$(printf '%s' "$D" | sed 's/\./\\./g')
	sed -i "/^local=\/\(.*\.\)\{0,1\}$E\/\$/d" "$TMP"
	echo "server=/$D/#" >> "$TMP"
done
# Un nombre que solo conoce esta lista: así sabe la app que está cargada, y con cuántos sitios.
echo "address=/@CANARY@/10.$((N / 65536 % 256)).$((N / 256 % 256)).$((N % 256))" >> "$TMP"
dnsmasq --test -C "$TMP" >/dev/null 2>&1 || fail 'dnsmasq no entiende la lista'

# Mientras se bajaba se pudo apagar: se mira antes de ponerla y después.
is_on || exit 0
mv "$TMP" "$LIST"
chmod 644 "$LIST"
/etc/init.d/dnsmasq restart
i=0
until nslookup -type=a -port="$PORT" @CANARY@ 127.0.0.1 2>/dev/null | grep -q '^Name:'; do
	i=$((i + 1))
	if [ $i -ge 30 ]; then
		drop
		fail 'dnsmasq no contesta con la lista, se quitó'
	fi
	sleep 1
done
if ! is_on; then
	drop
	exit 0
fi
printf '%s\n%s' "$NOW" "$ALLOW" > "$STATE"
rm -f "$FAIL"
}
main
exit
