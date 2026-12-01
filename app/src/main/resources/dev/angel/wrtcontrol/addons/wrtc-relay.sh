#!/bin/sh
# wrtcontrol: túnel de salida hacia el servidor intermedio (relay) del acceso remoto. Lo escribe
# la app WrtControl: cámbialo o quítalo desde ella. Lo lanza cron cada minuto; si el túnel ya
# está abierto, no hace nada.
K=/etc/luci-uploads/wrtc-relay.key
H='@HOST@'
P='@PORT@'
HOSTKEY='@HOSTKEY@'
KH=/root/.ssh/known_hosts

pgrep -f "^dbclient .*$K" >/dev/null && exit 0

# Por IPv4 si el relay la tiene. Hay nombres de DNS dinámico que publican una IPv6 que no llega al
# relay (la del propio router de delante): dbclient prueba las direcciones de una en una y se
# quedaría minutos esperando esa antes de probar la IPv4. Sin IPv4, el nombre, como siempre.
T=$H
case "$H" in
*[!0-9.]*)
	A=$(nslookup -type=a "$H" 2>/dev/null | awk '/^Name:/ { n = 1 } n && /^Address: / && $2 !~ /:/ { print $2; exit }')
	[ -n "$A" ] && T=$A
	;;
esac

# La llave del relay, fijada. Con un puerto que no es el 22, dbclient la busca por la dirección a
# secas. sysupgrade no guarda /root/.ssh: se vuelve a escribir si falta o si cambió (también si
# cambió la IP del relay: las líneas viejas con su llave se quitan).
mkdir -p /root/.ssh
if ! grep -qxF "$T $HOSTKEY" "$KH" 2>/dev/null; then
	touch "$KH"
	awk -v t="$T" -v k="$HOSTKEY" '$1 != t && ($2 " " $3) != k' "$KH" > "$KH.wrtc" && mv "$KH.wrtc" "$KH"
	echo "$T $HOSTKEY" >> "$KH"
fi
chmod 600 "$K"

# El relay no abre ningún puerto: el que se pide da igual. Los avisos van al registro del router.
exec dbclient -f -N -T -K 30 -o BatchMode=yes -o ExitOnForwardFailure=yes -o UseSyslog=yes \
	-i "$K" -R 443:@TARGET@ "router@$T/$P"
