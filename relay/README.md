# Relay del acceso remoto

Servidor intermedio para entrar al router desde fuera de casa sin abrir puertos ni instalar nada
en el router. Es un servidor SSH que solo junta extremos:

```
teléfono ──SSH (direct-tcpip)──▶ relay ◀──SSH (dbclient -R)── router
   └──────────── HTTPS al uhttpd del router, certificado fijado ────────────┘
```

- El **router** sale hacia el relay con `dbclient -R` (Dropbear, que trae cualquier OpenWrt). Cron
  lo vuelve a abrir si se cae. No se abre ningún puerto en el relay: este recuerda la conexión.
- El **teléfono** entra con su llave y pide un canal hasta su router. El relay lo une con un canal
  `forwarded-tcpip` sobre la conexión del router, que lo entrega a `127.0.0.1:443`.
- Por dentro va el HTTPS del router: el relay no ve las peticiones, las respuestas ni la
  contraseña.

## Protocolo

Usuarios de SSH (solo llaves ed25519):

| Usuario | Cómo entra | Qué puede hacer |
|---|---|---|
| `router` | su llave | `tcpip-forward` (lo que manda `dbclient -R`; el puerto que pida da igual) |
| `phone` | su llave | `direct-tcpip` con host = ID de su router (el puerto da igual); `invite@wrtcontrol` |
| `alta` | contraseña = código de un solo uso | una petición `enroll@wrtcontrol` |

Nada más: ni sesiones, ni shell, ni canales hacia otros destinos. El relay pregunta cada 30 s si el
otro lado sigue ahí y cierra las conexiones mudas. Si un router vuelve a conectar, la conexión
vieja se cierra.

**Alta.** `wrtc-relay invite` da un código (vale una hora por defecto) y un enlace
`wrtc-relay://servidor:puerto?c=CÓDIGO&k=HUELLA`. Con la huella, el teléfono comprueba que habla
con este relay y no con otro. Por el usuario `alta` manda:

```json
{"router_key": "ssh-ed25519 …", "phone_key": "ssh-ed25519 …", "name": "Casa"}
```

y recibe `{"router_id": "…"}` o `{"error": "invalid_code" | "invalid_key" | "key_in_use"}`. Si el
alta sale bien, el código queda gastado; si falla por las llaves, sigue valiendo. Las dos llaves las crea el teléfono: la del
router se escribe en el router (en el formato de Dropbear, que no lee el de OpenSSH).

**Otro teléfono.** Un teléfono ya dado de alta pide `invite@wrtcontrol` y recibe
`{"code": "…", "expires": "…"}`: un código de 15 minutos que, por `alta`, solo admite
`phone_key` y lo ata al mismo router.

Los códigos son 12 caracteres en base32 de Crockford (60 bits; al teclearlos, la O vale por 0 y la I
y la L por 1). Solo se guarda su hash. Cada IP que acumula 20 fallos en 10 minutos (códigos malos o
saludos SSH fallidos) queda bloqueada hasta que pasen.

## Desplegar

Hace falta Docker con Compose y un nombre que apunte al servidor (DNS dinámico si la IP cambia).

```sh
cp .env.example .env      # pon el nombre:443 por el que se llega desde internet
docker compose up -d --build
```

- Escucha en el puerto 2443 con la red del anfitrión (así ve la IP real de cada conexión). En el
  router de delante, reenvía el **443** de internet al **2443** del servidor: el 443 es el que
  menos redes bloquean.
- Los datos (llave del relay, routers, teléfonos) están en el volumen `relay-data`. **Si se pierde
  la llave, cambia la huella y routers y teléfonos dejan de fiarse del relay**: guarda una copia
  (`docker volume ls` da su nombre completo, `<carpeta>_relay-data`; luego
  `docker run --rm -v <volumen>:/d alpine tar -C /d -cf - . > relay-data.tar`).
- Watchtower no lo actualiza: reiniciarlo corta a los routers (vuelven solos en menos de un
  minuto). Para actualizar: `git pull` y otra vez `docker compose up -d --build`.

## Administrar

```sh
docker exec wrtc-relay wrtc-relay invite [-ttl 1h]   # código para dar de alta un router
docker exec wrtc-relay wrtc-relay list               # routers, si están conectados, y sus teléfonos
docker exec wrtc-relay wrtc-relay revoke ID          # quita un router con sus teléfonos
docker exec wrtc-relay wrtc-relay revoke SHA256:…    # quita un teléfono
docker exec wrtc-relay wrtc-relay hostkey            # llave y huella del relay
docker exec -i wrtc-relay wrtc-relay add-router < llave.pub   # alta de un router por su llave, sin código
docker exec wrtc-relay wrtc-relay probe ID           # ¿se llega a la web del router por su túnel?
```

`probe` abre un canal hasta la web del router y lo cierra: Dropbear solo lo confirma si conectó
con ella, así que dice si el camino funciona de punta a punta. No habla TLS: el relay no ve el
contenido. `add-router` da de alta un router sin teléfono
(los teléfonos se añaden con un código de teléfono); lo usa `RelayVmTest`.

La administración va por un socket Unix en el volumen: solo quien puede entrar en el contenedor.

## Desarrollo

```sh
go vet ./... && go test -race ./...
```

`relay_test.go` levanta el relay y hace de router (como `dbclient -R`) y de teléfonos con el
cliente SSH de Go. La CI (trabajo `relay`) pasa las pruebas y construye la imagen. El lado del
router lo prueba `RelayVmTest` (app/) contra OpenWrt en QEMU, con el relay en marcha en el PC.
