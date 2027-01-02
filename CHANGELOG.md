# Cambios

Lo que cambia en cada versión publicada, para quien usa la app. Cada PR que cambia algo visible
añade una línea en "Sin publicar"; al publicar, esa sección pasa a ser la de la versión (ver
"Publicar una versión" en docs/desarrollo.md).

## [Sin publicar]

### Cambiado
- Antes de encender Sitios peligrosos, la app dice de dónde baja el router la lista (HaGeZi, por
  jsDelivr) y qué ve quien la sirve. La protección contra amenazas y el DNS de internet también lo dicen.
- En Funciones del router, las tarjetas se llaman por lo que consiguen ("Entrar desde fuera de casa",
  "Juegos y videollamadas sin lag"…) y dicen en pequeño con qué lo hacen (WireGuard, SQM…).
- Los avisos de fallo al instalar paquetes y del DNS dinámico ya no enseñan códigos ni líneas del
  registro del router: dicen qué pasó, qué probar y dónde ver el motivo.
- Inicio y el widget ya no hacen que el router pregunte a Cloudflare ni a Quad9 para saber si hay
  internet: pregunta solo a los DNS que el router ya usa.

### Añadido
- Apartar un aparato de la red de casa, en su ficha: el router le da una dirección de otra red (con
  la casa en 192.168.8.x, la 192.168.9.x) sin cambiarlo de Wi-Fi. Primer paso: de momento solo
  cambia la dirección y el aparato sigue viendo a los demás.
- En Router, cada red (la de casa, invitados, acceso remoto, la salida a internet…) dice cuánto han
  recibido y enviado sus aparatos desde que se encendió el router.
- Recuperar internet solo, en Funciones del router: si internet se cae y no vuelve en 5 minutos, el
  router reinicia la conexión por su cuenta, y la app enseña los últimos cortes y cuánto duraron. No
  instala nada.

### Arreglado
- Uso de internet: si el contador por aparato se queda parado (encendido pero sin apuntar nada), la
  app lo dice y ofrece reiniciarlo, en vez de enseñar el mes vacío sin explicación.
- Sitios peligrosos ya no pide un router de 256 MB: se puede encender en cualquiera al que le queden
  unos 32 MB de memoria libre en ese momento.

## [0.13.0]

Cuánto gasta cada red de casa, y el historial de consumo se conserva al actualizar OpenWrt.

### Añadido
- Uso de internet, por red: cuánto gasta la de casa, la de invitados, las demás que tengas y el acceso
  remoto, este mes y los anteriores. Al tocar una, "Quién gasta más" enseña solo sus aparatos.
- "Quién gasta más" avisa si las cifras pueden quedarse cortas por la descarga de flujos por hardware.

### Corregido
- Protección contra amenazas, en OpenWrt 24.10: al encenderla por primera vez, la lista de virus y
  estafas podía quedarse sin cargar hasta la madrugada.
- La protección contra amenazas avisa si falta alguna lista por cargar.
- El historial de Uso de internet ya no se pierde al actualizar OpenWrt. Si ya lo tenías instalado, la
  app te ofrece conservarlo al final de esa pantalla.

## [0.12.0]

El router bloquea lo peligroso de internet, y un widget para pausar el internet de una persona.

### Añadido
- Widget "Pausar internet" para la pantalla de inicio: uno por persona de Familia, con cómo está ahora y
  un botón para pausarle el internet (30 minutos, 1 hora o 2 horas) o devolvérselo sin abrir la app. Si
  la app pide la huella o el PIN, el botón la abre en vez de cambiar nada.
- Protección contra amenazas, en Funciones del router: el router corta la conexión con direcciones de
  internet que se sabe que son peligrosas (virus, estafas, equipos infectados, atacantes), con listas
  públicas que se actualizan cada madrugada, y cuenta lo que lleva cortado. Hacen falta 256 MB de memoria.
- Con ella encendida (OpenWrt 25.12 o más nuevo), qué aparato quiso ir a una dirección peligrosa, y
  "Permitir" esa dirección hasta la madrugada o para siempre.
- Bloqueo de sitios peligrosos: el router no deja abrir unos 125.000 sitios de estafas, suplantaciones y
  virus, sin instalar nada, con una lista que se actualiza cada madrugada y "Permitir un sitio" por si
  alguno es de fiar.

### Corregido
- Al instalar lo que cuenta el consumo de internet, la app espera a que el router vuelva a estar estable:
  a veces daba error justo después de instalarlo.
- El acceso remoto por servidor intermedio no se podía activar con la versión publicada.

## [0.11.0]

Un widget para ver el estado de casa sin abrir la app.

### Añadido
- Widget "Estado de casa" para la pantalla de inicio: si hay internet, cuántos aparatos hay en línea,
  si alguno espera que lo apruebes y de qué hora son los datos. Solo mira: no cambia nada.

### Cambiado
- El acceso remoto, con las últimas correcciones de seguridad de Go.

### Corregido
- "Funciones del router" no se abría ("respondió con algo que la app no entiende") en algunos routers
  sin los paquetes de UPnP, WireGuard o DNS dinámico, como los recién instalados con 25.12.7.
- "Compartir informe" tapa también el identificador de UPnP del router y las direcciones que el
  proveedor manda por DHCPv6 en hexadecimal.
- "Compartir informe" tapa también el nombre de los aparatos con puertos abiertos por UPnP, los
  dominios propios apuntados en el DNS del router, las notas del sistema y claves menos comunes
  (túnel 6in4, PIN de la SIM, Wi-Fi de empresa).

## [0.10.0]

Elegir el DNS de internet de la casa y cifrarlo, y saber si el proveedor intercepta el DNS.

### Añadido
- En Funciones del router → Red de casa, "DNS de internet": usar Cloudflare, Google, Quad9 o
  AdGuard en vez del DNS del proveedor, y comprobar si el proveedor intercepta el DNS.
- En "DNS de internet", cifrar las preguntas (DNS sobre HTTPS), instalando lo que haga falta. Si
  deja de contestar, el router vuelve solo al DNS de antes hasta que conteste.

## [0.9.0]

Apagar las luces del router, repartir el tráfico entre núcleos, encender equipos desde su ficha y
ver los meses anteriores de quién gasta más.

### Añadido
- En Ajustes, "Luces del router": apagarlas de noche y volver a encenderlas como estaban.
- En Más → Uso de internet, "Quién gasta más" deja ver también los dos meses anteriores.
- En Ajustes, "Reparto entre núcleos": que el router use todos los núcleos para mover el tráfico.
- En la ficha de un aparato que no está en línea, "Encenderlo" (Wake-on-LAN), instalando antes lo
  que haga falta.

### Cambiado
- Al pausar o bloquear internet, o al cambiar los aparatos de una persona, el aviso de "Aplicando…"
  se queda flotando arriba aunque hayas bajado por la pantalla, para que se vea que el cambio está
  en marcha.
- Si el gestor de paquetes del router está roto, Funciones del router lo dice en vez de dar todas
  las funciones por no instaladas.
- "Con qué habla ahora" y "Con qué habla la casa" avisan si el router tiene la descarga de flujos
  por hardware, con la que las cifras de tráfico pueden quedarse cortas.

## [0.8.2]

Ver con qué habla toda la casa a la vez.

### Añadido
- En Más → Uso de internet, "Con qué habla la casa": con qué direcciones están hablando ahora mismo
  todos los aparatos juntos, de más tráfico a menos, diciendo cuántos hablan con cada una. Para ver
  las de un aparato en concreto, su ficha sigue teniendo las suyas.

## [0.8.1]

Ver con qué habla cada aparato de casa, en su ficha.

### Añadido
- En la ficha de cada aparato, "Con qué habla ahora": con qué direcciones de fuera está hablando en
  este momento, con su nombre cuando el router lo sabe, el puerto y lo que llevan intercambiado.
  Sirve para saber por qué una aplicación no conecta. No hace falta instalar nada en el router; si
  el router no lo deja ver, la app lo dice en vez de dejar la lista vacía.

## [0.8.0]

Acceso remoto por un servidor intermedio propio, además de WireGuard.

### Añadido
- Acceso remoto por un servidor intermedio propio, junto a WireGuard: el router se conecta a tu
  servidor sin instalar nada ni abrir puertos en casa, y la app entra por él desde fuera (en casa,
  directa). Se activa abriendo con la cámara el código del servidor, en Acceso remoto. Funciona
  también con CGNAT y sin IPv6, donde WireGuard no llega.

## [0.7.0]

Reiniciar y restablecer el router desde Ajustes, y el consumo de cada aparato también por IPv6.

### Añadido
- Reiniciar el router y restablecerlo de fábrica desde Ajustes, cada uno con su confirmación. Al
  reiniciar, la app espera a que vuelva y entra sola; al restablecer, sale y explica cómo volver
  a entrar.

### Corregido
- Uso de internet: "Quién gasta más" no contaba nada de lo que va por IPv6 cuando el router pasa a
  casa las direcciones IPv6 del proveedor (modo relay), que suele ser un tercio del tráfico o más.
  Ahora la app lo avisa y lo arregla con "Ajustar"; lo contado hasta entonces se queda.

## [0.6.0]

Diseño nuevo de toda la app.

### Cambiado
- Colores nuevos: fondo negro con tarjetas gris oscuro en modo oscuro (gris claro y tarjetas
  blancas en claro) y un azul más vivo. Es el primer paso del diseño nuevo de la app.
- Navegación nueva: una barra flotante con Inicio, Dispositivos y Familia, y Seguridad en el botón
  redondo. Wi-Fi, Invitados, Consumo y Funciones están ahora en Inicio, y el router, añadir otro
  teléfono y desconectar, en Ajustes (el engranaje de arriba).
- Inicio rehecho: si hay internet en grande, cuántos dispositivos hay y cuántos están en línea,
  lo que pide atención, lo gastado en las últimas 24 horas y un acceso a cada función con su estado.
- Dispositivos rehecho: cuántos hay y cuántos están en línea, y la lista por estado, por persona o
  por tipo. Cada aparato abre su ficha en una pantalla propia, con lo que ha gastado este mes,
  botones para pausar o bloquear su internet y sus datos.
- Familia y Seguridad rehechas: cada persona en una tarjeta con cómo está su internet y botones
  para pausarlo, darle más tiempo o editarla; Seguridad agrupa los aparatos nuevos y el bloqueo de
  la app, y su botón avisa con un punto si algo espera.
- Uso de internet y Router con el diseño nuevo: pestañas para el periodo, cifras grandes, barras
  para lo que gasta cada aparato, la memoria y el disco, y el estado de cada función en color.
- Wi-Fi e Invitados con el diseño nuevo: cada ajuste en su grupo, "Guardar" junto a lo que guarda y
  la señal de cada aparato conectado en dBm. Los avisos de toda la app llevan ahora un icono.
- Funciones y el editor de perfiles con el diseño nuevo: cada función con su estado en color, y el
  editor por grupos, con una marca en lo elegido en vez de casillas y chips.

### Corregido
- La pantalla que pide el permiso de red local se leía mal en modo oscuro (texto negro sobre gris).

## [0.5.0]

### Añadido
- Uso de internet (en Más): cuánto se ha descargado y subido desde que se encendió el router, el
  total y la media al día. Sale de los contadores del router: no hace falta instalar nada.
- Uso de internet: con "Instalar", la app pone vnStat en el router y enseña una gráfica de las
  últimas 24 horas, 7 días y 30 días (tocar una barra dice lo de esa hora o ese día). Lo guarda una
  vez por hora en la memoria del router, así que no se pierde al reiniciarlo.
- Uso de internet: "Quién gasta más" este mes, aparato por aparato (con "Instalar", la app pone
  nlbwmon en el router). Lo de cada uno sale también en su ficha de Dispositivos.

## [0.4.0]

### Añadido
- Probar la app sin router: `tools/vm/demo.sh` (Linux, macOS) y `tools/vm/demo.ps1` (Windows)
  arrancan un OpenWrt de prueba en el ordenador con un comando (ver "Probarla sin router" en el
  README).
- Router (en Más): "Compartir informe" prepara un archivo con cómo es el router y cómo está
  configurado, para que la app se pruebe en más routers. Antes de salir del teléfono se quitan
  las MAC, las IP públicas, los nombres, las claves y las redes, y no lleva los aparatos de casa.
- Icono propio de la app: un escudo con las ondas del Wi-Fi, también en versión monocroma para los
  iconos temáticos de Android 13 o más.
- Wi-Fi (en Más): nombre, contraseña, seguridad (WPA2/WPA3 por defecto) y qué bandas emiten,
  con el mismo nombre en las dos. Antes de un cambio que saca a alguien del Wi-Fi, la app dice
  cuántos aparatos se desconectarán. Avisa si la red no tiene contraseña o si el Wi-Fi del
  router está apagado (y que puede ser a propósito, si lo dan otros aparatos).
- Wi-Fi: el país. Si el router no lo tiene puesto (así viene de fábrica, y entonces usa los
  canales y la potencia más limitados), la app lo avisa y propone el del teléfono. Si el Wi-Fi no
  vuelve a emitir con el país nuevo, el router lo deja como estaba.
- Wi-Fi: velocidad y alcance. En cada banda se elige entre lo recomendado (más alcance y menos
  cortes) y lo más rápido, sin hablar de MHz. La máxima de 5 GHz avisa de que el router escucha
  un minuto por si hay radares antes de emitir, y pide tener puesto el país.
- Wi-Fi: el canal más libre. El router mira qué canales usan las redes de alrededor y la app
  propone el que menos vecinos tiene, si de verdad está más libre que el actual.
- Wi-Fi de invitados (en Más): una red aparte para las visitas, con código QR para conectarse.
  Tienen internet, pero no ven tus aparatos ni pueden entrar al router. Al apagarlo se conservan
  el nombre y la contraseña para la próxima vez.
- Wi-Fi: potencia (toda, media o baja) y "Conectados ahora": quién hay en cada banda y si su
  señal es muy buena, buena, justa o débil.
- Inicio: dos tarjetas nuevas llevan al Wi-Fi (su nombre y cuántos hay conectados) y al Wi-Fi de
  invitados. Si el router no emite pero tu teléfono está por Wi-Fi en casa, dice que el Wi-Fi lo
  dan otros aparatos (repetidores, Deco) en vez de avisar de que está apagado.
- Puesta en marcha: si el Wi-Fi del router no tiene país, un paso nuevo lo pide y propone el del
  teléfono.
- Wi-Fi: al cambiar el nombre o la contraseña, "Guardar en este teléfono" guarda la red nueva con
  un toque (Android 11 o más), sin buscarla en Ajustes.
- Wi-Fi de invitados: "Borrar el Wi-Fi de invitados" lo quita del todo del router (apagarlo
  conserva el nombre y la contraseña para la próxima vez).
- Wi-Fi: horario. Apaga el Wi-Fi del router (también el de invitados) a las horas que elijas,
  por ejemplo de 23:00 a 07:00 de domingo a jueves, y lo vuelve a encender solo. Dentro del
  horario, "Encender ahora" lo enciende hasta la próxima hora de apagar. Si se va la luz o
  reinicias el router, el Wi-Fi vuelve a encenderse.
- Puesta en marcha: la primera vez que entras en un router, la app te lo presenta en cuatro pasos:
  qué router es, si está protegido con contraseña (y ponerla si no), qué puede hacer y qué va a
  cambiar en él. Se puede saltar, y no se repite.
- Al conectar, la app propone la dirección del router del Wi-Fi en el que estás.
- Añadir otro teléfono (en Más): un código QR que el otro teléfono escanea con su cámara para
  encontrar el router. La contraseña no va en el código: se escribe en el teléfono nuevo.
- "Esto es lo que va a cambiar": antes de un cambio con consecuencias (bloquear un aparato, fijar
  su dirección, cambiar de quién es, la zona horaria o la contraseña del router), la app enseña
  qué cambia y qué supone, y espera a que lo aceptes.
- Dispositivos: tocando un aparato se le pone nombre ("Tele de la sala"), se le fija la dirección
  y se dice de quién es. Se guarda en el router, así que lo ven todos los teléfonos con la app.
- Dispositivos: cortar internet a un aparato suelto, un rato (30 minutos, 1 o 2 horas) o hasta
  que se lo devuelvas, esté o no en el perfil de una persona. Mientras haya algún aparato así,
  los teléfonos con una versión anterior de la app solo pueden mirar: hay que actualizarlos.
  (Tras vencer una pausa, siguen así hasta el siguiente cambio hecho con la versión nueva.)
- Dispositivos: a los aparatos que no dicen su nombre, el router se lo pregunta (mDNS). Algunas
  teles, altavoces e impresoras pasan así de "Aparato de tal marca" a su nombre o su modelo.
- Dispositivos: cada aparato dice si está en línea, sin actividad o desconectado. Los que tienen
  nombre o dirección guardados siguen en la lista aunque no estén.

### Cambiado
- Router (en Más): cada función dice si funciona en este router (la app la activó y la comprobó,
  o la ve en marcha) o si está sin probar aquí, y entonces si la app está probada con su versión
  de OpenWrt.
- Routers con la red de casa con otro nombre (no `lan`): la app la encuentra por el cortafuegos.
  Dispositivos, "Tu Wi-Fi" y saber qué router es funcionan igual que con la de serie.
- Los cambios en el router se ven igual en toda la app: qué se está haciendo y por qué paso va
  (aplicar, comprobar, confirmar). Si un cambio no funciona, la app dice que el router lo está
  deshaciendo en vez de quedarse esperando sin explicar nada.
- Familia y Seguridad llaman a cada aparato igual que Dispositivos: con el nombre que le pusiste,
  el suyo o su fabricante ("Aparato Samsung"), en vez de "Sin nombre" o la MAC.

### Corregido
- En un router sin Wi-Fi (un PC con OpenWrt, el router de prueba), "Tu Wi-Fi" y el Wi-Fi de
  invitados dicen que no tiene, en vez de un error que se repetía sin parar.
- En inglés, el atajo "Every day" del diálogo de horarios ya no se escribe en vertical.
- UPnP: en OpenWrt 24.10, si miniupnpd se caía nada más arrancar, la app podía darlo por
  activado al preguntar justo cuando el router lo relanzaba. Ahora tiene que seguir en marcha
  unos segundos; si no, el router lo deshace y la app lo dice.
- Acceso remoto: al instalar WireGuard, si el router tardaba en contestar justo después de
  instalar el paquete (puede quedarse hasta medio minuto sin atender), la app daba la instalación
  por fallida y no reiniciaba la red. Ahora espera a que vuelva y termina.

## [0.3.0]

La app cambia de cara y de orden: empieza por cómo está la red, no por los datos técnicos.

### Cambiado
- Cara nueva: colores y tipografía propios (azul cobalto y Manrope), iguales en todos los
  teléfonos, en claro y en oscuro. El verde, el ámbar y el rojo quedan para decir cómo está algo.
- Navegación nueva: Inicio · Dispositivos · Familia · Seguridad · Más. Los paquetes pasan a
  "Más → Funciones del router" y los datos técnicos a "Más → Router". Desconectar también está en Más.
- La app, en inglés si el teléfono está en inglés: pantallas, mensajes de error, consejos del
  acceso remoto, horarios, filtros y descripciones de los paquetes.
- Al cambiar de pestaña se ve al momento lo último que se sabía del router, en vez de esperar a
  que vuelva a cargar. La app le hace menos llamadas: cada dato se pide una sola vez aunque lo
  usen varias pantallas.

### Añadido
- Inicio: si el router tiene internet y desde cuándo, cuántos dispositivos hay, los perfiles en
  pausa y lo que pide atención (router sin contraseña, reglas sin aplicar, dispositivos nuevos).
- Salud del cable de internet: Inicio avisa si el cable entre el módem y el router se desconecta
  a ratos o va más lento de lo que admiten los dos aparatos, y dice qué hacer. "Conectado a
  internet" se comprueba desde el router (un ping y, si no sale, una consulta de DNS), y si falla
  distingue el cable suelto de un problema del módem o del proveedor.
- Dispositivos: cada aparato con su icono y su fabricante. Los que no dicen su nombre salen como
  "Aparato Samsung" en vez de "Sin nombre", y se avisa de los que usan una MAC privada. El
  fabricante se saca de una lista que va dentro de la app: las MAC no salen del teléfono.
- "Qué puede hacer este router", en Más → Router: cada función de la app aparece como disponible,
  se instalará o no compatible, con el motivo y qué hacer. También dice qué Wi-Fi tiene el router.

## [0.2.0]

Primera versión publicada.

### Control parental
- Perfiles por persona con sus dispositivos: pausa (con o sin fin), horarios sin internet y
  tiempo extra.
- Filtro de contenido por perfil: niveles para familias, servicios y sitios bloqueados, búsqueda
  segura y YouTube restringido.
- Protección: dispositivos nuevos sin internet hasta aprobarlos, DNS cifrado bloqueado, corte de
  conexiones abiertas al endurecer el filtro y perfiles sin acceso al router.
- Todo cambio se aplica con vuelta atrás automática si el router no lo carga, y queda una copia
  de los perfiles en el teléfono.
- Varias versiones de la app en el mismo router: se conserva lo que una versión no conoce, y una
  versión anterior no escribe sobre una más nueva.

### Paquetes y acceso remoto
- Instala y configura WireGuard, DNS dinámico, SQM y UPnP desde la app.
- Acceso remoto con un WireGuard propio dentro de la app, sin usar la VPN de Android.
- "¿Se llega desde fuera?": prueba por los datos móviles sin salir del Wi-Fi y explica qué falla
  (cortafuegos del módem, doble NAT, datos sin IPv6).
- El DNS dinámico borra en el proveedor la dirección de la familia que no publica.

### Android y la app
- Android 17: pide el permiso de red local antes de conectar y explica para qué.
- Errores en palabras: qué pasó y qué hacer, sin nombres de clases ni códigos.
- Bloqueo con huella o PIN.
- Avisa si el router tiene una versión de OpenWrt anterior a 24.10.

[Sin publicar]: https://github.com/2hotluigi/WrtControl/compare/v0.7.0...HEAD
[0.7.0]: https://github.com/2hotluigi/WrtControl/compare/v0.6.0...v0.7.0
[0.6.0]: https://github.com/2hotluigi/WrtControl/compare/v0.5.0...v0.6.0
[0.5.0]: https://github.com/2hotluigi/WrtControl/compare/v0.4.0...v0.5.0
[0.4.0]: https://github.com/2hotluigi/WrtControl/compare/v0.3.0...v0.4.0
[0.3.0]: https://github.com/2hotluigi/WrtControl/compare/v0.2.0...v0.3.0
[0.2.0]: https://github.com/2hotluigi/WrtControl/releases/tag/v0.2.0
