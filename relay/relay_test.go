package relay

import (
	"crypto/ed25519"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"golang.org/x/crypto/ssh"
)

type env struct {
	t      *testing.T
	srv    *Server
	store  *Store
	addr   string
	host   ssh.PublicKey
	socket string
}

func newEnv(t *testing.T, mod func(*Config)) *env {
	t.Helper()
	dir := t.TempDir()
	key, err := LoadOrCreateHostKey(filepath.Join(dir, "host"))
	if err != nil {
		t.Fatal(err)
	}
	store, err := OpenStore(filepath.Join(dir, "relay.json"))
	if err != nil {
		t.Fatal(err)
	}
	cfg := Config{HostKey: key, Store: store, KeepAlive: time.Second}
	if mod != nil {
		mod(&cfg)
	}
	srv := New(cfg)
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	sock := filepath.Join(dir, "admin.sock")
	adm, err := net.Listen("unix", sock)
	if err != nil {
		t.Fatal(err)
	}
	go srv.Serve(ln)
	go srv.ServeAdmin(adm, "relay.example:443")
	t.Cleanup(func() { ln.Close(); adm.Close(); srv.Shutdown(t.Context()) })
	return &env{t: t, srv: srv, store: store, addr: ln.Addr().String(), host: key.PublicKey(), socket: sock}
}

type keypair struct {
	signer ssh.Signer
	pub    string
}

func newKey(t *testing.T) keypair {
	t.Helper()
	_, priv, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	s, err := ssh.NewSignerFromKey(priv)
	if err != nil {
		t.Fatal(err)
	}
	return keypair{s, keyString(s.PublicKey())}
}

func (e *env) dial(user string, auth ssh.AuthMethod) (*ssh.Client, error) {
	return ssh.Dial("tcp", e.addr, &ssh.ClientConfig{
		User:            user,
		Auth:            []ssh.AuthMethod{auth},
		HostKeyCallback: ssh.FixedHostKey(e.host),
		Timeout:         5 * time.Second,
	})
}

func (e *env) invite() string {
	e.t.Helper()
	r, err := Admin(e.socket, AdminRequest{Cmd: "invite"})
	if err != nil {
		e.t.Fatal(err)
	}
	return r.Code
}

func (e *env) enroll(code string, req EnrollRequest) (EnrollReply, error) {
	c, err := e.dial(UserEnroll, ssh.Password(code))
	if err != nil {
		return EnrollReply{}, err
	}
	defer c.Close()
	b, _ := json.Marshal(req)
	ok, payload, err := c.SendRequest(ReqEnroll, true, b)
	if err != nil || !ok {
		return EnrollReply{}, errors.New("petición rechazada")
	}
	var out EnrollReply
	return out, json.Unmarshal(payload, &out)
}

// startRouter conecta como lo haría `dbclient -R 18443:127.0.0.1:443` y contesta cada conexión
// que le llega con un eco precedido de "router:".
func (e *env) startRouter(k keypair) *ssh.Client {
	e.t.Helper()
	c, err := e.dial(UserRouter, ssh.PublicKeys(k.signer))
	if err != nil {
		e.t.Fatal(err)
	}
	ln, err := c.Listen("tcp", "127.0.0.1:18443")
	if err != nil {
		e.t.Fatal(err)
	}
	go func() {
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			go func() {
				defer conn.Close()
				conn.Write([]byte("router:"))
				io.Copy(conn, conn)
			}()
		}
	}()
	e.t.Cleanup(func() { c.Close() })
	return c
}

func (e *env) phone(k keypair) *ssh.Client {
	e.t.Helper()
	c, err := e.dial(UserPhone, ssh.PublicKeys(k.signer))
	if err != nil {
		e.t.Fatal(err)
	}
	e.t.Cleanup(func() { c.Close() })
	return c
}

func roundTrip(c *ssh.Client, router string) (string, error) {
	conn, err := c.Dial("tcp", router+":443")
	if err != nil {
		return "", err
	}
	defer conn.Close()
	if _, err := conn.Write([]byte("hola")); err != nil {
		return "", err
	}
	conn.SetDeadline(time.Now().Add(5 * time.Second))
	buf := make([]byte, len("router:hola"))
	_, err = io.ReadFull(conn, buf)
	return string(buf), err
}

func waitOnline(t *testing.T, e *env, id string, want bool) {
	t.Helper()
	for range 100 {
		if e.srv.Online(id) == want {
			return
		}
		time.Sleep(20 * time.Millisecond)
	}
	t.Fatalf("Online(%s) no llegó a %v", id, want)
}

func enrollRouter(t *testing.T, e *env) (string, keypair, keypair) {
	t.Helper()
	router, phone := newKey(t), newKey(t)
	r, err := e.enroll(e.invite(), EnrollRequest{RouterKey: router.pub, PhoneKey: phone.pub, Name: "Casa"})
	if err != nil || r.Error != "" || r.RouterID == "" {
		t.Fatalf("alta: %+v %v", r, err)
	}
	return r.RouterID, router, phone
}

func TestPhoneReachesItsRouter(t *testing.T) {
	e := newEnv(t, nil)
	id, router, phone := enrollRouter(t, e)
	e.startRouter(router)
	waitOnline(t, e, id, true)
	got, err := roundTrip(e.phone(phone), id)
	if err != nil || got != "router:hola" {
		t.Fatalf("got %q, %v", got, err)
	}
}

func TestCodeIsSingleUseAndExpires(t *testing.T) {
	e := newEnv(t, nil)
	code := e.invite()
	r, err := e.enroll(code, EnrollRequest{RouterKey: newKey(t).pub, PhoneKey: newKey(t).pub})
	if err != nil || r.Error != "" {
		t.Fatalf("primera alta: %+v %v", r, err)
	}
	if _, err := e.enroll(code, EnrollRequest{RouterKey: newKey(t).pub, PhoneKey: newKey(t).pub}); err == nil {
		t.Fatal("el código sirvió dos veces")
	}
	old := e.invite()
	e.store.now = func() time.Time { return time.Now().Add(2 * time.Hour) }
	if _, err := e.enroll(old, EnrollRequest{RouterKey: newKey(t).pub, PhoneKey: newKey(t).pub}); err == nil {
		t.Fatal("un código caducado sirvió")
	}
}

func TestCodeNormalization(t *testing.T) {
	e := newEnv(t, nil)
	code := e.invite()
	typed := strings.ToLower(strings.ReplaceAll(code, "-", " "))
	if r, err := e.enroll(typed, EnrollRequest{RouterKey: newKey(t).pub, PhoneKey: newKey(t).pub}); err != nil || r.Error != "" {
		t.Fatalf("código tecleado en minúsculas y con espacios: %+v %v", r, err)
	}
	if got := NormalizeCode("o1l-i"); got != "0111" {
		t.Fatalf("NormalizeCode = %q", got)
	}
}

func TestEnrollRejectsBadKeys(t *testing.T) {
	e := newEnv(t, nil)
	k := newKey(t)
	cases := map[string]EnrollRequest{
		"invalid_key": {RouterKey: "basura", PhoneKey: newKey(t).pub},
		"key_in_use":  {RouterKey: k.pub, PhoneKey: k.pub},
	}
	for want, req := range cases {
		r, err := e.enroll(e.invite(), req)
		if err != nil || r.Error != want {
			t.Errorf("%s: %+v %v", want, r, err)
		}
	}
	// Una llave RSA no vale: solo ed25519.
	rsa := "ssh-rsa AAAAB3NzaC1yc2EAAAADAQABAAAAgQC7 x"
	if _, _, err := ParseKey(rsa); err == nil {
		t.Error("aceptó una llave que no es ed25519")
	}
}

func TestPhoneCannotReachOtherRouter(t *testing.T) {
	e := newEnv(t, nil)
	idA, routerA, _ := enrollRouter(t, e)
	_, _, phoneB := enrollRouter(t, e)
	e.startRouter(routerA)
	waitOnline(t, e, idA, true)
	if _, err := roundTrip(e.phone(phoneB), idA); err == nil {
		t.Fatal("un teléfono llegó a un router que no es el suyo")
	}
}

func TestRouterOffline(t *testing.T) {
	e := newEnv(t, nil)
	id, _, phone := enrollRouter(t, e)
	_, err := roundTrip(e.phone(phone), id)
	var oc *ssh.OpenChannelError
	if !errors.As(err, &oc) || oc.Reason != ssh.ConnectionFailed {
		t.Fatalf("esperaba ConnectionFailed, %v", err)
	}
}

func TestUnknownKeysAndRolesRejected(t *testing.T) {
	e := newEnv(t, nil)
	id, router, phone := enrollRouter(t, e)
	stranger := newKey(t)
	if _, err := e.dial(UserRouter, ssh.PublicKeys(stranger.signer)); err == nil {
		t.Error("entró un router desconocido")
	}
	if _, err := e.dial(UserPhone, ssh.PublicKeys(router.signer)); err == nil {
		t.Error("la llave del router entró como teléfono")
	}
	if _, err := e.dial(UserRouter, ssh.PublicKeys(phone.signer)); err == nil {
		t.Error("la llave del teléfono entró como router")
	}
	if _, err := e.dial("root", ssh.PublicKeys(router.signer)); err == nil {
		t.Error("entró un usuario que no existe")
	}
	// El router no puede abrir canales hacia nadie (ni hacia sí mismo).
	rc := e.startRouter(router)
	waitOnline(t, e, id, true)
	if _, err := rc.Dial("tcp", id+":443"); err == nil {
		t.Error("el router abrió un direct-tcpip")
	}
	if _, err := e.phone(phone).NewSession(); err == nil {
		t.Error("el teléfono abrió una sesión")
	}
}

func TestSecondPhoneWithInvite(t *testing.T) {
	e := newEnv(t, nil)
	id, router, phone := enrollRouter(t, e)
	ok, payload, err := e.phone(phone).SendRequest(ReqInvite, true, nil)
	if err != nil || !ok {
		t.Fatalf("invite: %v %v", ok, err)
	}
	var inv InviteReply
	json.Unmarshal(payload, &inv)
	second := newKey(t)
	// Con un código de teléfono no se puede colar otro router.
	if r, _ := e.enroll(inv.Code, EnrollRequest{RouterKey: newKey(t).pub, PhoneKey: second.pub}); r.Error != "invalid_key" {
		t.Fatalf("código de teléfono con llave de router: %+v", r)
	}
	r, err := e.enroll(inv.Code, EnrollRequest{PhoneKey: second.pub, Name: "Tablet"})
	if err != nil || r.RouterID != id {
		t.Fatalf("segundo teléfono: %+v %v", r, err)
	}
	e.startRouter(router)
	waitOnline(t, e, id, true)
	if got, err := roundTrip(e.phone(second), id); err != nil || got != "router:hola" {
		t.Fatalf("segundo teléfono: %q %v", got, err)
	}
}

func TestRouterReconnectReplacesOld(t *testing.T) {
	e := newEnv(t, nil)
	id, router, phone := enrollRouter(t, e)
	first := e.startRouter(router)
	waitOnline(t, e, id, true)
	e.startRouter(router)
	done := make(chan struct{})
	go func() { first.Wait(); close(done) }()
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		t.Fatal("la conexión vieja del router sigue abierta")
	}
	waitOnline(t, e, id, true)
	if got, err := roundTrip(e.phone(phone), id); err != nil || got != "router:hola" {
		t.Fatalf("%q %v", got, err)
	}
}

func TestRevokeDisconnects(t *testing.T) {
	e := newEnv(t, nil)
	id, router, phone := enrollRouter(t, e)
	rc := e.startRouter(router)
	pc := e.phone(phone)
	waitOnline(t, e, id, true)
	if _, err := Admin(e.socket, AdminRequest{Cmd: "revoke", ID: id}); err != nil {
		t.Fatal(err)
	}
	for _, c := range []*ssh.Client{rc, pc} {
		done := make(chan struct{})
		go func() { c.Wait(); close(done) }()
		select {
		case <-done:
		case <-time.After(5 * time.Second):
			t.Fatal("sigue conectado tras revocar")
		}
	}
	if _, err := e.dial(UserRouter, ssh.PublicKeys(router.signer)); err == nil {
		t.Error("el router revocado volvió a entrar")
	}
	if _, err := e.dial(UserPhone, ssh.PublicKeys(phone.signer)); err == nil {
		t.Error("el teléfono del router revocado volvió a entrar")
	}
}

func TestRevokeOnePhone(t *testing.T) {
	e := newEnv(t, nil)
	_, _, phone := enrollRouter(t, e)
	r, err := Admin(e.socket, AdminRequest{Cmd: "revoke", ID: ssh.FingerprintSHA256(phone.signer.PublicKey())})
	if err != nil || r.Revoked != "phone" {
		t.Fatalf("%+v %v", r, err)
	}
	if _, err := e.dial(UserPhone, ssh.PublicKeys(phone.signer)); err == nil {
		t.Error("el teléfono revocado volvió a entrar")
	}
}

func TestBadCodesBlockTheIP(t *testing.T) {
	e := newEnv(t, func(c *Config) { c.MaxFailures = 3 })
	code := e.invite()
	for range 3 {
		e.dial(UserEnroll, ssh.Password("AAAA-BBBB-CCCC"))
	}
	if _, err := e.dial(UserEnroll, ssh.Password(code)); err == nil {
		t.Fatal("la IP no quedó bloqueada tras los fallos")
	}
}

func TestLimiterForgets(t *testing.T) {
	l := newLimiter(2, time.Minute)
	now := time.Now()
	l.now = func() time.Time { return now }
	l.fail("ip")
	l.fail("ip")
	if !l.blocked("ip") {
		t.Fatal("no bloqueó")
	}
	now = now.Add(2 * time.Minute)
	if l.blocked("ip") {
		t.Fatal("no olvidó los fallos viejos")
	}
}

func TestStorePersists(t *testing.T) {
	path := filepath.Join(t.TempDir(), "relay.json")
	s, _ := OpenStore(path)
	code, _, _ := s.NewInvite("", time.Hour)
	router, phone := newKey(t), newKey(t)
	id, err := s.Enroll(code, router.pub+" comentario", phone.pub, "Casa\x00\n de\tmamá")
	if err != nil {
		t.Fatal(err)
	}
	again, err := OpenStore(path)
	if err != nil {
		t.Fatal(err)
	}
	r, ok := again.RouterByKey(router.signer.PublicKey())
	if !ok || r.ID != id || r.Name != "Casa demamá" {
		t.Fatalf("%+v %v", r, ok)
	}
	if _, ok := again.PhoneByKey(phone.signer.PublicKey()); !ok {
		t.Fatal("se perdió el teléfono")
	}
}

func TestAdminList(t *testing.T) {
	e := newEnv(t, nil)
	id, router, _ := enrollRouter(t, e)
	e.startRouter(router)
	waitOnline(t, e, id, true)
	e.invite()
	r, err := Admin(e.socket, AdminRequest{Cmd: "list"})
	if err != nil || len(r.Routers) != 1 || !r.Routers[0].Online || len(r.Routers[0].Phones) != 1 || r.Invites != 1 {
		t.Fatalf("%+v %v", r, err)
	}
	if strings.Contains(r.Routers[0].Key, "ssh-ed25519") {
		t.Error("la lista enseña la llave entera en vez de la huella")
	}
	inv, _ := Admin(e.socket, AdminRequest{Cmd: "invite"})
	if !strings.HasPrefix(inv.Link, "wrtc-relay://relay.example:443?") || !strings.Contains(inv.Link, "SHA256") {
		t.Errorf("enlace: %s", inv.Link)
	}
}

func TestDeadPeerIsDropped(t *testing.T) {
	e := newEnv(t, func(c *Config) { c.KeepAlive = 100 * time.Millisecond })
	id, router, _ := enrollRouter(t, e)
	// Un "router" que completa el SSH y luego deja de leer: el keepalive no tiene respuesta.
	raw, err := net.Dial("tcp", e.addr)
	if err != nil {
		t.Fatal(err)
	}
	defer raw.Close()
	conn, chans, reqs, err := ssh.NewClientConn(raw, e.addr, &ssh.ClientConfig{
		User: UserRouter, Auth: []ssh.AuthMethod{ssh.PublicKeys(router.signer)},
		HostKeyCallback: ssh.FixedHostKey(e.host),
	})
	if err != nil {
		t.Fatal(err)
	}
	go ssh.NewClient(conn, chans, nil) // no se lee reqs: los keepalive se quedan sin contestar
	_ = reqs
	conn.SendRequest("tcpip-forward", true, ssh.Marshal(struct {
		Addr string
		Port uint32
	}{"127.0.0.1", 18443}))
	waitOnline(t, e, id, true)
	waitOnline(t, e, id, false)
}

func TestAddRouterAndProbe(t *testing.T) {
	e := newEnv(t, nil)
	router := newKey(t)
	r, err := Admin(e.socket, AdminRequest{Cmd: "add-router", Key: router.pub, Name: "VM"})
	if err != nil || r.RouterID == "" {
		t.Fatalf("add-router: %+v %v", r, err)
	}
	if _, err := Admin(e.socket, AdminRequest{Cmd: "add-router", Key: router.pub}); err == nil {
		t.Fatal("la misma llave se dio de alta dos veces")
	}
	if _, err := Admin(e.socket, AdminRequest{Cmd: "probe", ID: r.RouterID}); err == nil {
		t.Fatal("probe con el router desconectado no falló")
	}
	// Un "router" con una web HTTPS detrás de su túnel.
	srv := httptest.NewTLSServer(http.HandlerFunc(func(http.ResponseWriter, *http.Request) {}))
	defer srv.Close()
	c, err := e.dial(UserRouter, ssh.PublicKeys(router.signer))
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	ln, err := c.Listen("tcp", "127.0.0.1:18443")
	if err != nil {
		t.Fatal(err)
	}
	go func() {
		for {
			in, err := ln.Accept()
			if err != nil {
				return
			}
			out, err := net.Dial("tcp", srv.Listener.Addr().String())
			if err != nil {
				in.Close()
				continue
			}
			go func() { io.Copy(out, in); out.Close() }()
			go func() { io.Copy(in, out); in.Close() }()
		}
	}()
	waitOnline(t, e, r.RouterID, true)
	p, err := Admin(e.socket, AdminRequest{Cmd: "probe", ID: r.RouterID})
	want := sha256.Sum256(srv.Certificate().Raw)
	if err != nil || p.CertSHA256 != hex.EncodeToString(want[:]) {
		t.Fatalf("probe: %+v %v", p, err)
	}
}
