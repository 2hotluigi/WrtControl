package relay

import (
	"crypto/sha256"
	"crypto/tls"
	"encoding/hex"
	"net"
	"time"

	"golang.org/x/crypto/ssh"
)

const probeTimeout = 15 * time.Second

// Probe comprueba que se llega a la web del router por su túnel: abre un canal, hace el saludo
// TLS y devuelve la huella SHA-256 (hex) de su certificado. No manda ninguna petición: el relay no
// se fía del certificado ni le hace falta, solo mira que al otro lado hay un servidor HTTPS.
func (s *Server) Probe(router string) (string, error) {
	ch, err := s.dialRouter(router)
	if err != nil {
		return "", err
	}
	defer ch.Close()
	timer := time.AfterFunc(probeTimeout, func() { ch.Close() })
	defer timer.Stop()
	// Sin verificar a propósito: el certificado del router es suyo (autofirmado) y quien lo fija
	// es el teléfono. Aquí solo se lee su huella.
	conn := tls.Client(channelConn{ch}, &tls.Config{InsecureSkipVerify: true}) //nolint:gosec
	if err := conn.Handshake(); err != nil {
		return "", err
	}
	h := sha256.Sum256(conn.ConnectionState().PeerCertificates[0].Raw)
	return hex.EncodeToString(h[:]), nil
}

// channelConn hace pasar un canal SSH por un net.Conn (lo que pide crypto/tls).
type channelConn struct{ ssh.Channel }

type probeAddr struct{}

func (probeAddr) Network() string { return "ssh" }
func (probeAddr) String() string  { return "relay" }

func (channelConn) LocalAddr() net.Addr              { return probeAddr{} }
func (channelConn) RemoteAddr() net.Addr             { return probeAddr{} }
func (channelConn) SetDeadline(time.Time) error      { return nil }
func (channelConn) SetReadDeadline(time.Time) error  { return nil }
func (channelConn) SetWriteDeadline(time.Time) error { return nil }
