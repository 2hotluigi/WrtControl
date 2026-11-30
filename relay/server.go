// Package relay es el servidor intermedio del acceso remoto de WrtControl: un servidor SSH que solo
// junta extremos. El router sale hacia él con `dbclient -R` (Dropbear, que trae cualquier OpenWrt)
// y el teléfono entra con su llave y pide un canal hasta su router. Por dentro va el HTTPS del
// router con su certificado fijado en el teléfono: el relay no ve el contenido.
//
// Usuarios de SSH:
//   - router: entra con su llave. Solo puede pedir tcpip-forward (lo que hace `dbclient -R`); no se
//     abre ningún puerto, el relay recuerda su conexión.
//   - phone: entra con su llave. Solo puede abrir direct-tcpip con host = ID de su router (el
//     puerto da igual) y pedir invite@wrtcontrol (un código para añadir otro teléfono).
//   - alta: la contraseña es un código de un solo uso. Una petición enroll@wrtcontrol con las
//     llaves y el relay contesta con el ID del router.
package relay

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"net"
	"sync"
	"time"

	"golang.org/x/crypto/ssh"
)

// Nombres de usuario y peticiones del protocolo.
const (
	UserRouter     = "router"
	UserPhone      = "phone"
	UserEnroll     = "alta"
	ReqEnroll      = "enroll@wrtcontrol"
	ReqInvite      = "invite@wrtcontrol"
	PhoneInviteTTL = 15 * time.Minute
)

const (
	roleKey      = "role"
	routerKey    = "router"
	codeKey      = "code"
	keepAliveReq = "keepalive@openssh.com"
	defaultPort  = 443
	// originPort es el origen que ve el router en cada canal: el del teléfono no le sirve (y no
	// tiene por qué saberlo); el 0 lo rechazan algunos clientes.
	originPort = 1
)

// EnrollRequest es lo que manda el teléfono en enroll@wrtcontrol.
type EnrollRequest struct {
	RouterKey string `json:"router_key,omitempty"`
	PhoneKey  string `json:"phone_key"`
	Name      string `json:"name,omitempty"`
}

// EnrollReply es la respuesta: el ID del router o un error (invalid_code, invalid_key, key_in_use).
type EnrollReply struct {
	RouterID string `json:"router_id,omitempty"`
	Error    string `json:"error,omitempty"`
}

// InviteReply es la respuesta a invite@wrtcontrol.
type InviteReply struct {
	Code    string    `json:"code"`
	Expires time.Time `json:"expires"`
}

// Config son los ajustes del servidor. Los ceros toman valores por defecto.
type Config struct {
	HostKey          ssh.Signer
	Store            *Store
	Log              *slog.Logger
	KeepAlive        time.Duration // cada cuánto se pregunta si el otro lado sigue ahí
	HandshakeTimeout time.Duration
	MaxConns         int
	MaxFailures      int // fallos por IP antes de bloquearla durante FailureWindow
	FailureWindow    time.Duration
}

// Server es el relay en marcha.
type Server struct {
	cfg     Config
	ssh     *ssh.ServerConfig
	limiter *limiter
	slots   chan struct{}

	mu       sync.Mutex
	routers  map[string]*routerConn
	sessions map[*ssh.ServerConn]session
}

type session struct {
	role   string
	router string
	phone  string // huella, si es un teléfono
}

type routerConn struct {
	conn *ssh.ServerConn
	mu   sync.Mutex
	addr string
	port uint32
	ok   bool
}

// New prepara el servidor.
func New(cfg Config) *Server {
	if cfg.Log == nil {
		cfg.Log = slog.New(slog.DiscardHandler)
	}
	if cfg.KeepAlive == 0 {
		cfg.KeepAlive = 30 * time.Second
	}
	if cfg.HandshakeTimeout == 0 {
		cfg.HandshakeTimeout = 15 * time.Second
	}
	if cfg.MaxConns == 0 {
		cfg.MaxConns = 1024
	}
	if cfg.MaxFailures == 0 {
		cfg.MaxFailures = 20
	}
	if cfg.FailureWindow == 0 {
		cfg.FailureWindow = 10 * time.Minute
	}
	s := &Server{
		cfg:      cfg,
		limiter:  newLimiter(cfg.MaxFailures, cfg.FailureWindow),
		slots:    make(chan struct{}, cfg.MaxConns),
		routers:  map[string]*routerConn{},
		sessions: map[*ssh.ServerConn]session{},
	}
	s.ssh = &ssh.ServerConfig{
		ServerVersion:     "SSH-2.0-wrtc-relay",
		MaxAuthTries:      6,
		PublicKeyCallback: s.authKey,
		PasswordCallback:  s.authCode,
	}
	s.ssh.AddHostKey(cfg.HostKey)
	return s
}

func (s *Server) authKey(meta ssh.ConnMetadata, key ssh.PublicKey) (*ssh.Permissions, error) {
	switch meta.User() {
	case UserRouter:
		if r, ok := s.cfg.Store.RouterByKey(key); ok {
			return &ssh.Permissions{Extensions: map[string]string{roleKey: UserRouter, routerKey: r.ID}}, nil
		}
	case UserPhone:
		if p, ok := s.cfg.Store.PhoneByKey(key); ok {
			return &ssh.Permissions{Extensions: map[string]string{
				roleKey: UserPhone, routerKey: p.Router, codeKey: ssh.FingerprintSHA256(key),
			}}, nil
		}
	}
	return nil, errors.New("llave desconocida")
}

func (s *Server) authCode(meta ssh.ConnMetadata, password []byte) (*ssh.Permissions, error) {
	if meta.User() == UserEnroll && s.cfg.Store.InviteValid(string(password)) {
		return &ssh.Permissions{Extensions: map[string]string{roleKey: UserEnroll, codeKey: string(password)}}, nil
	}
	s.limiter.fail(remoteIP(meta.RemoteAddr()))
	return nil, errors.New("código no válido")
}

func remoteIP(a net.Addr) string {
	host, _, err := net.SplitHostPort(a.String())
	if err != nil {
		return a.String()
	}
	return host
}

// Serve atiende conexiones hasta que se cierra ln.
func (s *Server) Serve(ln net.Listener) error {
	for {
		c, err := ln.Accept()
		if err != nil {
			return err
		}
		select {
		case s.slots <- struct{}{}:
			go func() {
				defer func() { <-s.slots }()
				s.handle(c)
			}()
		default:
			c.Close()
		}
	}
}

func (s *Server) handle(c net.Conn) {
	ip := remoteIP(c.RemoteAddr())
	if s.limiter.blocked(ip) {
		c.Close()
		return
	}
	c.SetDeadline(time.Now().Add(s.cfg.HandshakeTimeout))
	conn, chans, reqs, err := ssh.NewServerConn(c, s.ssh)
	if err != nil {
		if !errors.Is(err, io.EOF) {
			s.limiter.fail(ip)
		}
		c.Close()
		return
	}
	c.SetDeadline(time.Time{})
	defer conn.Close()
	go s.keepAlive(conn)

	ext := conn.Permissions.Extensions
	switch ext[roleKey] {
	case UserRouter:
		s.serveRouter(conn, chans, reqs, ext[routerKey])
	case UserPhone:
		s.servePhone(conn, chans, reqs, ext[routerKey], ext[codeKey])
	case UserEnroll:
		s.serveEnroll(conn, chans, reqs, ext[codeKey])
	}
}

// keepAlive cierra la conexión si el otro lado deja de contestar (enlace muerto sin cierre).
func (s *Server) keepAlive(conn *ssh.ServerConn) {
	done := make(chan struct{})
	go func() { conn.Wait(); close(done) }()
	t := time.NewTicker(s.cfg.KeepAlive)
	defer t.Stop()
	for {
		select {
		case <-done:
			return
		case <-t.C:
		}
		res := make(chan error, 1)
		go func() { _, _, err := conn.SendRequest(keepAliveReq, true, nil); res <- err }()
		select {
		case err := <-res:
			if err != nil {
				conn.Close()
				return
			}
		case <-time.After(s.cfg.KeepAlive):
			conn.Close()
			return
		case <-done:
			return
		}
	}
}

func (s *Server) track(conn *ssh.ServerConn, se session) func() {
	s.mu.Lock()
	s.sessions[conn] = se
	s.mu.Unlock()
	return func() {
		s.mu.Lock()
		delete(s.sessions, conn)
		s.mu.Unlock()
	}
}

func rejectAll(chans <-chan ssh.NewChannel) {
	for ch := range chans {
		ch.Reject(ssh.Prohibited, "no permitido")
	}
}

func (s *Server) serveRouter(conn *ssh.ServerConn, chans <-chan ssh.NewChannel, reqs <-chan *ssh.Request, id string) {
	defer s.track(conn, session{role: UserRouter, router: id})()
	rc := &routerConn{conn: conn}
	s.mu.Lock()
	old := s.routers[id]
	s.routers[id] = rc
	s.mu.Unlock()
	if old != nil {
		old.conn.Close() // el router volvió a conectar: la conexión vieja ya no sirve
	}
	if err := s.cfg.Store.Touch(id); err != nil {
		s.cfg.Log.Warn("no se pudo guardar la última conexión", "router", id, "err", err)
	}
	s.cfg.Log.Info("router conectado", "router", id)
	go rejectAll(chans)

	for req := range reqs {
		switch req.Type {
		case "tcpip-forward":
			var f struct {
				Addr string
				Port uint32
			}
			if ssh.Unmarshal(req.Payload, &f) != nil {
				req.Reply(false, nil)
				continue
			}
			var resp []byte
			if f.Port == 0 {
				f.Port = defaultPort
				resp = ssh.Marshal(struct{ Port uint32 }{f.Port})
			}
			rc.mu.Lock()
			rc.addr, rc.port, rc.ok = f.Addr, f.Port, true
			rc.mu.Unlock()
			req.Reply(true, resp)
		case "cancel-tcpip-forward":
			rc.mu.Lock()
			rc.ok = false
			rc.mu.Unlock()
			req.Reply(true, nil)
		default:
			if req.WantReply {
				req.Reply(false, nil)
			}
		}
	}
	s.mu.Lock()
	if s.routers[id] == rc {
		delete(s.routers, id)
	}
	s.mu.Unlock()
	s.cfg.Log.Info("router desconectado", "router", id)
}

func (s *Server) servePhone(conn *ssh.ServerConn, chans <-chan ssh.NewChannel, reqs <-chan *ssh.Request, router, fp string) {
	defer s.track(conn, session{role: UserPhone, router: router, phone: fp})()
	go func() {
		for req := range reqs {
			if req.Type != ReqInvite {
				if req.WantReply {
					req.Reply(false, nil)
				}
				continue
			}
			code, exp, err := s.cfg.Store.NewInvite(router, PhoneInviteTTL)
			if err != nil {
				req.Reply(false, nil)
				continue
			}
			b, _ := json.Marshal(InviteReply{Code: code, Expires: exp})
			req.Reply(true, b)
		}
	}()
	for ch := range chans {
		if ch.ChannelType() != "direct-tcpip" {
			ch.Reject(ssh.UnknownChannelType, "no permitido")
			continue
		}
		var d struct {
			Host     string
			Port     uint32
			OrigAddr string
			OrigPort uint32
		}
		if ssh.Unmarshal(ch.ExtraData(), &d) != nil || d.Host != router {
			ch.Reject(ssh.Prohibited, "no permitido")
			continue
		}
		go s.bridge(ch, router)
	}
}

// errOffline: el router no tiene ahora el túnel abierto.
var errOffline = errors.New("router desconectado")

// dialRouter abre un canal hasta la web del router, por su túnel.
func (s *Server) dialRouter(router string) (ssh.Channel, error) {
	s.mu.Lock()
	rc := s.routers[router]
	s.mu.Unlock()
	if rc == nil {
		return nil, errOffline
	}
	rc.mu.Lock()
	addr, port, ok := rc.addr, rc.port, rc.ok
	rc.mu.Unlock()
	if !ok {
		return nil, errOffline
	}
	payload := ssh.Marshal(struct {
		Addr     string
		Port     uint32
		OrigAddr string
		OrigPort uint32
	}{addr, port, "127.0.0.1", originPort})
	up, reqs, err := rc.conn.OpenChannel("forwarded-tcpip", payload)
	if err != nil {
		return nil, errors.New("el router no contesta")
	}
	go ssh.DiscardRequests(reqs)
	return up, nil
}

// bridge une el canal del teléfono con uno nuevo hacia el router.
func (s *Server) bridge(ch ssh.NewChannel, router string) {
	up, err := s.dialRouter(router)
	if err != nil {
		ch.Reject(ssh.ConnectionFailed, err.Error())
		return
	}
	down, downReqs, err := ch.Accept()
	if err != nil {
		up.Close()
		return
	}
	go ssh.DiscardRequests(downReqs)
	pipe(up, down)
}

func pipe(a, b ssh.Channel) {
	var wg sync.WaitGroup
	cp := func(dst, src ssh.Channel) {
		defer wg.Done()
		io.Copy(dst, src)
		dst.CloseWrite()
	}
	wg.Add(2)
	go cp(a, b)
	go cp(b, a)
	wg.Wait()
	a.Close()
	b.Close()
}

func (s *Server) serveEnroll(conn *ssh.ServerConn, chans <-chan ssh.NewChannel, reqs <-chan *ssh.Request, code string) {
	go rejectAll(chans)
	for req := range reqs {
		if req.Type != ReqEnroll {
			if req.WantReply {
				req.Reply(false, nil)
			}
			continue
		}
		var in EnrollRequest
		var out EnrollReply
		if json.Unmarshal(req.Payload, &in) != nil {
			out.Error = ErrInvalidKey.Error()
		} else if id, err := s.cfg.Store.Enroll(code, in.RouterKey, in.PhoneKey, in.Name); err != nil {
			out.Error = err.Error()
			if !errors.Is(err, ErrInvalidCode) && !errors.Is(err, ErrInvalidKey) && !errors.Is(err, ErrKeyInUse) {
				s.cfg.Log.Error("alta fallida", "err", err)
				out.Error = "internal"
			}
		} else {
			out.RouterID = id
			s.cfg.Log.Info("alta", "router", id)
		}
		b, _ := json.Marshal(out)
		req.Reply(true, b)
		return // un alta por conexión
	}
}

// Kick cierra las conexiones de un router (y de sus teléfonos) o de un teléfono, tras revocarlo.
func (s *Server) Kick(id string) {
	s.mu.Lock()
	var victims []*ssh.ServerConn
	for c, se := range s.sessions {
		if se.router == id || se.phone == id {
			victims = append(victims, c)
		}
	}
	s.mu.Unlock()
	for _, c := range victims {
		c.Close()
	}
}

// Online dice si el router tiene ahora el túnel abierto.
func (s *Server) Online(id string) bool {
	s.mu.Lock()
	rc := s.routers[id]
	s.mu.Unlock()
	if rc == nil {
		return false
	}
	rc.mu.Lock()
	defer rc.mu.Unlock()
	return rc.ok
}

// limiter cuenta los fallos por IP y bloquea la IP si pasan de max en window.
type limiter struct {
	mu     sync.Mutex
	max    int
	window time.Duration
	fails  map[string][]time.Time
	now    func() time.Time
}

func newLimiter(maxFails int, window time.Duration) *limiter {
	return &limiter{max: maxFails, window: window, fails: map[string][]time.Time{}, now: time.Now}
}

func (l *limiter) recent(ip string) []time.Time {
	cut := l.now().Add(-l.window)
	f := l.fails[ip]
	i := 0
	for i < len(f) && f[i].Before(cut) {
		i++
	}
	f = f[i:]
	if len(f) == 0 {
		delete(l.fails, ip)
	} else {
		l.fails[ip] = f
	}
	return f
}

const limiterSweep = 4096

func (l *limiter) fail(ip string) {
	l.mu.Lock()
	defer l.mu.Unlock()
	if len(l.fails) >= limiterSweep { // que las IP que no vuelven no se acumulen
		for k := range l.fails {
			l.recent(k)
		}
	}
	l.fails[ip] = append(l.recent(ip), l.now())
}

func (l *limiter) blocked(ip string) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	return len(l.recent(ip)) >= l.max
}

// Shutdown cierra todas las conexiones abiertas.
func (s *Server) Shutdown(context.Context) {
	s.mu.Lock()
	conns := make([]*ssh.ServerConn, 0, len(s.sessions))
	for c := range s.sessions {
		conns = append(conns, c)
	}
	s.mu.Unlock()
	for _, c := range conns {
		c.Close()
	}
}
