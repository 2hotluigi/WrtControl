package wrtcvpn

// El cliente del relay (el servidor intermedio de relay/): el acceso remoto sin WireGuard. El
// router sale hacia el relay con `dbclient -R`; el teléfono entra por SSH con su llave y abre un
// canal direct-tcpip hasta su router. Por dentro va el HTTPS del router, que la app comprueba con
// su certificado fijado: el relay no ve el contenido.
//
// Igual que Tunnel, RelayTunnel abre un puerto en 127.0.0.1 y lleva cada conexión que llega ahí a
// la web del router, así que la app lo usa del mismo modo.

import (
	"bytes"
	"crypto/ed25519"
	"crypto/rand"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"strings"
	"sync"
	"time"

	"golang.org/x/crypto/ssh"
)

// Errores del relay. La app los distingue por el texto, que es estable.
const (
	// RelayErrHostKey: quien contesta no tiene la huella del enlace de alta (o la llave fijada).
	RelayErrHostKey = "relay_host_key"
	// RelayErrRejected: el relay no reconoce la llave del teléfono (no dado de alta, o quitado).
	RelayErrRejected = "relay_rejected"
	// RelayErrCode: código de alta caducado, gastado o mal escrito.
	RelayErrCode = "relay_invalid_code"
	// RelayErrKey: alguna llave no vale o ya está dada de alta.
	RelayErrKey = "relay_invalid_key"
	// RelayErrOffline: el router no tiene ahora el túnel abierto con el relay.
	RelayErrOffline = "relay_router_offline"
)

const (
	relayUserPhone  = "phone"
	relayUserEnroll = "alta"
	relayReqEnroll  = "enroll@wrtcontrol"
	relayReqInvite  = "invite@wrtcontrol"
	relayKeepAlive  = 30 * time.Second
	relayWebPort    = 443
)

// NewRelayKey crea una llave ed25519: 64 bytes, la semilla y la parte pública, que es como la
// guarda la app (cifrada). Sirve para el teléfono y para el router.
func NewRelayKey() []byte {
	_, priv, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		panic(err) // sin aleatoriedad del sistema no hay nada que hacer
	}
	return priv
}

// relaySigner hace el firmante SSH de una llave de NewRelayKey. La copia: gomobile pasa los []byte
// de Java sin copiarlos (memoria que no es de Go y que Java puede soltar al volver la llamada), y
// la llave se queda en el firmante. Sin copiarla, ed25519 la usa al firmar (entrar en el relay) y
// el runtime de Go aborta con "getWeakHandle on invalid pointer": se vio en el emulador.
func relaySigner(key []byte) (ssh.Signer, error) {
	if len(key) != ed25519.PrivateKeySize {
		return nil, errors.New(RelayErrKey)
	}
	return ssh.NewSignerFromKey(ed25519.PrivateKey(bytes.Clone(key)))
}

// RelayAuthorizedKey es la parte pública de una llave de NewRelayKey, como en authorized_keys
// ("ssh-ed25519 AAAA…"), que es como se da de alta.
func RelayAuthorizedKey(key []byte) (string, error) {
	s, err := relaySigner(key)
	if err != nil {
		return "", err
	}
	return strings.TrimSpace(string(ssh.MarshalAuthorizedKey(s.PublicKey()))), nil
}

// RelayEnrollment es lo que devuelve el alta: el ID del router en el relay y la llave del relay
// (la línea entera, para fijarla en el teléfono y en el router).
type RelayEnrollment struct {
	RouterID string
	HostKey  string
}

// RelayEnroll da de alta en el relay (addr, "nombre:puerto") con el código de un solo uso. Solo
// sigue si el relay tiene la huella del enlace (fingerprint, "SHA256:…"). Con routerKey, alta de
// un router nuevo con este teléfono; sin ella (vacía), este teléfono para el router del código.
func RelayEnroll(addr, fingerprint, code string, routerKey, phoneKey []byte, name string, timeoutMs int) (*RelayEnrollment, error) {
	var hostKey string
	cfg := &ssh.ClientConfig{
		User: relayUserEnroll,
		Auth: []ssh.AuthMethod{ssh.Password(code)},
		HostKeyCallback: func(_ string, _ net.Addr, k ssh.PublicKey) error {
			if ssh.FingerprintSHA256(k) != fingerprint {
				return errors.New(RelayErrHostKey)
			}
			hostKey = strings.TrimSpace(string(ssh.MarshalAuthorizedKey(k)))
			return nil
		},
		Timeout: time.Duration(timeoutMs) * time.Millisecond,
	}
	c, err := relayDial(addr, cfg)
	if err != nil {
		return nil, err
	}
	defer c.Close()
	req := map[string]string{"name": name}
	if req["phone_key"], err = RelayAuthorizedKey(phoneKey); err != nil {
		return nil, err
	}
	if len(routerKey) > 0 {
		if req["router_key"], err = RelayAuthorizedKey(routerKey); err != nil {
			return nil, err
		}
	}
	body, _ := json.Marshal(req)
	ok, payload, err := c.SendRequest(relayReqEnroll, true, body)
	if err != nil || !ok {
		return nil, fmt.Errorf("el relay no contestó al alta: %v", err)
	}
	var out struct {
		RouterID string `json:"router_id"`
		Error    string `json:"error"`
	}
	if err := json.Unmarshal(payload, &out); err != nil {
		return nil, err
	}
	switch out.Error {
	case "":
		return &RelayEnrollment{RouterID: out.RouterID, HostKey: hostKey}, nil
	case "invalid_code":
		return nil, errors.New(RelayErrCode)
	case "invalid_key", "key_in_use":
		return nil, errors.New(RelayErrKey)
	}
	return nil, fmt.Errorf("el relay no pudo dar de alta: %s", out.Error)
}

// relayDial conecta por SSH y traduce los fallos de saludo a los errores de arriba.
func relayDial(addr string, cfg *ssh.ClientConfig) (*ssh.Client, error) {
	c, err := ssh.Dial("tcp", addr, cfg)
	if err == nil {
		return c, nil
	}
	msg := err.Error()
	switch {
	case strings.Contains(msg, RelayErrHostKey), strings.Contains(msg, "host key mismatch"):
		return nil, errors.New(RelayErrHostKey)
	case strings.Contains(msg, "unable to authenticate"):
		if cfg.User == relayUserEnroll {
			return nil, errors.New(RelayErrCode)
		}
		return nil, errors.New(RelayErrRejected)
	}
	return nil, err
}

func relayPhoneConfig(hostKey string, phoneKey []byte, timeout time.Duration) (*ssh.ClientConfig, error) {
	pinned, _, _, _, err := ssh.ParseAuthorizedKey([]byte(hostKey))
	if err != nil {
		return nil, errors.New(RelayErrHostKey)
	}
	signer, err := relaySigner(phoneKey)
	if err != nil {
		return nil, err
	}
	return &ssh.ClientConfig{
		User:            relayUserPhone,
		Auth:            []ssh.AuthMethod{ssh.PublicKeys(signer)},
		HostKeyCallback: ssh.FixedHostKey(pinned),
		Timeout:         timeout,
	}, nil
}

// RelayInvite pide al relay un código de 15 minutos para dar de alta otro teléfono en el mismo
// router (con RelayEnroll sin llave de router).
func RelayInvite(addr, hostKey string, phoneKey []byte, timeoutMs int) (string, error) {
	cfg, err := relayPhoneConfig(hostKey, phoneKey, time.Duration(timeoutMs)*time.Millisecond)
	if err != nil {
		return "", err
	}
	c, err := relayDial(addr, cfg)
	if err != nil {
		return "", err
	}
	defer c.Close()
	ok, payload, err := c.SendRequest(relayReqInvite, true, nil)
	if err != nil || !ok {
		return "", fmt.Errorf("el relay no dio el código: %v", err)
	}
	var out struct {
		Code string `json:"code"`
	}
	if err := json.Unmarshal(payload, &out); err != nil {
		return "", err
	}
	return out.Code, nil
}

// RelayTunnel es el acceso por el relay en marcha.
type RelayTunnel struct {
	addr     string
	routerID string
	cfg      *ssh.ClientConfig
	ln       net.Listener

	mu       sync.Mutex
	client   *ssh.Client
	lastOK   time.Time
	stopped  bool
	stopOnce sync.Once
}

// StartRelay entra en el relay (addr) como este teléfono, con la llave del relay fijada (hostKey,
// la de RelayEnroll), y abre el puerto local hacia la web del router routerID. Conecta ya, para
// que un fallo se vea enseguida; si luego se cae, vuelve a conectar con la siguiente conexión.
func StartRelay(addr, hostKey string, phoneKey []byte, routerID string, timeoutMs int) (*RelayTunnel, error) {
	cfg, err := relayPhoneConfig(hostKey, phoneKey, time.Duration(timeoutMs)*time.Millisecond)
	if err != nil {
		return nil, err
	}
	t := &RelayTunnel{addr: addr, routerID: routerID, cfg: cfg}
	if _, err := t.connect(); err != nil {
		return nil, err
	}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Stop()
		return nil, err
	}
	t.ln = ln
	go t.serve()
	return t, nil
}

// connect devuelve la conexión SSH con el relay, abriéndola si no la hay.
func (t *RelayTunnel) connect() (*ssh.Client, error) {
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.stopped {
		return nil, net.ErrClosed
	}
	if t.client != nil {
		return t.client, nil
	}
	c, err := relayDial(t.addr, t.cfg)
	if err != nil {
		return nil, err
	}
	t.client, t.lastOK = c, time.Now()
	go t.keepAlive(c)
	return c, nil
}

// drop olvida la conexión c (si sigue siendo la actual) para que la próxima vuelva a conectar.
func (t *RelayTunnel) drop(c *ssh.Client) {
	t.mu.Lock()
	if t.client == c {
		t.client = nil
	}
	t.mu.Unlock()
	c.Close()
}

// keepAlive pregunta al relay cada 30 s si sigue ahí: si no contesta (red caída sin cierre), la
// conexión se tira y la siguiente petición vuelve a conectar.
func (t *RelayTunnel) keepAlive(c *ssh.Client) {
	done := make(chan struct{})
	go func() { c.Wait(); close(done) }()
	tick := time.NewTicker(relayKeepAlive)
	defer tick.Stop()
	for {
		select {
		case <-done:
			t.drop(c)
			return
		case <-tick.C:
		}
		res := make(chan error, 1)
		go func() { _, _, err := c.SendRequest("keepalive@openssh.com", true, nil); res <- err }()
		select {
		case err := <-res:
			if err != nil {
				t.drop(c)
				return
			}
			t.mu.Lock()
			t.lastOK = time.Now()
			t.mu.Unlock()
		case <-time.After(relayKeepAlive):
			t.drop(c)
			return
		case <-done:
			t.drop(c)
			return
		}
	}
}

// dialRouter abre un canal hasta la web del router, volviendo a conectar con el relay una vez si la
// conexión que había ya no sirve.
func (t *RelayTunnel) dialRouter() (net.Conn, error) {
	var last error
	for range 2 {
		c, err := t.connect()
		if err != nil {
			return nil, err
		}
		conn, err := c.Dial("tcp", net.JoinHostPort(t.routerID, fmt.Sprint(relayWebPort)))
		if err == nil {
			return conn, nil
		}
		var oc *ssh.OpenChannelError
		if errors.As(err, &oc) {
			return nil, errors.New(RelayErrOffline) // el relay contestó: es el router el que no está
		}
		last = err
		t.drop(c)
	}
	return nil, last
}

// Check comprueba que se llega a la web del router por el relay (abre un canal y lo cierra).
// Devuelve el motivo si no: RelayErrOffline, RelayErrRejected, RelayErrHostKey u otro.
func (t *RelayTunnel) Check() error {
	c, err := t.dialRouter()
	if err != nil {
		return err
	}
	return c.Close()
}

// LocalPort es el puerto de 127.0.0.1 que lleva a la web del router.
func (t *RelayTunnel) LocalPort() int {
	return t.ln.Addr().(*net.TCPAddr).Port
}

// LastContact es la hora (segundos Unix) de la última vez que el relay contestó; 0 si la
// conexión está caída ahora.
func (t *RelayTunnel) LastContact() int64 {
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.client == nil {
		return 0
	}
	return t.lastOK.Unix()
}

// Stop cierra el puerto local y la conexión con el relay.
func (t *RelayTunnel) Stop() {
	t.stopOnce.Do(func() {
		t.mu.Lock()
		t.stopped = true
		c := t.client
		t.client = nil
		t.mu.Unlock()
		if t.ln != nil {
			t.ln.Close()
		}
		if c != nil {
			c.Close()
		}
	})
}

func (t *RelayTunnel) serve() {
	for {
		c, err := t.ln.Accept()
		if err != nil {
			return
		}
		go t.forward(c)
	}
}

func (t *RelayTunnel) forward(c net.Conn) {
	defer c.Close()
	r, err := t.dialRouter()
	if err != nil {
		return
	}
	defer r.Close()
	done := make(chan struct{}, 2)
	pipe := func(dst, src net.Conn) {
		_, _ = io.Copy(dst, src)
		if cw, ok := dst.(interface{ CloseWrite() error }); ok {
			_ = cw.CloseWrite()
		} else {
			_ = dst.Close()
		}
		done <- struct{}{}
	}
	go pipe(r, c)
	go pipe(c, r)
	<-done
	<-done
}
