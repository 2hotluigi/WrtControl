#!/bin/sh
# wrtcontrol: bloqueo de sitios peligrosos por DNS. Lo escribe la app WrtControl: cámbialo o
# quítalo desde ella. Lo lanza cron cada minuto; casi siempre no hay nada que hacer. Baja una lista
# pública en formato de dnsmasq a la memoria y se la da al dnsmasq de la casa. Si algo falla (no hay
# internet, la lista llega rota, dnsmasq no arranca con ella) no bloquea nada: nunca deja sin DNS.
S='dhcp.@SECTION@'
URL='@URL@'
STATE=/tmp/wrtc-threat-sites
TMP=$STATE.new
LOCK=$STATE.lock

CONF=/var/etc/dnsmasq.conf.@SECTION@
DIR=$(sed -n 's/^conf-dir=\([^,]*\).*/\1/p' "$CONF" 2>/dev/null | head -n 1)
[ -n "$DIR" ] && [ -d "$DIR" ] || exit 0
LIST=$DIR/wrtc_threat_sites.conf

ALLOW=$(uci -q get "$S.@ALLOW@")
if [ "$(uci -q get "$S.@MARK@")" != 1 ]; then
	rm -f "$STATE"
	[ -e "$LIST" ] || exit 0
	rm -f "$LIST"
	/etc/init.d/dnsmasq restart
	exit 0
fi

# Hay que bajarla si no está (al encender o tras reiniciar el router), si cambió lo permitido o si
# toca la de cada noche. Si falla, se vuelve a probar cada 10 minutos.
NOW=$(date +%s)
WANT="$ALLOW"
if [ -e "$LIST" ] && [ "$(tail -n +2 "$STATE" 2>/dev/null)" = "$WANT" ]; then
	AGE=$((NOW - $(head -n 1 "$STATE")))
	[ "$AGE" -lt 0 ] || [ "$AGE" -gt 129600 ] || { [ "$AGE" -gt 43200 ] && [ "$(date +%H:%M)" = '@TIME@' ]; } || exit 0
	[ "$AGE" -gt 129600 ] && [ $((NOW / 60 % 10)) -ne 0 ] && exit 0
elif [ -e "$STATE.fail" ] && [ "$(cat "$STATE.fail")" = "$WANT" ]; then
	[ $((NOW / 60 % 10)) -eq 0 ] || exit 0
fi

mkdir "$LOCK" 2>/dev/null || { [ -n "$(find "$LOCK" -mmin +10 2>/dev/null)" ] && rmdir "$LOCK"; exit 0; }
trap 'rm -f "$TMP" "$TMP.old"; rmdir "$LOCK"' EXIT
fail() {
	printf '%s' "$WANT" > "$STATE.fail"
	logger -t wrtcontrol "Sitios peligrosos: $1"
	exit 1
}

wget -q -T 20 -O - "$URL" 2>/dev/null | head -c @MAX_BYTES@ | tr -d '\r' > "$TMP"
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

dnsmasq --test -C "$TMP" >/dev/null 2>&1 || fail "dnsmasq no entiende la lista"
[ -e "$LIST" ] && mv "$LIST" "$TMP.old"
mv "$TMP" "$LIST"
chmod 644 "$LIST"
/etc/init.d/dnsmasq restart
i=0
while [ $i -lt 30 ]; do
	sleep 1
	nslookup -type=a -port=@PORT@ @CANARY@ 127.0.0.1 2>/dev/null | grep -q '^Name:' && break
	i=$((i + 1))
done
if [ $i -ge 30 ]; then
	rm -f "$LIST"
	/etc/init.d/dnsmasq restart
	fail "dnsmasq no arrancó con la lista, se quitó"
fi
printf '%s\n%s' "$NOW" "$WANT" > "$STATE"
rm -f "$STATE.fail"
