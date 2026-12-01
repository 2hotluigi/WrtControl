package wrtcvpn

import (
	"crypto/ed25519"
	"crypto/rand"
	"encoding/json"
	"io"
	"net"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"golang.org/x/crypto/ssh"
)

// fakeRelay hace de relay/ con lo justo: alta con un código, teléfonos por su llave y canales
// direct-tcpip hacia la "web" de un router (un eco).
type fakeRelay struct {
	t        *testing.T
	addr     string
	hostKey  ssh.PublicKey
	routerID string
	online   atomic.Bool

	mu       sync.Mutex
	code     string
	phones   map[string]bool
	enrolled []map[string]string
	conns    []*ssh.ServerConn
}

func newFakeRelay(t *testing.T) *fakeRelay {
	t.Helper()
	_, priv, _ := ed25519.GenerateKey(rand.Reader)
	signer, _ := ssh.NewSignerFromKey(priv)
	r := &fakeRelay{t: t, hostKey: signer.PublicKey(), routerID: "abcde12345", code: "AAAA-BBBB-CCCC", phones: map[string]bool{}}

	web, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	go func() {
		for {
			c, err := web.Accept()
			if err != nil {
				return
			}
			go func() { defer c.Close(); c.Write([]byte("router:")); io.Copy(c, c) }()
		}
	}()

	cfg := &ssh.ServerConfig{
		PasswordCallback: func(m ssh.ConnMetadata, pw []byte) (*ssh.Permissions, error) {
			r.mu.Lock()
			defer r.mu.Unlock()
			if m.User() == "alta" && string(pw) == r.code {
				return nil, nil
			}
			return nil, io.EOF
		},
		PublicKeyCallback: func(m ssh.ConnMetadata, k ssh.PublicKey) (*ssh.Permissions, error) {
			r.mu.Lock()
			defer r.mu.Unlock()
			if m.User() == "phone" && r.phones[string(ssh.MarshalAuthorizedKey(k))] {
				return nil, nil
			}
			return nil, io.EOF
		},
	}
	cfg.AddHostKey(signer)
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	r.addr = ln.Addr().String()
	r.online.Store(true)
	t.Cleanup(func() { ln.Close(); web.Close(); r.dropAll() })
	go func() {
		for {
			nc, err := ln.Accept()
			if err != nil {
				return
			}
			go r.handle(nc, cfg, web.Addr().String())
		}
	}()
	return r
}

func (r *fakeRelay) handle(nc net.Conn, cfg *ssh.ServerConfig, web string) {
	conn, chans, reqs, err := ssh.NewServerConn(nc, cfg)
	if err != nil {
		return
	}
	r.mu.Lock()
	r.conns = append(r.conns, conn)
	r.mu.Unlock()
	go func() {
		for req := range reqs {
			switch req.Type {
			case "enroll@wrtcontrol":
				var in map[string]string
				json.Unmarshal(req.Payload, &in)
				r.mu.Lock()
				r.enrolled = append(r.enrolled, in)
				r.phones[in["phone_key"]+"\n"] = true
				r.code = "" // un solo uso
				r.mu.Unlock()
				b, _ := json.Marshal(map[string]string{"router_id": r.routerID})
				req.Reply(true, b)
			case "invite@wrtcontrol":
				req.Reply(true, []byte(`{"code":"DDDD-EEEE-FFFF"}`))
			default:
				req.Reply(false, nil)
			}
		}
	}()
	for ch := range chans {
		var d struct {
			Host     string
			Port     uint32
			OrigAddr string
			OrigPort uint32
		}
		ssh.Unmarshal(ch.ExtraData(), &d)
		if ch.ChannelType() != "direct-tcpip" || d.Host != r.routerID || !r.online.Load() {
			ch.Reject(ssh.ConnectionFailed, "router desconectado")
			continue
		}
		up, err := net.Dial("tcp", web)
		if err != nil {
			ch.Reject(ssh.ConnectionFailed, "")
			continue
		}
		down, dreqs, _ := ch.Accept()
		go ssh.DiscardRequests(dreqs)
		go func() { io.Copy(down, up); down.Close() }()
		go func() { io.Copy(up, down); up.Close() }()
	}
}

func (r *fakeRelay) dropAll() {
	r.mu.Lock()
	defer r.mu.Unlock()
	for _, c := range r.conns {
		c.Close()
	}
	r.conns = nil
}

func (r *fakeRelay) fingerprint() string { return ssh.FingerprintSHA256(r.hostKey) }

// state es lo que el relay apuntó: las altas y si el código sigue sin gastar.
func (r *fakeRelay) state() ([]map[string]string, bool) {
	r.mu.Lock()
	defer r.mu.Unlock()
	return append([]map[string]string(nil), r.enrolled...), r.code != ""
}

func (r *fakeRelay) addPhone(key string) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.phones[key+"\n"] = true
}

func echo(t *testing.T, port int) string {
	t.Helper()
	c, err := net.DialTimeout("tcp", net.JoinHostPort("127.0.0.1", strconv.Itoa(port)), 5*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	c.SetDeadline(time.Now().Add(5 * time.Second))
	c.Write([]byte("hola"))
	buf := make([]byte, len("router:hola"))
	if _, err := io.ReadFull(c, buf); err != nil {
		return "error: " + err.Error()
	}
	return string(buf)
}

func TestRelayKeys(t *testing.T) {
	k := NewRelayKey()
	if len(k) != 64 {
		t.Fatalf("llave de %d bytes", len(k))
	}
	pub, err := RelayAuthorizedKey(k)
	if err != nil || !strings.HasPrefix(pub, "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAI") {
		t.Fatalf("%q %v", pub, err)
	}
	if _, err := RelayAuthorizedKey(k[:10]); err == nil || err.Error() != RelayErrKey {
		t.Fatalf("una llave corta tenía que dar %s: %v", RelayErrKey, err)
	}
}

func TestRelayEnrollAndTunnel(t *testing.T) {
	r := newFakeRelay(t)
	router, phone := NewRelayKey(), NewRelayKey()
	e, err := RelayEnroll(r.addr, r.fingerprint(), "AAAA-BBBB-CCCC", router, phone, "Casa", 5000)
	if err != nil {
		t.Fatal(err)
	}
	if e.RouterID != r.routerID || !strings.HasPrefix(e.HostKey, "ssh-ed25519 ") {
		t.Fatalf("%+v", e)
	}
	rk, _ := RelayAuthorizedKey(router)
	enrolled, _ := r.state()
	if got := enrolled[0]; got["router_key"] != rk || got["name"] != "Casa" {
		t.Fatalf("alta: %+v", got)
	}

	tun, err := StartRelay(r.addr, e.HostKey, phone, e.RouterID, 5000)
	if err != nil {
		t.Fatal(err)
	}
	defer tun.Stop()
	if got := echo(t, tun.LocalPort()); got != "router:hola" {
		t.Fatalf("por el relay: %q", got)
	}
	if err := tun.Check(); err != nil {
		t.Fatal(err)
	}
	if tun.LastContact() == 0 {
		t.Fatal("sin contacto con el relay")
	}

	// El relay corta (se reinicia): la siguiente conexión vuelve a entrar sola.
	r.dropAll()
	time.Sleep(100 * time.Millisecond)
	if got := echo(t, tun.LocalPort()); got != "router:hola" {
		t.Fatalf("tras el corte: %q", got)
	}

	// Router sin túnel: lo dice como tal, no como fallo del relay.
	r.online.Store(false)
	if err := tun.Check(); err == nil || err.Error() != RelayErrOffline {
		t.Fatalf("router desconectado: %v", err)
	}

	code, err := RelayInvite(r.addr, e.HostKey, phone, 5000)
	if err != nil || code != "DDDD-EEEE-FFFF" {
		t.Fatalf("invite: %q %v", code, err)
	}
}

func TestRelayEnrollChecksFingerprintFirst(t *testing.T) {
	r := newFakeRelay(t)
	_, err := RelayEnroll(r.addr, "SHA256:otra", "AAAA-BBBB-CCCC", NewRelayKey(), NewRelayKey(), "", 5000)
	if err == nil || err.Error() != RelayErrHostKey {
		t.Fatalf("huella distinta: %v", err)
	}
	if enrolled, unused := r.state(); len(enrolled) != 0 || !unused {
		t.Fatal("con otra huella no tenía que mandar nada (ni gastar el código)")
	}
	if _, err := RelayEnroll(r.addr, r.fingerprint(), "MAL0-MAL0-MAL0", NewRelayKey(), NewRelayKey(), "", 5000); err == nil || err.Error() != RelayErrCode {
		t.Fatalf("código malo: %v", err)
	}
}

func TestRelayRejectsUnknownPhoneAndOtherHostKey(t *testing.T) {
	r := newFakeRelay(t)
	hostKey := strings.TrimSpace(string(ssh.MarshalAuthorizedKey(r.hostKey)))
	if _, err := StartRelay(r.addr, hostKey, NewRelayKey(), r.routerID, 5000); err == nil || err.Error() != RelayErrRejected {
		t.Fatalf("teléfono desconocido: %v", err)
	}
	other, _ := RelayAuthorizedKey(NewRelayKey())
	phone := NewRelayKey()
	pk, _ := RelayAuthorizedKey(phone)
	r.addPhone(pk)
	if _, err := StartRelay(r.addr, other, phone, r.routerID, 5000); err == nil || err.Error() != RelayErrHostKey {
		t.Fatalf("relay con otra llave: %v", err)
	}
}
