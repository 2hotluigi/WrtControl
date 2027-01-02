# Cómo funciona

Qué hace WrtControl en el router, función por función: qué lee, qué escribe y cómo se
deshace. Para quien quiera revisar la app antes de darle acceso a su router, o colaborar.

## Estructura

| Paquete | Qué hace |
|---|---|
| `ubus` | Cliente JSON-RPC. Distingue sesión caducada de permiso denegado (`-32002` es ambiguo y se resuelve con `session.access`). Renueva la sesión automáticamente, con un solo login aunque haya llamadas concurrentes. Abre sesiones aparte para los cambios. |
| `openwrt` | Modelos y llamadas tipadas (`system`, `network.interface`, `luci-rpc`, `uci`, `file`). `buildDeviceList` combina vecinos y concesiones DHCP, incluido el caso de Windows, que usa en DHCPv6 la MAC de otra tarjeta. |
| `parental` | Perfiles, pausas, horarios y filtro de contenido: cómo se guardan, qué configuración de fw4 y dnsmasq generan y cómo se aplican sin arriesgar el acceso (ver abajo). |
| `addons` | Paquetes opcionales: instalarlos (como la página Software de LuCI), SQM, UPnP, DNS dinámico, el servidor WireGuard del acceso remoto y las claves (X25519 en Kotlin). |
| `data` | Router guardado en DataStore. La contraseña y la clave del acceso remoto se guardan cifradas con AES-GCM y una clave del Android Keystore. `RouterTransport` decide si cada conexión va directa o por el túnel. `RouterMonitor` es la única fuente de lo que se lee del router para enseñarlo (ver "Lo que se lee del router"). |
| (raíz) | `Txt.kt`: un texto para el usuario sin `Context` (recurso y datos), que devuelve la lógica y resuelve la interfaz; en las pruebas JVM, `TestStrings` lo lee de `values/`. |
| (raíz) | `Errors.kt`: el texto de cualquier error para el usuario (qué pasó y qué hacer), sin nombres de clase ni códigos. Los errores escritos para el usuario implementan `UserFacing` y se muestran tal cual. |
| `res/values*` | Textos de la interfaz: español en `values/strings_<área>.xml` (el idioma por defecto, `tools:locale="es"`) e inglés en `values-en/`. `HardcodedTextTest` falla si una pantalla vuelve a llevar un texto fijo; la lógica devuelve `Txt`. |
| `ui` | Compose + Material 3 con la cara propia de la app ("Cobalto", en `Theme.kt`): azul cobalto para la marca y lo que se toca, Manrope (va dentro de la app) y verde, ámbar y rojo solo para decir cómo está algo. No usa el color dinámico de Android: se ve igual en todos los teléfonos. Las pantallas miran las lecturas de `RouterMonitor` (`watchAsState`), que se detienen cuando la app pasa a segundo plano. |

### Lo que se lee del router

Cada dato que enseña la app (el aparato, la carga, las redes, los equipos, los perfiles, los
paquetes) es una lectura compartida, un `Feed` de `RouterMonitor`:

- **Se pide una vez aunque lo miren varias pantallas**, al ritmo de la que lo quiere más a menudo, y
  solo mientras alguna lo mira (`watch`). Con la app en segundo plano no se llama al router.
- **Lo último leído se guarda**: al cambiar de pestaña se ve al momento y solo se vuelve a pedir si
  ya es viejo.
- **Unas lecturas aprovechan otras** (`fresh`): los equipos necesitan las redes y usan las que
  acaba de leer "Estado" en vez de pedirlas otra vez.
- **Tras un cambio** se marca lo leído como caducado (`refresh`) y se vuelve a leer ya. Si había
  una lectura a medias, es de antes del cambio y se repite.
- **Al cambiar de sesión** (se sale, o se entra en otro router) se olvida todo (`reset`) y lo que
  viniera de la sesión anterior no se publica.

### Uso de internet

Sin instalar nada, el router solo cuenta los bytes que han pasado por la tarjeta de la salida a
internet desde que se encendió: los `stats` de esa tarjeta en `luci-rpc getNetworkDevices` (los
mismos contadores que `/sys/class/net/<tarjeta>/statistics`). `network.device status` también los
da, pero el ACL de LuCI no deja llamarlo hasta 25.12. Se mira la tarjeta física
(`device` de la interfaz con la ruta por defecto) y no `pppoe-wan`, que se rehace en cada
reconexión y empieza de cero. Al reiniciar el router los contadores vuelven a cero.

Para ver las últimas 24 horas, 7 días o 30 días hace falta que el router lo vaya guardando. Lo
hace vnStat 2 (`luci-app-vnstat2`), que la app instala con un toque (`UsageApi`, ver `Vnstat.kt`):

- **Qué ocupa:** unos 3 MB con sus dependencias (sqlite, y libgd con las librerías de imagen que
  usan las gráficas de LuCI). La app lo ofrece si quedan al menos 4 MB libres.
- **Qué mira:** la tarjeta física de la WAN, que se añade a la lista `interface` de
  `/etc/config/vnstat` (sin quitar las que hubiera) con `applySafely`: se da por bueno cuando
  `vnstat --json f 1` la tiene.
- **Dónde guarda:** de serie en `/var/lib/vnstat`, que es RAM y se pierde al reiniciar. Hay que
  cambiar `DatabaseDir` en `/etc/vnstat.conf`, que el ACL de LuCI no deja ni leer ni escribir.
  La app pone en el crontab de root (que sí deja escribir) una línea que se ejecuta una vez y se
  borra sola: para vnStat, copia la base a `/etc/wrtc_vnstat`, pone `SaveInterval 60` (una
  escritura por hora en la flash en vez de cada 5 minutos) y lo vuelve a arrancar. La app espera
  a verlo en `vnstat --showconfig` (el ACL de escritura del paquete deja `/usr/bin/vnstat` con
  cualquier argumento) y deja cron como estaba: si no estaba en marcha lo para, y si no había
  crontab, lo borra.
- **Cuidado con cron:** el de BusyBox corta la línea en el primer `#`, también dentro de comillas,
  así que la orden no lleva ninguno (`VnstatTest` lo vigila).
- **Qué se lee:** `vnstat --json h 24 -i <tarjeta>` y `--json d 30`. Llega hasta la última vez que
  vnStat guardó (cada hora), empieza cuando empezó a mirar la tarjeta y las horas o los días sin
  entrada cuentan cero.

Lo que gasta cada aparato lo cuenta nlbwmon (`luci-app-nlbwmon`, unos 250 KB), que la app también
instala con un toque (`DeviceUsageApi`, ver `Nlbwmon.kt`):

- **Cómo cuenta:** con las conexiones del cortafuegos (conntrack), por periodos (de serie, el mes
  desde el día 1). Solo TCP y UDP: un ping no cuenta. Tampoco lo que va de una red local a otra
  (`local_network`, de serie las privadas: 10/8, 172.16/12 y 192.168/16), como entrar al módem.
  Tarda hasta 30 s en contar una conexión abierta. Solo cuenta una conexión si un lado es local y
  el otro no: si lo son los dos o ninguno, la descarta.
- **IPv6 en relay:** si el router pasa a casa el prefijo IPv6 del proveedor tal cual (`ra`/`ndp` en
  `relay` en /etc/config/dhcp), la red `lan` solo tiene la ULA y las direcciones públicas de los
  aparatos no son de ninguna red local: nlbwmon no cuenta nada de su IPv6, que suele ser un tercio
  del tráfico o más. La app lo detecta (las rutas IPv6 públicas de la salida a internet, sin la
  por defecto) y ofrece "Ajustar": añade ese prefijo a `local_network` con `applySafely` y lo
  anota en `wrtc_local_network`, para quitar el viejo si el proveedor lo cambia. Lo contado se
  queda (nlbwmon lo guarda al pararse). No vale poner todo el IPv6 público (`2000::/3`): los dos
  lados serían locales y lo descartaría todo.
- **Qué se lee:** `nlbwmon-action download -g mac,ip` (su ACL lo deja). El propio router sale como
  un aparato más, con la IP de su WAN, y se quita. Lo que no se sabe de quién es sale con la MAC
  00:00:... y no es un aparato, pero puede contar en su red (abajo). Los nombres son los de Dispositivos. Los periodos guardados salen de
  `nlbwmon-action periods` (el día en que empieza cada uno) y lo de uno anterior, de
  `download -g mac,ip -t AAAA-MM-DD`: en "Quién gasta más" se puede elegir el de ahora o los dos
  anteriores. Por su fecha solo se lee lo guardado en la flash, así que el de ahora se sigue
  leyendo sin `-t` (lleva lo que hay en la RAM).
- **Dónde guarda:** de serie en `/var/lib/nlbwmon`, en RAM, y una vez al día. A diferencia de
  vnStat, se cambia por UCI: la app pone `database_directory` en `/etc/wrtc_nlbwmon` y
  `commit_interval` en `1h` con `applySafely`, y el servicio se recarga solo. Al cambiarlo empieza
  de cero, así que se hace al instalar.
- **Si se queda parado:** nlbwmon puede seguir encendido y dejar de apuntar (visto en una casa tras
  diez días encendido, con "Netlink receive failure: Out of memory" en el registro; al cambiar de
  mes, el mes nuevo quedó vacío). La app lo nota cuando el periodo lleva más de una hora empezado
  (por el reloj del router) y no tiene ni una fila, ni la del propio router, y ofrece "Reiniciar
  el contador": reinicia el servicio (`luci.setInitAction` o `rc init`), sin tocar su
  configuración; al pararse guarda lo que lleva. Límites: lo no apuntado no se recupera, y si se
  para a mitad de periodo las cifras solo se quedan quietas y la app no lo distingue de una casa
  sin uso. El tope del búfer que nlbwmon avisa al arrancar (`net.core.rmem_max`) la app no lo
  toca: no se sabe si es la causa.
- **Por red** (`NetworkUsage.kt`): con varias redes de dentro (`HomeLayout`, del cortafuegos), cada
  fila va a la red que contiene su dirección. Así salen también los meses ya guardados. Las
  direcciones de una red apagada, como la de invitados, se leen de /etc/config/network. Un IPv6 que
  no es de ninguna (en relay, el prefijo es el mismo en todas) va a la red donde ese aparato tiene
  las demás direcciones; si no es una sola, a "Sin identificar". Los teléfonos del acceso remoto no
  tienen MAC (WireGuard): suman en su red, pero no salen como aparatos. Dos Wi-Fi de la misma red
  comparten direcciones y no se pueden separar.

**Al actualizar OpenWrt**, `sysupgrade` solo conserva la configuración de los paquetes y lo que diga
/etc/sysupgrade.conf, y esas dos carpetas no son configuración de nadie. La app las apunta ahí al
instalar o configurar (`UpgradeKeep.kt`), sin tocar las demás líneas; el ACL de `luci-mod-system` lo
deja. Si ya estaban instalados y falta alguna, Uso de internet ofrece "Conservar": la app no escribe
en el router solo por abrir la pantalla. Se comprueba con `sysupgrade --list-backup`. Actualizar sin
conservar la configuración lo borra todo, también esto; y si la imagen nueva no trae los paquetes, hay
que volver a instalarlos para seguir viendo el historial.

### Con qué habla cada aparato

En la ficha de un aparato, "Con qué habla ahora" enseña sus diez destinos de fuera con más tráfico
(`FlowsApi`, ver `Flows.kt`); en Más → Uso de internet, "Con qué habla la casa" enseña los de todos
los aparatos juntos (`houseTargets`), donde la misma dirección desde varios es una sola fila que
dice cuántos son. No hace falta instalar nada: sale de `luci getConntrackList`, que el
ACL de la página de estado de LuCI (`luci-mod-status`) ya permite, más `network.rrdns lookup` para
los nombres al revés y los aparatos que ya conoce Dispositivos. Se mira cada 5 segundos.

Es una foto de las conexiones abiertas, no una cuenta del gasto, y el pie de la pantalla lo dice.
Las razones están en el código de LuCI que lo sirve (`/usr/share/ucode/luci/sys.uc`):

- **Solo los flujos vivos:** descarta los que están en `TIME_WAIT`, o sea los que acaban de
  cerrarse. Lo que empieza y acaba entre dos lecturas no se ve.
- **Un total por destino:** suma los bytes de los dos sentidos, así que no se puede separar lo que
  baja de lo que sube (para eso están vnStat y nlbwmon).
- **La dirección de verdad:** `src` y `dst` son los de la tupla original, los de antes del NAT.
- Como nlbwmon, solo cuenta lo que tiene un lado en casa y el otro fuera: lo que va al propio
  router, como las consultas al DNS de casa, llenaría la lista sin decir nada.
- Si el router no lo deja leer, la app lo dice en vez de enseñar una lista vacía, que parecería que
  el aparato no habla con nadie.
- Un aparato que cifra su propio DNS (DoT o DoH) no deja ver ningún dominio, solo direcciones: es
  justo lo que el filtro del control parental le corta a propósito.

### Qué puede hacer el router

`Capabilities` (paquete `openwrt`) dice, sin probar a hacerlo, si el router puede con cada función
de la app: **disponible**, **se instalará** (falta un paquete y la app puede instalarlo) o **no
compatible**, con el motivo y qué hacer. Sale de lo que el router cuenta de sí mismo, con llamadas
pequeñas que ya permite LuCI:

- **Los permisos de la sesión**, que rpcd devuelve al iniciar sesión: qué configuraciones se pueden
  escribir, qué comandos se pueden lanzar y qué partes de LuCI hay instaladas (un grupo por
  paquete). Como solo los da el login y cambian al instalar paquetes, se piden con un login aparte
  que no se usa para nada más. Los nombres llevan comodines como los de `fnmatch` (`SessionAcl`).
- **Los objetos de ubus que existen** (`list` de JSON-RPC, sin sesión).
- **`luci.getFeatures`**: si el cortafuegos es fw4, si hay Wi-Fi, si el DNS es dnsmasq.
- **Las radios** (`luci-rpc.getWirelessDevices`), la memoria y el espacio libre (`system.info`).

No usa el listado de paquetes, que pesa cientos de KB. Lo que el router no deja preguntar no se da
por malo. Hoy se enseña en "Estado"; la puesta en marcha guiada y las pantallas nuevas lo usarán
para no ofrecer lo que no va a funcionar.

En "Estado", cada función que el router puede usar dice además si **funciona aquí** o está **sin
probar aquí** (y entonces, si la app está probada con su versión de OpenWrt). "Funciona aquí" se
apunta en el teléfono, por router (dirección e identidad, como la copia de los perfiles), en dos
casos:

- Un cambio que la activa termina bien: el router lo aplicó, la app comprobó que funcionaba y lo
  confirmó (`RouterRepository.markVerified`, desde Familia y Funciones del router).
- Una lectura la ve en marcha, aunque la activara otro teléfono, LuCI o una versión anterior
  (`followRouter`): el acceso remoto, con su túnel levantado y algún teléfono que haya conectado;
  SQM, con una cola activa en la salida a internet; UPnP, activado y en marcha; el nombre fijo, el
  de la app al día y sin errores; el control parental, con sus reglas cargadas en fw4, y el
  filtro, además con los DNS de los perfiles en marcha. "Estado" lee los paquetes y el control
  parental cada pocos minutos para eso.

No se borra al desactivar una función: dice que en este router ha funcionado.

### Cuál es la red de casa

La app no supone que la red de casa se llama `lan`: la saca del cortafuegos (`HomeNetwork.kt`),
que es lo que la define en cualquier OpenWrt. Es la de una zona sin NAT que deja entrar al router
(`input ACCEPT`, o el de `defaults` si la zona no lo dice) y tiene un `forwarding` hacia una zona
con NAT (internet). Quedan fuera una red de invitados hecha a mano (no deja entrar al router) y las
zonas que crea la app (`wrtc…`). Si hay varias, va primero `lan`; si no hay ninguna o no se puede
leer el cortafuegos, se usa `lan`, como antes. De ahí salen la MAC que identifica al router, "Tu
Wi-Fi" y dónde se crea una red nueva. Para Dispositivos cuentan todas las redes del lado de dentro
(las zonas sin NAT, también la de invitados) menos la del acceso remoto. `HomeNetworkVmTest`
renombra `lan` a `casa` en la VM y comprueba todo esto.

Leer no tiene efectos. Lo que la app apunta a partir de lo leído (qué router es y por qué
direcciones se llega a él desde fuera, para el acceso remoto) va aparte, en `followRouter`, que
reacciona a las lecturas las haya pedido la pantalla que las haya pedido.

## Informe del router

Ajustes (el engranaje) → Router → "Compartir informe" prepara un archivo JSON con lo que la app lee del router para
saber cómo es (`DeviceReport.kt`), para que quien tenga un router que no es el nuestro lo comparta
(en un informe de router de GitHub) y la app se pruebe contra él. Solo lee; no cambia nada.

- **Qué lleva:** `system board` e `info`, `luci.getFeatures`, los objetos de ubus, los permisos de
  la sesión, `network.interface dump`, `network.device status`, `luci-rpc getNetworkDevices` y
  `getWirelessDevices`, de cada radio `iwinfo info`, `freqlist` y `txpowerlist`, el estado de
  WireGuard y UPnP, `rc list`, y las configuraciones `network`, `wireless`, `firewall`, `dhcp`,
  `system`, `uhttpd`, `dropbear`, `sqm`, `upnpd` y `ddns`. Lo que el router no deja leer va como
  error ("access denied", "status 4") sin más texto. Lleva la versión del formato
  (`REPORT_FORMAT`) y la de la app.
- **Qué no lleva:** los aparatos de la casa (concesiones DHCP, pistas de host, quién está en el
  Wi-Fi), el registro del sistema ni las redes de los vecinos (`iwinfo scan`).
- **Anonimizado** (`ReportAnonymizer.kt`, `ReportAddresses.kt`), con seudónimos coherentes para
  que el informe siga sirviendo para probar la app: lo mismo recibe siempre el mismo.
  - MAC (también en `host_<mac>`) → `02:00:00:00:xx:xx`.
  - IPv4 públicas → `203.0.113.x`. Las privadas, de bucle, máscaras… se quedan: son la estructura
    de la red.
  - IPv6: el prefijo de sitio → `2001:db8:N` o `fd00:0:N` (ULA); la subred se queda y el
    identificador de interfaz, si no es corto como `::1`, → `::a:0:0:N` (suele llevar la MAC).
  - Claves (de WireGuard y cualquier opción `*key`, `*password`, `*duid`), tokens, usuarios, el
    UUID de UPnP y las opciones de DHCPv6 en hexadecimal (`passthru`) → `secreto-N`. Las rutas de fichero (`/etc/uhttpd.key`) se quedan.
  - SSID, nombre del router, de perfiles, aparatos y teléfonos, nombres de reglas que no son de
    serie (llevan el del perfil), dominios, correos y URL (menos las de openwrt.org) → `nombre-N`.
- **Revisión final** (`ReportAnonymizer.leaks`): antes de compartir se vuelve a mirar el texto y,
  si queda una MAC, una IPv4 pública, una IPv6 sin seudónimo, una clave de WireGuard o un secreto
  tal cual, no se comparte. `DeviceReportTest` lo prueba con datos de ejemplo llenos de lo que no
  debe salir, y `DeviceReportVmTest` con un router de verdad (sin sus MAC ni sus direcciones de la
  WAN). Probado también contra el GL-MT6000 de la casa: ninguna de sus MAC, IPv6, claves, ni de
  lo del DNS dinámico apareció.

El archivo se guarda en la caché de la app y se comparte con el menú de Android (FileProvider,
`res/xml/shared_files.xml`, solo la carpeta `reports/`).

## Control parental: qué hace en el router

Cada perfil tiene un nombre, sus dispositivos (por MAC), una pausa opcional (con o sin fin),
horarios sin internet (días + hora de inicio y fin, que puede ser del día siguiente), tiempo
extra opcional, un filtro de contenido y la opción de impedir que sus dispositivos abran la
configuración del router. Además hay un ajuste para toda la red: dispositivos nuevos en
cuarentena.

También se puede dejar sin internet a un aparato suelto, esté o no en un perfil, desde
Dispositivos: 30 minutos, 1 o 2 horas, o hasta que se le devuelva ("bloqueado"). Se guarda en
los ajustes (`list paused`, la MAC sola o `MAC=hora de fin`) y es una regla MARK más, como la de
la pausa de un perfil: con `stop_date` si tiene fin, así que el router le devuelve internet solo.
Se suma a lo que diga su perfil. Al teléfono desde el que se usa la app no se le puede cortar.

**Dónde se guarda.** En `/etc/config/firewall`, en secciones `wrtcontrol_profile`,
`wrtcontrol_schedule` y `wrtcontrol_settings` que fw4 y LuCI ignoran. Así los datos y las reglas se aplican y se
revierten juntos. Todo lo de la app empieza por `wrtc_`.

**Varias versiones de la app** (varios teléfonos, o uno sin actualizar):
- Los ajustes llevan la versión del formato (`option schema`). Si falta, es la 1: así lo
  escribían las versiones anteriores.
- Al guardar, se conserva tal cual lo que la versión no conoce: opciones de perfiles, horarios y
  ajustes, y secciones de datos `wrtcontrol_*` de otros tipos.
- Si el router lo configuró una versión con un esquema más nuevo, la app solo lee: no guarda,
  no cambia la zona horaria ni restaura copias, y pide actualizarla. Se sube el esquema solo
  cuando una versión anterior no puede ignorar lo nuevo.
- Se escribe el esquema más bajo que basta para lo guardado. El 2 es el de las pausas por
  aparato (una versión anterior conservaría la lista, pero al guardar borraría sus reglas): solo
  mientras haya alguna, los teléfonos con una versión anterior quedan en solo lectura. Una pausa
  que ya venció sigue apuntada (y el esquema en 2) hasta el siguiente cambio hecho con la versión
  nueva: la app no escribe en el router por su cuenta para limpiarla.

**Cómo bloquea.**
1. Reglas MARK de fw4 por MAC (`src '*'`, `dest '*'`, `proto all`): marcan el tráfico reenviado
   de esos dispositivos durante la pausa (`stop_date` si tiene fin) o en la franja horaria
   (`weekdays`, `start_time`, `stop_time`). Una franja que cruza la medianoche se parte en dos
   reglas, porque nftables evalúa el día de la semana en cada paquete.
2. Reglas propias en un fichero que fw4 incluye en su tabla (sección `include` de tipo
   nftables). La cadena `wrtcontrol_forward` tiene prioridad -1 en el hook forward y rechaza lo
   marcado. Va **antes** de la cadena forward de fw4, que acepta primero las conexiones ya
   establecidas: así una pausa corta también un vídeo, un juego o un chat en curso.
3. El tiempo extra ("30 minutos más", "hasta el fin del horario") pone `start_date` en las
   reglas de los horarios: el router los vuelve a aplicar solo, a su hora.

**Las reglas propias** (`NftInclude.kt`) están en `/etc/luci-uploads/wrtcontrol-<versión>.nft`.
El nombre cambia con el contenido, así que `uci apply` con reversión también restaura las reglas:
vuelve a apuntar al fichero anterior, que no se borra hasta confirmar. La primera regla lleva la
versión en el comentario, para comprobar que fw4 cargó justo ese fichero. No usa sets con nombre:
fw4 recarga con `flush table`, que vacía las cadenas pero no los sets, así que una MAC quitada
seguiría dentro. Sin `{ }` vacíos, que en nftables 1.0.2 son un error de sintaxis. Contiene:

- **Cuarentena.** Lo que viene de una MAC no aprobada no sale de la red.
  - Una regla MARK de fw4 por cada zona de casa (las que reenvían hacia otra zona y tienen algún
    dispositivo) marca lo que entra por ella, y otra por cada zona con NAT marca lo que entra de
    internet. fw4 las regenera con los dispositivos de cada zona en cada recarga.
  - Se rechaza lo que lleva la marca de casa sin la de internet, y solo en el sentido en que se
    abrió la conexión. Las respuestas que llegan de internet nunca coinciden. Si una zona de casa se
    queda sin dispositivos (un Wi-Fi de invitados apagado), fw4 genera su regla sin interfaz y marca
    todo; lo que entra de internet sigue pasando, porque también lleva la otra marca: falla abierta,
    no cerrada.
  - DHCP y DNS van al router (input): el dispositivo se conecta y aparece en la app para aprobarlo.
  - La primera vez se aprueba lo que el router conoce en ese momento. Al volver a activarla, no:
    lo que se conectó mientras tanto tiene que aprobarse.
  - Un dispositivo que sale de un perfil (al borrarlo o quitarlo de él) sigue aprobado.
  - Una zona de casa sin dispositivos al aplicar (Wi-Fi apagado) queda fuera hasta el siguiente
    cambio.
  - Cubre los dispositivos nuevos y las MAC aleatorias.
- **DNS cifrado por IP.** Los perfiles con filtro no llegan por TCP ni UDP, en ningún puerto, a
  los resolutores públicos: Google, Cloudflare, Quad9, NextDNS, AdGuard, OpenDNS, CleanBrowsing,
  Mullvad y Control D. Así no pasan DoH, DoT ni DNSCrypt. El 53 ya va redirigido al router, y el
  ICMP pasa: hay equipos que comprueban la conexión con un ping a 8.8.8.8. Solo rangos dedicados a
  DNS, para no bloquear webs normales. Los intentos se cuentan y la app los muestra.
- **Corte al endurecer el filtro.** Sin esto, un vídeo de TikTok seguiría después de bloquear
  TikTok.
  - Cada conexión nueva de un perfil con filtro lleva la época del perfil en el ct mark (bits
    `0xC000`, libres en mwan3, pbr y los esquemas de DSCP habituales).
  - Al bloquear algo más cambia la época, y las conexiones TCP y QUIC abiertas antes se rechazan.
  - El dispositivo puede reconectar con la IP que tiene en caché, sin preguntar al DNS. Por eso las
    conexiones de los 90 s siguientes llevan otra marca y se cortan otra vez al acabar
    (`meta time`, hora local del router). Para entonces su caché ya caducó: las instancias DNS de
    los perfiles dan como mucho 60 s (`max_ttl`). Si el dispositivo acaba de entrar en el filtro
    (perfil nuevo, filtro nuevo o dispositivo añadido), su caché viene del DNS principal con TTL
    largos y la ventana dura 5 min y medio.
  - La época nueva nunca es la marca de una ventana anterior: lo abierto en ella se sigue cortando.
  - El resto de UDP no se toca: un flujo que reutiliza el mismo puerto (una consola) seguiría en
    conntrack mientras envíe y quedaría cortado indefinidamente.
- **Acceso al router.** Una cadena input con prioridad -1 impide a los perfiles protegidos abrir
  LuCI, entrar por SSH o usar la app (los puertos se leen de uhttpd y dropbear). Los teléfonos desde
  los que se ha usado la app quedan guardados como administradores (`list admin`) y nunca se
  bloquean, aunque el cambio lo haga otro teléfono. Se ven, se quitan y se añaden por MAC en
  Protección → "Teléfonos con WrtControl".

**Filtro de contenido (DNS), por perfil.** Va por perfil y no para toda la red: los adultos no
cargan con las reglas de los niños. Las funciones futuras (apps bloqueadas, límites por app,
reportes) también son por persona.

- **Servidor DNS propio:** cada perfil con filtro tiene su propia instancia de dnsmasq
  (`wrtc_dns_<id>` en `/etc/config/dhcp`, puerto 5301–5399), con su lista de bloqueo:
  - sitios propios;
  - servicios del catálogo (TikTok, Roblox…);
  - dominios para saltarse el filtro (resolutores DoH conocidos, el canario de Firefox, el relay
    privado de iCloud).
- **Niveles:** las consultas suben a la instancia principal (sin nivel), al DNS para familias de
  Cloudflare (`1.1.1.3`: contenido para adultos y búsqueda segura de Google, Bing y DuckDuckGo) o
  a CleanBrowsing Family (estricto: además YouTube restringido y VPN/proxys).
- **Búsqueda segura y YouTube restringido**, también sin nivel, como documenta Google:
  - secciones `cname` y `hostrecord` con `instance` (solo para esa instancia) que llevan
    `www.google.*` (los 187 dominios de Google) a `forcesafesearch.google.com` y los nombres de
    YouTube a `restrict(moderate).youtube.com`;
  - IPv4 e IPv6: con solo IPv4, la consulta AAAA se reenvía y la búsqueda segura se escapa por
    IPv6;
  - Bing y DuckDuckGo se preguntan al DNS para familias de Cloudflare, que responde con su versión
    segura;
  - antes de confirmar, la app comprueba que el DNS del perfil da las direcciones de Google.
- **Proveedor que intercepta el DNS:** si el proveedor de internet desvía las consultas a
  1.1.1.3 o a CleanBrowsing hacia su propio servidor, todo "responde" pero no se filtra nada. Antes
  de confirmar, la app comprueba que el DNS del perfil da las respuestas filtradas
  (`forcesafesearch.google.com` para www.google.com o `strict.bing.com` para www.bing.com). Si no,
  no lo activa y lo explica.
- **Sin DHCP:** cada instancia lleva secciones `dhcp` con `ignore`. Las secciones `dhcp` sin
  `instance` se aplican a todas las instancias; sin esto, una instancia nueva podría ponerse a
  repartir IP si al arrancar no detecta a tiempo el DHCP de la principal.
- **Redirección:** un `redirect` de fw4 por MAC (`family any`) le manda todo el DNS de esos
  dispositivos, por IPv4 e IPv6, al router o a cualquier servidor (8.8.8.8 incluido). Una regla
  MARK corta el DNS sobre TLS/QUIC (puerto 853).
- **Por qué así:** dnsmasq no admite políticas por cliente, y el paquete básico no trae `nftset`.
  Así funciona sin instalar nada.

**Cómo aplica los cambios** (`SafeApply.kt`):
1. Abre una sesión propia. Los cambios UCI pendientes son por sesión y el ACL de LuCI no deja
   hacer `uci revert`, así que si algo falla basta con abandonarla.
2. Comprueba que no haya otro `uci apply` sin confirmar (de LuCI o de otro teléfono). Mientras
   lo haya, rpcd devuelve esa sesión a cualquier login del mismo usuario, y la app terminaría
   confirmando un cambio ajeno.
3. Aplica con `uci apply` y reversión automática a los 60 s.
4. Verifica en el router que todo cargó:
   - con `nft --json list ruleset`, que fw4 recargó y que están exactamente las reglas esperadas;
   - con `service list`, que cada servidor DNS de perfil está en marcha;
   - con `nslookup`, que el canario da NXDOMAIN, que el DNS para familias contesta y que la
     búsqueda segura da las direcciones de Google.

   Si todo está bien, confirma. Si no, hace `uci rollback` y comprueba desde otra sesión que de
   verdad se deshizo antes de decirlo. Si el DNS para familias no responde desde el router, lo
   explica.

**Cómo se ve.** Igual en todas las pantallas (`ApplyingBanner`): qué se está haciendo y por cuál de
los tres pasos va (aplicar, comprobar, confirmar); si no funcionó, que el router lo está
deshaciendo. `applySafely` avisa de cada fase a quien haya puesto un `ApplyProgress` en el contexto
de la corrutina, así que lo siguen el control parental, los paquetes y los dispositivos sin que
cada función tenga que pasarlo. `ChangeRunner` lleva el cambio en curso de cada pantalla: uno a la
vez, con sus fases y el error en palabras.

**Vista previa.** Antes de un cambio que tiene algo que avisar, la app enseña "Esto es lo que va a
cambiar" (`ChangePreviewDialog`): qué cambia de valor (antes → después), lo que conviene saber y si
el router lo deshace solo cuando falla. No sale en cada cambio, solo cuando la vista previa trae
avisos (`ChangeRunner.propose`): fijar o soltar la dirección de un aparato, cambiar de quién es,
bloquearlo, cambiar la zona horaria del router y cambiar su contraseña (que no se deshace sola).
Ponerle nombre a un aparato o pausar a alguien un rato se hace sin preguntar.

**Actualizaciones del router.** Una actualización de firmware que conserva la configuración no
guarda `/etc/luci-uploads`. Si falta el fichero de reglas, fw4 lo ignora y la app avisa de que las
reglas no están activas. "Volver a aplicar" (o cualquier cambio) lo repone. El fichero en uso no
se reescribe nunca en su sitio: rpcd trunca y escribe, y un corte a mitad lo dejaría roto. También
avisa si faltan reglas de los perfiles, por ejemplo si se borraron desde LuCI.

**Permisos.** Solo usa lo que el ACL de LuCI ya permite y no necesita paquetes extra:
- UCI de `firewall`, `dhcp` y `system`, y lectura de `uhttpd` y `dropbear`;
- escribir y listar `/etc/luci-uploads`;
- el listado del firewall, de servicios y de interfaces de las páginas de estado;
- el `nslookup` de la página de diagnóstico;
- `luci.setPassword`, para poner contraseña al router.

**Protección del propio control.**
- **Router sin contraseña:** la app avisa (cualquiera en la red podría abrir LuCI y quitar las
  reglas) y permite ponerle una.
- **Copia en el teléfono:** la app guarda una copia de los perfiles y los ajustes por router (su
  dirección, su modelo y la MAC de su red de casa). Si el router se restablece o alguien los borra
  desde LuCI, ofrece restaurarlos, y no la sustituye hasta que el usuario la restaure o la descarte
  (o los perfiles vuelvan por otro camino).
- **Bloqueo de la app:** se puede proteger con la huella, la cara o el bloqueo de pantalla del
  teléfono. Se vuelve a pedir tras un minuto en segundo plano o si Android cierra la app; con la
  app bloqueada no se dibuja ningún diálogo (quedarían encima del candado) y la vista de apps
  recientes no enseña la pantalla.

**Hora del router.** fw4 escribe las horas en hora local y nftables las pasa a UTC al cargar las
reglas, con la zona de `/etc/TZ`. Si la zona del router no coincide con la del teléfono, la app lo
avisa y la puede cambiar. Después recarga el firewall para que las reglas se conviertan con la zona nueva.
Las horas guardadas (fin de una pausa, tiempo extra, segundo corte) son hora local: la app guarda el
desfase con el que las escribió (`time_offset`) y, si la zona cambia, también desde LuCI, las mueve
en el siguiente cambio para que sigan siendo el mismo instante.

**Compatibilidad comprobada** en el código de fw4, rpcd y nftables de 22.03 (fw4 de 2022-10-18,
nftables 1.0.2), probada en la VM con 25.12 y cada noche en la CI con 24.10, 25.12 y snapshot.
En 24.10 el ACL de LuCI no deja ver `service list`: la app no sabe si el DNS de un perfil o
miniupnpd están en marcha (lo muestra como desconocido; el DNS sí se comprueba al aplicar, con
`nslookup`), y si miniupnpd no arranca tras activarlo, no lo deshace.

**Límites conocidos.**
- Se identifica a cada dispositivo por su MAC. Si un teléfono usa una MAC aleatoria que cambia
  (la "dirección privada rotativa" de iOS, o la aleatoria no persistente de Android), se
  escapa del perfil. Hay que fijar la MAC para la red de casa.
- Con la descarga de flujos activada (flow offloading), las conexiones ya abiertas no pasan por
  la cadena forward: pueden seguir hasta cerrarse aunque se pause, se bloquee un servicio, se quite
  una aprobación o se bloquee el DNS cifrado. Las nuevas sí se bloquean. La app lo avisa.
- Si el router cambia de horario de verano, las reglas siguen con el desfase anterior hasta la
  siguiente recarga del firewall (cualquier cambio desde la app la provoca).
- Al eliminar el último perfil, la cadena `wrtcontrol_forward` queda vacía hasta que se reinicie
  el firewall: fw4 recarga con `flush table`, que vacía las cadenas pero no las borra. No hace nada.
- **Versiones distintas de la app:** una versión anterior no conoce los ajustes nuevos y, al guardar,
  los borra (cuarentena, protección, búsqueda segura...). Hay que actualizar la app en todos los
  teléfonos.
- **Cuarentena:**
  - Un dispositivo que copie la MAC de otro ya aprobado pasa como aquel.
  - El tráfico entre equipos de la misma red (el mismo bridge) no pasa por el firewall: la
    cuarentena corta internet, no la red de casa.
  - Hasta que exista el túnel, la app solo avisa de los dispositivos nuevos al abrirla.
- **Filtro de contenido:**
  - **Se puede saltar con:** una VPN o un DNS sobre HTTPS a un servidor que no esté en la lista
    de IP (el nivel estricto bloquea por DNS las VPN y proxys conocidos).
  - **Búsqueda segura:** puede ocultar también vídeos y resultados educativos, y afecta a las
    cuentas de Google Workspace que se usen en esos dispositivos.
  - **Corte al endurecer:** con solo tres marcas, una conexión que no envía nada durante varios
    cambios seguidos puede volver a coincidir con la época actual y seguir. Al pasar un dispositivo
    de un perfil con filtro a otro, sus conexiones pueden coincidir con la época nueva.
  - **Servidor DNS dentro de la LAN:** si el dispositivo usa uno (un Pi-hole en el mismo bridge),
    ese tráfico no pasa por el firewall del router y no se redirige.
  - **Caché:** los dispositivos pueden recordar respuestas anteriores hasta que caduquen, unos
    minutos.
  - **Memoria:** cada perfil con filtro usa una instancia más de dnsmasq, 1–2 MB de RAM.
  - **Privacidad:** con nivel de adultos o estricto, las consultas DNS de ese perfil pasan por
    Cloudflare o CleanBrowsing.

## Puesta en marcha

La pantalla de conexión propone la puerta de enlace de la red en la que está el teléfono (por Wi-Fi
o por cable; no con datos móviles ni con una VPN), que casi siempre es el router, y lo dice.

La primera vez que un teléfono entra en un router, antes de la app, cuatro pasos que se pueden
saltar (`SetupScreen`):

1. **Este es tu router:** nombre, modelo y versión de OpenWrt, y si la app está probada con ella.
2. **Protege tu router:** si no tiene contraseña, por qué importa y un botón para ponerla.
3. **Qué puede hacer:** cada función como disponible, "se instalará" o no compatible, con su motivo.
4. **Qué va a cambiar en tu router:** nada todavía; lo que se escriba irá marcado como de la app y
   cada cambio se deshace solo si falla.

**Añadir otro teléfono** (Ajustes → Añadir otro teléfono): un código QR con un enlace
`wrtcontrol://connect?address=192.168.1.1&user=root`. La cámara del otro teléfono lo abre con la
app, que rellena la dirección y el usuario; la contraseña se escribe a mano y nunca va en el código.
Un enlace así puede venir de cualquiera (una web, un cartel), así que solo se acepta con una IPv4
de red privada escrita tal cual: no sirve para llevar a nadie a escribir la contraseña de su router
en un servidor de internet. Si ya se está dentro de un router, se ignora. La app solo dibuja el
código (con el codificador de ZXing); leerlo es cosa de la cámara del teléfono.

Nada de esto toca el router, salvo poner la contraseña si el usuario quiere. Que ya se hizo se
apunta en el teléfono, por dirección del router: no se repite al volver a entrar, y quien ya usaba
la app con ese router no la ve.

## Luces del router: qué hace en el router

Lo mismo que la página de LEDs de LuCI (`luci-mod-system`): `luci getLEDs` dice qué luces hay
(`/sys/class/leds`) y las secciones `led` de `/etc/config/system` dicen qué hace cada una.

- **Apagarlas:** una sección `wrtc_led_N` por luz, sin disparador (`trigger none`) y a 0
  (`default 0`), y `/etc/init.d/led start`. Ese script carga las secciones en orden, así que las de
  la app, que van después, mandan sobre las del router, que no se tocan.
- **Encenderlas:** se quitan las `wrtc_led_N` y se vuelve a arrancar el script. Al empezar, restaura
  lo que guardó en `/var/run/led.state` de cada luz antes de tocarla (su disparador y su brillo), y
  después vuelve a cargar las secciones del router: cada luz hace lo de antes, también las que no
  tienen sección y siguen lo que les pone el kernel.
- Va por `applySafely`, aunque no puede dejar a nadie sin internet: basta con que el router siga
  contestando. Apagadas siguen apagadas al reiniciar, porque las secciones se quedan.

## Reparto entre núcleos: qué hace en el router

Lo mismo que LuCI en Red → Interfaces → Opciones globales: `packet_steering` en la sección
`globals` de `/etc/config/network` (sin ella, "1", lo de serie; "2", todos los núcleos; "0", sin
repartir). Al aplicarlo, `/etc/init.d/packet_steering` se recarga solo porque cambia `network`.
Va por `applySafely` y se da por bueno si las redes que estaban levantadas lo siguen, porque netifd
también se recarga.

## DNS de internet: qué hace en el router

Lo mismo que LuCI en Red → DHCP y DNS → Reenvíos, en la instancia principal de dnsmasq (la primera
sección `dnsmasq` que no es `wrtc_*`; ver `openwrt/InternetDns.kt`):

- Con un proveedor: `noresolv 1` (no usar el DNS que dio la WAN) y una línea `server` por cada
  dirección IPv4 suya. Solo IPv4: contestan también las preguntas de direcciones IPv6 y no depende
  de que el router tenga salida por IPv6. Los `server` con dominio (`/casa.lan/192.168.1.5`) se
  conservan.
- Lo que había antes se guarda en la propia sección (`wrtc_dns_noresolv`, `wrtc_dns_server`) y
  `wrtc_dns` dice qué proveedor puso la app. Al volver al del proveedor se deja como estaba. Si
  alguien lo cambia luego en LuCI, la app lo enseña como "otro".
- Antes de aplicar se pregunta `openwrt.org` al proveedor elegido desde el router (`nslookup` de
  BusyBox, que deja el ACL de diagnóstico de LuCI): si no contesta, no se toca nada. Después va por
  `applySafely` y se da por bueno si el dnsmasq del router sigue resolviendo.
- Los perfiles del control parental sin DNS para familias suben sus consultas a esta instancia, así
  que salen por el mismo proveedor; los que tienen nivel de filtro siguen yendo a su DNS para
  familias.
- "¿Mi proveedor intercepta el DNS?" pregunta desde el router a `192.0.2.1`, una dirección de
  documentación (RFC 5737) donde no hay ningún servidor. Si llega respuesta, alguien entre el
  router e internet contesta todas las consultas del puerto 53 y elegir otro servidor no cambia
  nada: hace falta DNS cifrado. Si no llega, se mira que el router tenga internet antes de decir
  que no intercepta.

### DNS cifrado (DNS sobre HTTPS)

Con https-dns-proxy (`luci-app-https-dns-proxy`, unos 100 KB con libcurl ya en el router; ver
`openwrt/EncryptedDns.kt`, `openwrt/DohRouter.kt`):

- Al instalarse arranca solo con Cloudflare y Google, cambia los `server` de **todas** las
  instancias de dnsmasq (también las de los perfiles del control parental, que se saltarían su DNS
  para familias) y redirige el DNS de la LAN en el cortafuegos (`force_dns`), por delante de las
  redirecciones de los perfiles. La app lo para y lo desactiva nada más instalarlo (`stop` deja
  dnsmasq como estaba con sus `doh_backup_*`) y fija `force_dns 0` y `dnsmasq_config_update '-'`:
  no vuelve a tocar dnsmasq ni el cortafuegos. Nada más instalar, rpcd se recarga y ubus puede decir
  que `uci` no existe: se espera.
- Quita las dos instancias de serie y usa la suya, `wrtc_doh`, en `127.0.0.1:5153`, con las IPv4 del
  proveedor como `bootstrap_dns`. Las que haya puesto alguien con otra dirección se quedan.
- La instancia principal de dnsmasq pasa a `server 127.0.0.1#5153` (con la misma copia de lo de
  antes que el DNS normal y `wrtc_dns_proto https`). Va por `applySafely`: después de aplicar se
  activa y arranca https-dns-proxy, y se da por bueno si contesta en el 5153 y el router resuelve. Si
  no, se deshace y se vuelve a parar.
- **Vigilante.** Si el DoH deja de contestar, la LAN se queda sin DNS (comprobado cortando el 443) y
  el paquete no vuelve solo: su comprobación de salud viene comentada. La app deja
  `/etc/luci-uploads/wrtc-dns-watch.sh` y una línea en el crontab que lo lanza cada minuto. Si el
  DoH falla 3 minutos seguidos y el router sí tiene internet (contesta el proveedor sin cifrar),
  vuelve al DNS de antes, marca `wrtc_dns_fallback` (la app lo avisa) y lo apunta en el registro;
  cuando el DoH contesta otros 3 minutos, lo devuelve. No hace nada si la sección ya no está en DNS
  cifrado de la app. Al dejar de cifrar se quitan el script, su línea y el servicio.

## Con quién habla el router por la app

Sin encender nada, con nadie nuevo. Para decir en Inicio y en el widget si hay internet, la app hace
que el router pregunte a los DNS de salida que ya usa (`openwrt/UpstreamDns.kt`): los `server` de
dnsmasq y, sin `noresolv`, los del proveedor. Vale una respuesta con una dirección de internet o, si
el DNS es público, un ping a ese mismo DNS. Las funciones que sí salen a alguien más (listas, DNS
elegido, DNS dinámico) lo cuentan en su sección.

Límite: si el DNS de salida es el del módem, puede seguir contestando de memoria unos minutos después
de un corte, y en ese rato Inicio aún dice que hay internet.

### Con quién habla el router y cuándo

El teléfono solo habla con el router (y, con DNS dinámico o el servidor intermedio, con el que tú
elijas). El router sale a alguien nuevo solo con estas funciones encendidas:

| Función | Quién sale | A quién | Qué ve ese alguien |
|---|---|---|---|
| Sitios peligrosos | Router, cada madrugada | jsDelivr (la lista de HaGeZi) | La dirección de internet de la casa |
| Protección contra amenazas | Router (banIP), cada madrugada | Quienes publican las listas que usa banIP | La dirección de internet de la casa |
| DNS de internet | Router | Cloudflare, Google, Quad9 o AdGuard, el que elijas | Qué sitios se abren en casa |
| Filtro para familias de un perfil | Router | Cloudflare o CleanBrowsing | Qué sitios abren los aparatos de ese perfil |
| Búsqueda segura de un perfil | Los aparatos del perfil | Google y YouTube, en su modo restringido | Lo mismo que ya veían |
| DNS dinámico | Router y teléfono | DuckDNS, dynv6 o deSEC, el que elijas | La dirección de internet de la casa |
| Instalar un paquete | Router | Los servidores de paquetes que tenga configurados (los de OpenWrt) | La dirección de internet de la casa |
| Servidor intermedio | Router y teléfono | Tu propio servidor | Que el router está encendido |

`OutsideContactsTest` vigila que el código no nombre ninguna dirección de internet que no esté
declarada en esa prueba: añadir una obliga a declararla y a ponerla en esta tabla. Ve direcciones web
(`https://…`) e IP de internet; un nombre suelto sin `https://` no lo ve. Los rangos de DNS cifrado
de `parental/NftInclude.kt` están en el código para bloquearlos, no para hablar con ellos.

## Recuperar internet solo: qué hace en el router

Sin paquetes (ver `openwrt/Recovery.kt`, `openwrt/RecoveryApi.kt` y el script en
`app/src/main/resources/.../wrtc-recover.sh`).

- **Qué pone.** `/etc/luci-uploads/wrtc-recover.sh`, una línea en el crontab que lo lanza cada minuto y
  la sección `wrtc_recover` en `/etc/config/system`, con `applySafely`. Se da por bueno cuando el
  script apunta `ready`: ha visto internet y sabe por dónde se sale. Apagarlo lo quita todo.
- **Cómo sabe si hay internet, sin preguntar a nadie nuevo.** Solo a quien el router ya usa. Primero a
  sus DNS de salida (los `server` de dnsmasq y, sin `noresolv`, los del proveedor), por el nombre de su
  servidor de hora: vale si la respuesta trae una dirección de internet. Si el DNS es público o es el
  cifrado de la app, con eso basta; si no contesta, un ping a ese mismo DNS. Si el DNS es de la red
  local (el módem), que puede contestar de memoria, manda una pregunta de hora (`ntpd -w`, sin tocar el
  reloj) a los servidores de hora que ya usa; el DNS local solo cuenta por sí solo si la hora no ha
  contestado nunca. `sh wrtc-recover.sh probe` dice el veredicto sin tocar nada.
- **Qué reinicia.** La interfaz de la ruta por defecto que usa el kernel (y la de IPv6), con
  `network.interface.<nombre> down` y `up`, como `/sbin/ifup`. A los 5 minutos, y si no vuelve, 15 y 30
  minutos después, una hora después y, si sigue igual, cada 6 horas.
- **Qué no toca.** Una red de casa (en un punto de acceso se sale a internet por ella: la app no deja
  encenderlo), un túnel WireGuard, una conexión parada a propósito, ni nada mientras no haya enlace.
  Si el router arranca ya sin internet, lo intenta cuatro veces y espera.
- **Nunca deja la conexión bajada.** Apunta lo que baja antes de bajarlo; si se corta a mitad, lo levanta
  en la siguiente vuelta. Se sale del grupo de procesos de cron, que después de 25.12 se mata entero al
  reiniciarlo.
- **Los cortes** se guardan en esa sección (los 10 últimos), así que se conservan al reiniciar y al
  actualizar OpenWrt. Son un par de escrituras en la flash por corte, y ninguna si no los hay.
- **Límites conocidos:** si el módem es el DNS y los servidores de hora dejan de contestar con internet
  funcionando, lo toma por un corte (de ahí el tope de reinicios). Y netifd marca igual una conexión parada a mano y la de un módem 4G que se rindió
  tras un fallo. Esa última tampoco la levanta.
- **Por qué no watchcat:** en 24.10 solo baja y sube la tarjeta de red, que con PPPoE no vuelve a
  conectar; solo pregunta con ping; y al instalarse arranca en un modo que reinicia el router.

## Protección contra amenazas: qué hace en el router

Con banIP (`luci-app-banip`, 1,7 MB con sus dependencias; ver `openwrt/Threats.kt`,
`openwrt/ThreatsApi.kt`). Hacen falta 256 MB de memoria.

- **Qué bloquea.** banIP baja listas públicas y pone sus reglas en una tabla propia de nftables
  (`inet banIP`), aparte de la de fw4 y de las del control parental. En las dos direcciones, `feodo`,
  `spamhaus` (`drop` en 24.10) y `threat`; solo lo que sale de casa, `hagezi`; solo lo que llega de
  fuera, `cinsscore` y `dshield`. Son unas 45.000 direcciones y tardan unos 15 s en cargar en la VM.
- **Qué apaga de lo que trae de serie.** El bloqueo de quien falla la contraseña de LuCI o de SSH
  (`ban_loglimit 0`, `ban_autoblocklist 0`): dejaría fuera al dueño por equivocarse. Y los límites de
  conexiones nuevas para toda la casa (`ban_synlimit`, `ban_udplimit`, `ban_icmplimit`), que cortarían
  un servidor propio.
- **En 24.10** (banIP 1.5.6) no apunta los bloqueos en el registro, porque ahí el límite de apuntes
  va en la regla que corta y dejaría pasar lo que insiste mucho; `ban_feedreset` hace que `hagezi`
  corte todos los puertos, y `ban_deduplicate 0` evita que una lista de salida vacíe una de entrada.
  Además, si no tiene apuntada la tarjeta de red de internet (`ban_dev`), la primera vez procesa cada
  lista dos veces a la vez y `hagezi` puede quedarse vacía: la app la deja apuntada.
- **Si falta una lista** (no se pudo bajar), la tarjeta lo dice: compara `ban_feed` con las reglas
  cargadas. `feodo` no cuenta, porque hay días que viene vacía.
- **El acceso remoto no se bloquea.** Los puertos de WireGuard van en `ban_allowflag`: la dirección de
  un móvil se comparte y podría estar en una lista. Se vuelven a escribir al dar acceso remoto.
- **Encender y apagar** va por `applySafely`: se da por bueno si carga alguna lista y el router sigue
  resolviendo nombres; si no, se deshace y banIP se queda parado. Para arrancarlo se usa `stop` y
  `start`: mientras carga, `restart` lo rechaza.
- **Actualización.** Una línea en el crontab (`wrtc_banip`) recarga las listas de madrugada, en un
  minuto al azar. Al apagar se quita.
- **Lo que lleva cortado** se lee de los contadores de las reglas con `nft --terse --json list
  ruleset`, que LuCI ya permite. Cuenta paquetes, no intentos, y vuelve a cero al recargar las listas.
- **Qué aparato fue** (`openwrt/ThreatLog.kt`). Desde 25.12, banIP apunta en el registro del router cada
  bloqueo de salida (como mucho uno por segundo) con el aparato, el destino y la lista. La app junta los
  del mismo aparato al mismo sitio. No guarda nada más: al reiniciar el router se borran.
- **Permitir** (`openwrt/ThreatPermitsApi.kt`) añade la dirección a `/etc/banip/banip.allowlist` con una
  marca (`# wrtc_permit` o `# wrtc_night`) y recarga banIP, que mientras tanto sigue bloqueando lo demás.
  La línea del crontab borra de madrugada los `wrtc_night` antes de actualizar las listas. Justo después
  de cargar, banIP rechaza órdenes unos segundos y `rc init` no lo dice: se insiste hasta que su fichero
  de estado (`/var/run/banIP/banIP.runtime.json`) cambia. Si no llega a empezar, la lista vuelve a como
  estaba. En 24.10 no se ofrece.
- Un banIP configurado fuera de la app se enseña, pero no se toca.

## Sitios peligrosos: qué hace en el router

Sin paquetes (ver `openwrt/ThreatSites.kt`, `openwrt/ThreatSitesApi.kt` y el script en
`app/src/main/resources/.../wrtc-threat-sites.sh`).

- **Memoria.** No depende del tamaño del router, sino de la memoria libre al encenderlo: hacen falta
  32 MB. Medido en la VM de 128 MB: cargar la lista gasta 17 MB de pico y deja 13 MB ocupados, y
  renovarla de madrugada pide otros 13 MB mientras dura. Si en ese momento quedan menos de 16 MB libres,
  el script no la baja, lo apunta en el registro y deja la lista que hubiera.

- **Qué bloquea.** La lista "Threat Intelligence Feeds" pequeña de Hagezi, en formato de dnsmasq: unos
  125.000 sitios de estafas, suplantaciones y virus, no anuncios. El dnsmasq principal contesta que no
  existen. Los perfiles con DNS para familias preguntan a otro servidor y no pasan por ella.
- **Cómo llega.** La app deja `/etc/luci-uploads/wrtc-threat-sites.sh` y una línea en el crontab que lo
  lanza cada minuto. Baja la lista si no está (al encender o tras reiniciar el router), si cambió lo
  permitido o de madrugada, y si falla la reintenta cada 10 minutos; si no, no hace nada. Va en la memoria, en el `conf-dir` de dnsmasq.
- **Nunca deja sin DNS.** Solo entran líneas `local=/dominio/`, se comprueba que haya llegado entera y que
  dnsmasq la entienda, y si dnsmasq no contesta con ella se quita. Sin lista no se bloquea nada.
- **Encender, apagar y permitir** cambian `wrtc_threat_sites` y `wrtc_threat_allow` en la sección de
  dnsmasq, con `applySafely`. Se da por bueno cuando resuelve `wrtc-threat-sites.test`, un nombre que solo
  conoce la lista, a `10.x.y.z` con el número de sitios.
- **Permitir** quita el sitio y lo que cuelga de él de la lista, y añade `server=/sitio/#` por si lo
  bloqueado es el nombre de encima.
- **Por qué no adblock-fast:** tarda 2 minutos en preparar la misma lista en la VM (así, 17 s), deja
  cambios de `dhcp` sin confirmar y pregunta por un dominio de su autor.

## Reiniciar y restablecer: qué hace en el router

En Ajustes, con los mismos permisos que LuCI (`openwrt/RouterPower.kt`). Son lo único que deja la
casa sin internet a propósito, así que no pasan por `applySafely` (no hay nada que deshacer) y
cada uno pide confirmación:

- **Reiniciar:** `system.reboot` (grupo `luci-mod-system-reboot`). La app apunta cuánto llevaba
  encendido el router y pregunta `system.info` cada 5 s: ha vuelto cuando lleva encendido menos
  que antes (así no confunde el router que aún se está apagando con el que ya arrancó). La sesión
  de rpcd se pierde al reiniciar y el cliente entra solo con la contraseña guardada. Pasados 4
  minutos avisa de qué mirar (las luces, desenchufarlo) y sigue esperando hasta 20.
- **Restablecer de fábrica:** `/sbin/firstboot -r -y` por `file.exec`, lo mismo que el botón de
  LuCI (grupo `luci-mod-system-flash`). Borra la partición de ajustes y reinicia. El router casi
  nunca contesta a la llamada: se reinicia sin terminarla, así que un corte cuenta como que empezó;
  si dice que no (sin permiso, o el comando sale con error), no se ha borrado nada y se cuenta. La
  confirmación pide marcar "Entiendo que se borra todo" y, si se está fuera de casa, avisa de que
  después solo se podrá entrar desde casa. En cuanto empieza, el teléfono olvida lo que sabía del
  router: el acceso remoto (el router borra su lado), la puesta en marcha (se vuelve a ofrecer) y
  qué funciones se vieron funcionando. Sale a la pantalla de conexión con un aviso de cómo volver
  a entrar. La copia de los perfiles se queda: si se vuelve a entrar con la misma dirección, se
  ofrece restaurarlos.

Si el ACL no deja (el usuario no tiene esos grupos), la fila lo dice y no se puede tocar.

## Wi-Fi: qué hace en el router

"Tu Wi-Fi" son las redes de punto de acceso unidas a la red de casa (ver "Cuál es la red de casa") en
`/etc/config/wireless`, una por radio. La app les pone a todas el mismo nombre, clave y seguridad
(el aparato elige la banda) y enciende o apaga cada una con su `disabled`; no apaga la radio, que
puede servir a otras redes. Si una radio no tiene red de casa, la crea (`home_<radio>`). Las demás
redes (invitados, modo cliente, malla) no se tocan.

- **Seguridad.** WPA2/WPA3 (`sae-mixed`) por defecto; también solo WPA3 (`sae`), solo WPA2 (`psk2`)
  o sin contraseña (`none`, que borra la `key`). Lo necesita un `wpad` con SAE, que traen los
  routers desde 23.05 (`wpad-basic-mbedtls`).
- **Quién hay conectado.** Con `iwinfo assoclist` de cada red (el ACL de LuCI lo deja), para
  decir antes de guardar cuántos aparatos se van a desconectar.
- **Cómo se aplica.** Con `uci apply` y reversión: se confirma cuando `luci-rpc
  getWirelessDevices` dice que cada radio está levantada, sin cambios pendientes y emitiendo (o
  no) la red con el nombre nuevo. Si el teléfono que hace el cambio está en ese Wi-Fi, se queda
  fuera hasta que vuelva a entrar con los datos nuevos: el plazo del router pasa de 1 a 3 minutos
  y la app sigue intentando confirmar mientras tanto. Si no vuelve a tiempo, el router lo deshace.
  Para volver a entrar sin buscar la red en Ajustes, desde que empieza el cambio la app ofrece
  "Guardar en este teléfono": en Android 11 o más, `ACTION_WIFI_ADD_NETWORKS` abre el diálogo del
  sistema con la red ya rellenada (WPA2/WPA3 se guarda como WPA2, que entra igual); antes, abre
  los ajustes de Wi-Fi.

- **País.** El `country` de cada radio dice qué canales y cuánta potencia permite la ley. Sin él
  el router usa "00" (el mundo), lo más restrictivo: en el GL-MT6000, 20 dBm y casi todo 5 GHz
  solo para escuchar. La app avisa si falta, propone el del teléfono (red móvil, SIM o idioma; sin
  permisos) y ofrece la lista del propio router (`iwinfo countrylist`, que el ACL de LuCI deja
  leer). Lo pone en todas las radios a la vez. Las que estaban emitiendo se reinician y tienen que
  volver a estar levantadas tres comprobaciones seguidas; si alguna no vuelve (su canal no está
  permitido en ese país), el router lo deshace. Con una radio de 5 GHz en un canal de radar (52 a
  144) o en `auto`, se espera 3 minutos en vez de 1, porque el router escucha un minuto antes de
  emitir. `WifiVmTest` lo prueba contra un router con radios de verdad (la VM de la CI no tiene y
  allí se salta): en el GL-MT6000, 246 países y el cambio confirmado en unos 3 s.

- **Velocidad y alcance (el ancho del canal).** Es el `htmode` de cada radio ("HE80": Wi-Fi 6 a
  80 MHz). La app no enseña el número: en 2,4 GHz ofrece 20 MHz ("más alcance y menos cortes",
  lo recomendado) o 40; en 5 GHz, 80 MHz ("equilibrado", lo recomendado) o 160 ("máxima velocidad
  cerca del router"). Solo lo que la radio admite según `iwinfo info`, y conservando el estándar
  que tenía (HE, VHT, HT). A 160 MHz el router siempre pisa canales que comparte con radares:
  escucha un minuto antes de emitir, así que se le dan 3 minutos; hace falta el país (sin él la
  opción sale apagada) y, si el canal no está en un bloque donde quepan (36 a 64 o 100 a 128), se
  pasa al 36. Se aplica con la misma reversión que el país.

- **Canal.** "Buscar el más libre" pide al router que escanee (`iwinfo scan`, 2 a 4 s; funciona
  aunque no emita nada, y con el Wi-Fi encendido puede ir a tirones mientras) y cuenta cuánto
  estorban las redes de alrededor en los canales que tiene sentido usar: en 2,4 GHz el 1, el 6 y
  el 11 (un vecino estorba a los que tiene a menos de 5 canales, más cuanto más cerca y más
  fuerte); en 5 GHz el 36 y el 149, los bloques sin radares (el 36 y el 100 si la radio va a 160
  MHz), contando las redes de todo el bloque. Solo propone canales que el país permite (`iwinfo
  freqlist`) y solo si el otro está al menos un 20 % más libre. Las redes propias (repetidores,
  otros puntos de acceso) cuentan como vecinas. En la casa de pruebas, con los Deco en el 5 y en
  el 40, propuso el 11 y el 149. Un detalle del kernel: sin país, el 149 es "solo escuchar",
  pero deja de serlo en cuanto el router oye a otro punto de acceso emitiendo ahí.

- **Potencia.** El `txpower` de cada radio, en tres niveles: toda (quita la opción, y el router
  usa el tope que permita el país), media (6 dB por debajo del tope: una cuarta parte de la
  potencia) o baja (12 dB). El tope lo dice `iwinfo txpowerlist` (20 dBm en el GL-MT6000 sin
  país). Bajarla sirve cuando el Wi-Fi llega de sobra o hay otros puntos de acceso propios cerca.
- **Conectados ahora.** Bajo las bandas, quién hay en cada una (con el nombre que usa
  Dispositivos) y cómo lo oye el router: señal muy buena (-55 dBm o más), buena (hasta -67),
  justa (hasta -75) o débil. Sale del mismo `iwinfo assoclist`; los de peor señal, primero.
- **Horario.** Franjas sin Wi-Fi ("de 23:00 a 07:00, de domingo a jueves"), con el mismo
  diálogo que los horarios del control parental. Lo hace cron, que trae cualquier OpenWrt: el ACL
  de LuCI deja escribir `/etc/crontabs/root` y reiniciar cron (su página "Tareas programadas"). La
  app escribe ahí un bloque propio entre dos comentarios `# wrtcontrol` y respeta las demás
  líneas: las franjas tal como se eligieron y, sacadas de juntarlas, una línea `wifi down` por
  cada hora de apagar y una `wifi up` por cada hora de encender (cron usa la hora local del
  router). `wifi down` apaga todas las radios, también el Wi-Fi de invitados, sin tocar la
  configuración: aunque se recargue el Wi-Fi sigue apagado, y al reiniciar el router (un corte de
  luz de noche) vuelve a emitir. Guardar no apaga nada en el momento: empieza en la próxima hora
  de apagar. Si el horario nuevo dice que ahora toca Wi-Fi y estaba apagado, lo enciende, y
  dentro de una franja la app ofrece "Encender ahora" (`/sbin/wifi up`, que el ACL de LuCI
  permite). `WifiScheduleVmTest` lo prueba en las VM de la CI y en el GL-MT6000.
- **Wi-Fi que dan otros aparatos.** Si el router no emite y el teléfono está por Wi-Fi en una red
  cuya puerta de enlace es el router (lo dice Android sin pedir permisos), ese Wi-Fi lo da otro
  aparato de la casa (repetidores, mesh en modo punto de acceso). Entonces la app no avisa de
  "Wi-Fi apagado": lo explica, en Inicio → Wi-Fi y en la tarjeta del Wi-Fi de Inicio.

La puesta en marcha pide el país en un paso propio si el router tiene Wi-Fi y alguna radio está
sin él (el mismo cambio que en Inicio → Wi-Fi, con su reversión). Con el país sin poner, el GL-MT6000 emitió bien en 2,4 GHz (canal 1) y en 5 GHz (canal 36).

## Wi-Fi de invitados: qué hace en el router

Una red aparte para las visitas (Inicio → Invitados): tienen internet, pero no ven los
aparatos de casa ni pueden entrar al router. Todo lo que crea la app se llama `wrtcguest…`:

- **network.** Un puente vacío (`br-wrtcguest`) y la interfaz `wrtcguest`, con dirección fija
  en una /24 privada que no choque con ninguna red del router (192.168.99.1 si está libre).
- **dhcp.** Su reparto de direcciones, de 2 horas.
- **firewall.** La zona `wrtcguest`: rechaza todo lo que va al router salvo DHCP y DNS, y solo
  reenvía hacia internet. Una regla rechaza antes lo que vaya a direcciones privadas
  (10/8, 172.16/12, 192.168/16): si el router cuelga de otro (doble NAT), la red de delante
  tampoco se ve.
- **wireless.** Una red por radio encendida, unida a `wrtcguest` y con `isolate` (los invitados
  tampoco se ven entre sí). Siempre con contraseña (WPA2/WPA3); la app propone una de 10
  letras y cifras fáciles de dictar.

La app enseña un código QR (`WIFI:T:WPA;S:…;P:…;;`) que la cámara de cualquier teléfono
entiende. Apagarlo deja de emitir (`disabled` en sus redes) y conserva lo demás, con su nombre y
su contraseña, para la próxima visita. Crear o cambiar sus redes reinicia las radios, así que
el Wi-Fi de casa se corta unos segundos: la app lo avisa antes. Se aplica todo de una vez con
`uci apply` y reversión: se confirma cuando las radios han vuelto, cada una emite (o no) la red
y la interfaz está levantada.

Con el control parental: los invitados no son "red de casa" (la cuarentena no los toca y no se
pueden meter en un perfil), y al guardar se recalculan los servidores DNS de los perfiles para
que no repartan direcciones en la red nueva.

`GuestVmTest` lo prueba con tráfico real contra un router con radios (la VM de la CI no tiene y
allí se salta). En el GL-MT6000, un cliente enganchado al puente recibió dirección, resolvió
nombres y salió a internet, y no pudo abrir la web del router (por ninguna de sus direcciones)
ni la del módem que tiene delante.

"Borrar el Wi-Fi de invitados" quita todas las secciones `wrtcguest…` de network, dhcp,
firewall y wireless de una vez, con la misma reversión que crearlo; después se recalculan los
servidores DNS de los perfiles, como al guardarlo.

Límites: sin IPv6 para los invitados (ver el ROADMAP: hace falta un prefijo delegado para
probarlo); no usa una radio apagada (encenderla pondría a emitir también las otras redes que
tuviera); el Wi-Fi de casa todavía no tiene su QR.

## Dispositivos: qué hace en el router

Tocando un aparato se le pone nombre, se le fija la dirección y se dice de quién es.

- **Encenderlo** (Wake-on-LAN) con `luci-app-wol` (unos 20 KB con `etherwake`), que la ficha ofrece
  instalar si falta y el gestor de paquetes lo deja. Sale si el aparato no está en línea. Manda
  `etherwake -i <puente de casa> <MAC>`: en 25.12 por `luci.wol exec` y en 24.10, que no tiene ese
  objeto, por `file exec` de `/usr/bin/etherwake`, los dos en el ACL del paquete. No cambia nada
  en el router.

- **Dónde se guarda.** En las secciones `host` de `/etc/config/dhcp`, las "concesiones estáticas"
  de LuCI: lo ven todos los teléfonos con la app. Las que crea la app se llaman `host_<mac>` (no
  `wrtc_…`: esas son del control parental, que borra las que no reconoce).
- **El nombre** va en una opción propia, `wrtc_name`, que dnsmasq no mira: admite espacios y
  acentos ("Tele de la sala"). En `name`, que es un nombre de DNS, un nombre así impediría
  arrancar a dnsmasq. Si la reserva la hizo LuCI con su `name`, ese vale de nombre mientras no se
  ponga otro, y la app no lo toca.
- **La dirección fija** es la opción `ip` de siempre, con la dirección que el aparato tiene ahora:
  no hay que escribirla. Se rechaza antes de tocar nada si no es de una red de casa, es la del
  router o ya está reservada para otro.
- **Cómo se aplica.** Con `uci apply` y reversión: dnsmasq se reinicia al tocar `dhcp`, y solo se
  confirma si sigue en marcha y contesta (`nslookup localhost`). Al quitar el nombre y la
  dirección, la sección de la app se borra; la de LuCI se queda.
- **En línea o no.** Con la tabla de vecinos (`ip -4 neigh show` e `ip -6 neigh show`, los dos
  comandos que el ACL de LuCI deja ejecutar para su página de estado): contesta (en línea), sigue
  en la tabla sin tráfico reciente (sin actividad) o no está (desconectado). Si el router no deja
  verla, no se dice nada. Los aparatos con nombre o dirección guardados salen en la lista aunque
  no estén, sin contar como conectados ni esperar aprobación.
- **De quién es.** Lo mismo que marcarlo en el perfil de esa persona (Familia).
- **Los que no dicen su nombre.** A un aparato sin nombre (ni puesto por ti ni dicho por DHCP) el
  router se lo pregunta por mDNS, directamente a él en el puerto 5353, con el `nslookup` de
  BusyBox que el ACL de LuCI deja ejecutar: primero su nombre de equipo y, si no, el del primer
  servicio que anuncie y suela llevar uno (Google Cast, AirPlay, una impresora). No hay que
  instalar nada en el router ni estar en el Wi-Fi de casa. Se pregunta aparte, sin frenar la
  lista, a 8 aparatos como mucho por vuelta, y a quien no contesta se le vuelve a preguntar a los
  10 minutos. Solo a los que están en línea: preguntar a uno dormido o que se acaba de ir haría
  que el router lo buscase y saliera "en línea" por la propia pregunta. Lo que contesta el aparato solo se enseña (limpio y recortado): no se guarda en el
  router ni vuelve a él como argumento.

Límites: "sin actividad" no distingue un aparato dormido de uno que se acaba de ir (el router
tarda en olvidarlo). Un aparato con MAC privada que la cambie pierde su nombre y su dirección.
mDNS resuelve pocos: medido en una casa, de 4 aparatos sin nombre contestó uno (una caja de tele
con Google Cast); una cámara no tiene mDNS y dos no contestan a preguntas directas. De un
Chromecast sale su modelo, no el nombre que se le puso (va en un texto que BusyBox no enseña).

## Apartar aparatos: qué hace en el router

En la ficha de un aparato, "Apartar de la red de casa" hace que el router le dé una dirección de
otra red (con la casa en 192.168.8.x, la 192.168.9.x) sin cambiarlo de Wi-Fi ni de cable. Sirve
aunque el Wi-Fi lo emitan otros puntos de acceso: lo único que cambia es lo que reparte el router
(`openwrt/Apart.kt`, `openwrt/ApartApi.kt`).

- **network.** La interfaz `wrtcapart`: una segunda dirección del router sobre el mismo puente de
  la red de casa. La red es la /24 siguiente a la de casa que no choque con ninguna del router.
- **dhcp.** Su reparto `wrtcapart_pool`, solo de direcciones reservadas (`dynamicdhcp 0`): nadie
  entra en esa red sin que lo elijan. Cada apartado es la reserva de siempre (la sección `host`
  de "Dispositivos") con una dirección de esa red; su nombre se conserva.
- **firewall.** Nada. fw4 agrupa por dispositivo y el puente ya es de la zona de casa: los
  apartados salen a internet y les valen las mismas reglas, control parental incluido.

El aparato cambia de red cuando vuelve a pedir dirección (al reconectarse o al renovar). Al
devolver a casa el último apartado se quitan la interfaz y el reparto. Se aplica con reversión: si
dnsmasq deja de contestar o la red de casa se cae, el router lo deshace solo.

Límites, a propósito en este primer paso:

- Solo separa la numeración. Lo que va de un apartado a uno de casa pasa por el router en vez de
  ir directo, pero el router lo deja pasar: se siguen viendo.
- No es un aislamiento de seguridad ni lo será por este camino: comparten cable y Wi-Fi, y un
  aparato que se ponga a mano una dirección de casa habla directo con los demás.
- Un aparato con la dirección puesta a mano no pide nada al router y no cambia.
- Si en la red hay otro servidor DHCP que se adelante al router, el aparato recibe lo que ese le dé.
- El consumo por aparato (nlbwmon) cuenta las redes que tiene apuntadas: lo de los apartados puede
  no salir hasta que se añada su red.

## Paquetes y acceso remoto: qué hace en el router

**Instalar.** Igual que la página "Software" de LuCI: llama con `cgi-exec` (cgi-io) a
`/usr/libexec/package-manager-call` (24.10 en adelante, apk u opkg) o a `opkg-call` (22.03 y
23.05). `file.exec` no sirve: rpcd lo corta a los 30 s. El ACL de `opkg-call` solo deja
`update *`, así que se le pasa el mismo argumento que pone LuCI. La app actualiza las listas,
instala el paquete de LuCI (que arrastra el resto y trae los permisos con los que la app lo
configura) y explica en castellano los fallos típicos: sin espacio, sin internet, kernel de
otra versión, otro programa instalando. netifd solo carga protocolos nuevos al arrancar: tras
instalar WireGuard se reinicia la red (`luci.setInitAction`; si el ACL de LuCI ya no lo deja, como
en algunas compilaciones de 25.12.6 y en snapshot, `rc init`, que es lo que usa LuCI ahora).

**Deshacer.** El ACL de LuCI no incluye `uci rollback` (solo `apply` y `confirm`). Si un cambio no
funciona, la app deja de confirmarlo y espera, como LuCI, a que el router lo deshaga solo al vencer
el plazo (60 s), y lo comprueba. Para comprobarlo abre una sesión nueva: mientras el cambio siga
pendiente, rpcd devuelve la misma sesión del cambio, así que hasta que la sesión es otra no está
deshecho aunque la configuración ya parezca la de antes. Esto vale también para el control parental:
antes daba el cambio por "sin confirmar" aunque el router sí lo deshacía.

rpcd da también la sesión de un cambio pendiente a la app si se cierra a mitad y vuelve a entrar.
Cuando el router lo deshace, esa sesión se queda con los cambios como pendientes y la app los vería
puestos. La sesión compartida nunca prepara cambios: si en los dos minutos siguientes a entrar
tiene alguno (`uci changes`), la app la abandona.

**SQM y UPnP.** Se leen y cambian en `/etc/config/sqm` y `/etc/config/upnpd`, con reversión.
- SQM se da por bueno si el router sigue respondiendo unos 10 s después de aplicarlo: procd lo
  recarga un segundo después y run.sh tarda unos segundos más. Una velocidad absurda podría dejar
  fuera a la app si entra por el túnel. La cola puede ir en el dispositivo de la WAN o en el que
  tiene debajo (eth1 bajo pppoe-wan).
- UPnP se da por bueno cuando miniupnpd está en marcha o parado según toque. Si alguien paró el
  servicio, no queda disparador de recarga, así que se arranca a mano. Hasta 24.10, el ACL de LuCI
  no deja ver `service list`: se arranca o se para a mano y basta.
- Los puertos abiertos salen de `luci.upnp` y se cierran con `delete_rule`. Si la IPv4 de la WAN es
  privada o de CGNAT, se avisa de que UPnP no puede abrir nada hacia internet.

**Servidor WireGuard.** Secciones que empiezan por `wrtcvpn` (no por `wrtc_`, que el control
parental borra si no las reconoce):
- `network`: la interfaz `wrtcvpn` (puerto UDP 51820 o el siguiente libre, una /24 privada que no
  choque con las del router) y un par `wireguard_wrtcvpn` por teléfono, con su clave pública, una
  precompartida y su dirección /32.
- `firewall`: la zona `wrtcvpn`, que no reenvía a ningún sitio. Desde ella solo se llega a la web
  del router (puertos de uhttpd). Además, reglas que dejan entrar el UDP del túnel por la WAN y por
  las redes de casa (en casa, la app también entra por el túnel). Las reglas se llaman "WrtControl
  acceso remoto · …" y no "WrtControl · …": esas las da por suyas el control parental.
- netifd no vuelve a configurar una interfaz si solo cambian sus pares (que son secciones aparte):
  al añadir o quitar un teléfono con el servidor ya puesto, la app la reinicia con `/sbin/ifup`,
  como el botón "Reiniciar" de LuCI, y comprueba en `wg show` (o, en 22.03 sin `getWgInstances`,
  que la interfaz se levantó después) que el kernel tiene los pares nuevos. Así un teléfono quitado
  deja de entrar en el momento. Los pares añadidos desde LuCI se dejan y se cuentan aparte.
- La web del túnel: si uhttpd escucha en todas las IPv4, la app va a la dirección del router en el
  túnel; si solo escucha en una (la de la LAN, para no verse desde la WAN), va a esa. Si solo escucha
  en IPv6 o en 127.0.0.1, no se activa y se explica por qué.
- La clave privada del router la genera el propio router (`luci.wireguard generateKeyPair`). La
  del teléfono se genera en el teléfono (X25519 de TweetNaCl en Kotlin, comprobado con el RFC 7748
  y con `wg pubkey`) y no sale de él.

**DNS dinámico.** Las secciones `wrtcontrol` (IPv4, si la de la WAN es pública) y `wrtcontrol6`
(IPv6, si el router tiene una global) de `/etc/config/ddns`, con DuckDNS, dynv6, deSEC o una URL
propia. Con las dos, el nombre tiene registro A y AAAA y se llega desde redes solo IPv4 y solo IPv6;
con CGNAT solo queda la IPv6. Se publica la dirección de la interfaz que la tenga (la wan6 o, si solo
hay prefijo delegado, la de la LAN, que netifd da en `ipv6-prefix-assignment`). Hasta 24.10 ddns no
es un servicio de procd: aplicar no lo recarga, así que la app lo reinicia y mira el pid en
`luci.ddns`. Del registro de ddns-scripts se sacan la última IP enviada y el último fallo posterior.

ddns-scripts solo actualiza la familia de cada sección: el otro registro se queda como estuviera
(DuckDNS pone un A con la IPv4 de quien crea el nombre; tras pasar a CGNAT queda la IPv4 de antes), y
los clientes que prefieren IPv4, como WireGuard en Windows, van a una dirección que no es la de casa.
Por eso, al guardar, el teléfono avisa él mismo al proveedor por internet (no por el túnel) con las
direcciones que va a publicar el router y borra la otra familia: DuckDNS con `clear=true` y después
las buenas, deSEC con el valor vacío (`myipv4=`) y dynv6 con `ipv4=-` (el AAAA no se puede borrar por
su API: se avisa). Si el proveedor rechaza el nombre o el token, no se toca el router; si no se llega
a él, se configura igual y se avisa. Con una URL propia no se sabe cómo, y no se hace.

**El túnel en la app.** `tunnel/` es wireguard-go con la pila TCP/IP de gVisor (netstack): no hay
interfaz TUN ni VPN de Android, así que no choca con otra VPN del teléfono y solo la app pasa por
él. Abre un puerto en 127.0.0.1 que lleva cada conexión TCP a la web del router por el túnel.
`RouterTransport` (OkHttp: `socketFactory`, `dns` e interceptor):
- Sin acceso remoto en el teléfono, todo va directo, como siempre.
- Con acceso remoto, todo va por el túnel, también en casa. El saludo de WireGuard comprueba que al
  otro lado está nuestro router. Una conexión directa solo comprueba que algo contesta en esa IP: en
  una red ajena con la misma (192.168.1.1 en un hotel), la sesión y la contraseña irían sin cifrar a
  otro aparato.
- Busca el router de una dirección en una, cada una con un túnel nuevo, hasta que hay saludo. En
  Wi-Fi o cable empieza por la dirección de casa (en casa responde enseguida); después prueba el
  nombre del DNS dinámico (IPv6 antes) y las últimas direcciones públicas vistas, que la app apunta
  cada vez que lee el router.
- Si el túnel no sube (p. ej. tras actualizar el firmware, que borra WireGuard), va directo para no
  dejar la app sin router en casa, y no lo reintenta durante 30 s.
- La URL no cambia: solo cambia a dónde se conecta el socket.
- Lo quita tras 90 s sin usarlo (nunca con peticiones en marcha) y si deja de haber saludos durante
  más de 200 s (el router cambió de dirección): la siguiente petición lo vuelve a buscar.
- Para quitar el acceso de este mismo teléfono, la app pasa a la conexión directa: al quitarlo, el
  router corta el túnel por el que habría que comprobarlo. Por eso solo se puede desde casa.
- El acceso remoto guardado va con el router para el que se creó (modelo y MAC de la LAN), no solo
  con su dirección: otro router en 192.168.1.1 tiene su propia clave.

**Acceso por el relay (en construcción, sustituirá a WireGuard).** El router sale hacia el servidor
intermedio (`relay/`) con `dbclient -R` y el teléfono entra por él hasta la web HTTPS del router: sin
instalar nada ni abrir puertos en casa. El ACL de LuCI no deja ejecutar `dbclient`, pero sí escribir
en `/etc/luci-uploads/` y en el crontab, así que `RelayApi` deja:
- `/etc/luci-uploads/wrtc-relay.key`: la llave del router en el formato de Dropbear (no lee la de
  OpenSSH), en binario por `file write` con `base64`. Modo 0600.
- `/etc/luci-uploads/wrtc-relay.sh`: abre el túnel si no lo está (`pgrep`), con la llave del relay
  fijada en `/root/.ssh/known_hosts` (con un puerto que no es el 22, dbclient la busca por el
  nombre a secas; sysupgrade no guarda `/root/.ssh` y el script la vuelve a escribir). El túnel
  lleva lo que llega a la web HTTPS según `uhttpd.listen_https` (`127.0.0.1:443` casi siempre).
- Un bloque `# wrtcontrol: acceso remoto por el relay` en el crontab que lanza el script cada
  minuto, junto al del horario del Wi-Fi y respetando lo demás. Si el enlace se queda mudo,
  dbclient lo nota a los ~90 s (`-K 30`) y cron lo vuelve a abrir.

Al activarlo, la app espera (hasta 100 s: cron lo lanza al minuto siguiente) a que el registro del
router diga `Authentication succeeded` (con `log read`; en 24.10 el ACL de LuCI no lo deja y se
lee con `/usr/libexec/syslog-wrapper`, como la página del registro de LuCI) y el túnel esté en la lista de procesos
(`luci.getProcessList`). Si no, lee del registro por qué (la llave del relay no coincide, el relay
no reconoce al router, no lo encuentra por su nombre o no llega), lo explica y deja el router como
estaba: crontab byte a byte, sin ficheros y cron como lo encontró. Al quitarlo, borra el bloque,
cierra el túnel con `/bin/kill` (solo procesos que empiezan por `dbclient` y llevan su llave) y
borra los ficheros. `RelayVmTest` lo comprueba contra un relay de verdad, que llega a la web del
router por el túnel (y no llega con la web parada: dbclient solo confirma el canal si conecta).

**El teléfono con el relay.** `tunnel/relay.go` (en el AAR, junto a WireGuard) es el cliente: llaves
ed25519, alta con el código y un puerto en 127.0.0.1 hasta la web del router. En la app:
- El enlace de alta (`wrtc-relay://relay:443?c=CÓDIGO&k=HUELLA`, data/RelayLink.kt) lo abre la
  cámara del sistema, como el de emparejar. Puede venir de cualquiera: se valida y la pantalla pide
  confirmar a qué servidor se va a conectar el router, desde casa.
- `RelaySetup`: pide a la dirección de casa el certificado de la web HTTPS del router y fija su
  huella (sin HTTPS no se sigue: que uhttpd lo diga en su configuración no basta), crea las dos
  llaves, da de alta en el relay (que antes comprueba la huella del enlace), deja el router saliendo
  (`RelayApi.enable`) y comprueba que por el relay contesta la web con ese mismo certificado. Si
  algo falla después de tocar el router, lo deshace.
- Con el relay, la app habla con el router por HTTPS con el certificado fijado (`PinnedTrust`: solo
  vale ese certificado exacto). `RelayRoute` decide a dónde va cada conexión: en casa, directa (el
  certificado comprueba que es nuestro router); si el router no contesta en su dirección de casa
  en 1,2 s o el teléfono no está en una red local, por el relay. Lo de casa se recuerda 30 s y la
  conexión con el relay se quita tras 90 s sin usarse.
- Activarlo y quitarlo, solo desde casa: por el relay se cortaría la conexión con la que se hace.
- La tarjeta "Servidor intermedio" en Acceso remoto (ui/addons/RelayCard.kt): al abrir el enlace,
  la app va ahí y enseña el servidor para confirmarlo; activado, dice si va directa o por el relay
  y "Comprobar" abre la conexión con el relay y mira que se llega a la web del router.
- El script del router conecta a la IPv4 del relay si la tiene (`nslookup -type=a`): hay nombres de
  DNS dinámico que publican una IPv6 que no llega al relay (la del router de delante) y Dropbear
  prueba las direcciones de una en una, minutos en cada una que no contesta.
- gomobile pasa los `[]byte` de Java sin copiarlos: el cliente del relay copia la llave del
  teléfono (al firmar con ella, el runtime de Go abortaba al no ser memoria suya).

**Permiso de red local (Android 17).** Con `targetSdk` 37, Android no deja hablar con IPs privadas
(el router en 192.168.x) sin `ACCESS_LOCAL_NETWORK`, que se pide en tiempo de ejecución y Android
presenta como "Dispositivos cercanos": sin él, UDP da EPERM y TCP no llega a conectar. La app lo pide
antes de nada y explica para qué (`ui/LocalNetwork.kt`); se puede seguir sin él (solo acceso remoto),
y entonces los fallos de conexión dicen que falta. Ojo: `FragmentActivity` (la pide la huella) con el
fragment 1.2.5 que trae biometric se cae al pedir permisos desde Compose; por eso fragment va explícito.

**¿Se llega desde fuera?** Con el acceso remoto puesto, la app lo comprueba sin salir de casa: pide
los datos móviles con `requestNetwork` (Android los levanta aunque el Wi-Fi siga siendo la red por
defecto), ata un socket UDP a ellos con `bindSocket` y le pasa el descriptor a wireguard-go
(`tunnel/probe.go`, un `conn.Bind` sobre ese socket). Saluda al router por su IPv6 y por su IPv4
públicas (o, si la IPv4 no se sabe, por la que dé el DNS dinámico) con la clave del propio
teléfono, y explica cada resultado:
- Contesta: se llega.
- No contesta: casi siempre es el módem del proveedor, que descarta lo que entra (cortafuegos IPv6,
  DMZ). Con la WAN en una IPv4 privada, dice qué puerto abrir en el aparato de delante.
- No se puede probar: los datos móviles no tienen esa familia. Sin una IPv6 global en ellos no se
  envía, porque Android no da error al mandar a una IPv6 sin ruta.
- Compara lo que publica el DNS dinámico (resuelto por los datos móviles, como lo ve cualquiera de
  fuera) con lo que entra. Si publica una familia que no entra, ofrece publicar solo la que sí.

No toca el router y solo gasta unos KB de datos móviles.

Límites del acceso remoto:
- Sin acceso remoto (o si el túnel no sube), la app habla con el router por HTTP sin cifrar, como
  LuCI: en una red ajena con la misma IP, la contraseña iría a otro aparato.
- Con CGNAT en IPv4 hace falta IPv6 en las dos puntas: el router y la red desde la que se entra.
  Si no, haría falta un servidor intermedio.
- Sin DNS dinámico, si la dirección del router cambia mientras se está fuera, la app no lo
  encuentra hasta volver a casa.
- La librería del túnel añade unos 6–7 MB por arquitectura al APK.
- Una actualización del firmware borra los paquetes instalados (la configuración se queda): la app
  los muestra como no instalados y se pueden volver a instalar.
