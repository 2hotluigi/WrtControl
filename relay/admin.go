package relay

import (
	"bufio"
	"encoding/json"
	"errors"
	"net"
	"net/url"
	"time"

	"golang.org/x/crypto/ssh"
)

// La administración va por un socket Unix dentro del volumen de datos: solo quien entra en el
// contenedor (`docker exec`) puede usarla. Una petición JSON por conexión, una respuesta.

// AdminRequest es una orden: invite, list, revoke, hostkey, add-router o probe.
type AdminRequest struct {
	Cmd  string        `json:"cmd"`
	TTL  time.Duration `json:"ttl,omitempty"`
	ID   string        `json:"id,omitempty"`
	Key  string        `json:"key,omitempty"`
	Name string        `json:"name,omitempty"`
}

// AdminReply es la respuesta; los campos dependen de la orden.
type AdminReply struct {
	Error       string         `json:"error,omitempty"`
	Code        string         `json:"code,omitempty"`
	Expires     time.Time      `json:"expires,omitzero"`
	Link        string         `json:"link,omitempty"`
	Fingerprint string         `json:"fingerprint,omitempty"`
	HostKey     string         `json:"host_key,omitempty"`
	Revoked     string         `json:"revoked,omitempty"`
	Routers     []RouterStatus `json:"routers,omitempty"`
	Invites     int            `json:"invites,omitempty"`
	RouterID    string         `json:"router_id,omitempty"`
	CertSHA256  string         `json:"cert_sha256,omitempty"`
}

// RouterStatus es un router en la lista, con sus teléfonos.
type RouterStatus struct {
	Router
	Online bool          `json:"online"`
	Phones []PhoneStatus `json:"phones"`
}

// PhoneStatus es un teléfono en la lista (por su huella, sin la llave).
type PhoneStatus struct {
	Fingerprint string    `json:"fingerprint"`
	Name        string    `json:"name"`
	Created     time.Time `json:"created"`
}

const (
	defaultInviteTTL = time.Hour
	maxInviteTTL     = 7 * 24 * time.Hour
	adminTimeout     = 10 * time.Second
)

// InviteLink es lo que el teléfono necesita para darse de alta: servidor, código y huella del
// relay (para no fiarse de quien conteste en esa dirección).
func InviteLink(public, code string, host ssh.PublicKey) string {
	q := url.Values{"c": {code}, "k": {ssh.FingerprintSHA256(host)}}
	return (&url.URL{Scheme: "wrtc-relay", Host: public, RawQuery: q.Encode()}).String()
}

// ServeAdmin atiende el socket de administración. public es host:puerto tal como se ve desde
// fuera (para el enlace de alta).
func (s *Server) ServeAdmin(ln net.Listener, public string) error {
	for {
		c, err := ln.Accept()
		if err != nil {
			return err
		}
		go func() {
			defer c.Close()
			c.SetDeadline(time.Now().Add(adminTimeout))
			var req AdminRequest
			var out AdminReply
			if err := json.NewDecoder(bufio.NewReader(c)).Decode(&req); err != nil {
				out.Error = "petición no válida"
			} else {
				out = s.admin(req, public)
			}
			json.NewEncoder(c).Encode(out)
		}()
	}
}

func (s *Server) admin(req AdminRequest, public string) AdminReply {
	host := s.cfg.HostKey.PublicKey()
	switch req.Cmd {
	case "invite":
		ttl := req.TTL
		if ttl <= 0 {
			ttl = defaultInviteTTL
		}
		ttl = min(ttl, maxInviteTTL)
		code, exp, err := s.cfg.Store.NewInvite("", ttl)
		if err != nil {
			return AdminReply{Error: err.Error()}
		}
		r := AdminReply{Code: code, Expires: exp, Fingerprint: ssh.FingerprintSHA256(host)}
		if public != "" {
			r.Link = InviteLink(public, code, host)
		}
		return r
	case "list":
		routers, phones, invites := s.cfg.Store.Snapshot()
		out := AdminReply{Invites: invites, Routers: []RouterStatus{}}
		for _, r := range routers {
			st := RouterStatus{Router: r, Online: s.Online(r.ID), Phones: []PhoneStatus{}}
			st.Key = Fingerprint(r.Key)
			for _, p := range phones {
				if p.Router == r.ID {
					st.Phones = append(st.Phones, PhoneStatus{Fingerprint: Fingerprint(p.Key), Name: p.Name, Created: p.Created})
				}
			}
			out.Routers = append(out.Routers, st)
		}
		return out
	case "revoke":
		what, err := s.cfg.Store.Revoke(req.ID)
		if err != nil {
			return AdminReply{Error: err.Error()}
		}
		s.Kick(req.ID)
		return AdminReply{Revoked: what}
	case "hostkey":
		return AdminReply{Fingerprint: ssh.FingerprintSHA256(host), HostKey: keyString(host)}
	case "add-router":
		id, err := s.cfg.Store.AddRouter(req.Key, req.Name)
		if err != nil {
			return AdminReply{Error: err.Error()}
		}
		return AdminReply{RouterID: id}
	case "probe":
		fp, err := s.Probe(req.ID)
		if err != nil {
			return AdminReply{Error: err.Error()}
		}
		return AdminReply{CertSHA256: fp}
	}
	return AdminReply{Error: "orden desconocida"}
}

// Admin manda una orden al relay por su socket y devuelve la respuesta.
func Admin(socket string, req AdminRequest) (AdminReply, error) {
	c, err := net.DialTimeout("unix", socket, adminTimeout)
	if err != nil {
		return AdminReply{}, err
	}
	defer c.Close()
	c.SetDeadline(time.Now().Add(adminTimeout))
	if err := json.NewEncoder(c).Encode(req); err != nil {
		return AdminReply{}, err
	}
	var out AdminReply
	if err := json.NewDecoder(c).Decode(&out); err != nil {
		return AdminReply{}, err
	}
	if out.Error != "" {
		return out, errors.New(out.Error)
	}
	return out, nil
}
