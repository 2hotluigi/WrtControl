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

# La llave del relay, fijada. Con un puerto que no es el 22, dbclient la busca por el nombre a
# secas. sysupgrade no guarda /root/.ssh: se vuelve a escribir si falta o si cambió.
mkdir -p /root/.ssh
if ! grep -qxF "$H $HOSTKEY" "$KH" 2>/dev/null; then
	touch "$KH"
	awk -v h="$H" '$1 != h' "$KH" > "$KH.wrtc" && mv "$KH.wrtc" "$KH"
	echo "$H $HOSTKEY" >> "$KH"
fi
chmod 600 "$K"

# El relay no abre ningún puerto: el que se pide da igual. Los avisos van al registro del router.
exec dbclient -f -N -T -K 30 -o BatchMode=yes -o ExitOnForwardFailure=yes -o UseSyslog=yes \
	-i "$K" -R 443:@TARGET@ "router@$H/$P"
