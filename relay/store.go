package relay

import (
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"time"
	"unicode"

	"golang.org/x/crypto/ssh"
)

// Router es un router dado de alta: entra con su llave y su ID es lo que piden los teléfonos.
type Router struct {
	ID       string    `json:"id"`
	Name     string    `json:"name"`
	Key      string    `json:"key"`
	Created  time.Time `json:"created"`
	LastSeen time.Time `json:"last_seen,omitzero"`
}

// Phone es un teléfono que puede llegar a un router (solo a ese).
type Phone struct {
	Key     string    `json:"key"`
	Router  string    `json:"router"`
	Name    string    `json:"name"`
	Created time.Time `json:"created"`
}

// Invite es un código de un solo uso. Sin Router, da de alta un router nuevo con su primer
// teléfono; con Router, añade un teléfono a ese router. Solo se guarda su hash.
type Invite struct {
	Hash    string    `json:"hash"`
	Router  string    `json:"router,omitempty"`
	Expires time.Time `json:"expires"`
}

type state struct {
	Routers []Router `json:"routers"`
	Phones  []Phone  `json:"phones"`
	Invites []Invite `json:"invites"`
}

// Store guarda routers, teléfonos y códigos en un fichero JSON (se reescribe entero en cada cambio:
// es pequeño).
type Store struct {
	mu   sync.Mutex
	path string
	st   state
	now  func() time.Time
}

// Errores del alta. Su texto es el que recibe el teléfono: estable, sin detalles.
var (
	ErrInvalidCode = errors.New("invalid_code")
	ErrInvalidKey  = errors.New("invalid_key")
	ErrKeyInUse    = errors.New("key_in_use")
	ErrNotFound    = errors.New("not_found")
)

const (
	codeChars    = "0123456789ABCDEFGHJKMNPQRSTVWXYZ" // base32 de Crockford: sin I, L, O ni U
	codeLen      = 12
	codeGroup    = 4
	routerIDLen  = 10
	maxNameRunes = 64
)

// OpenStore lee el fichero (o empieza vacío si no existe).
func OpenStore(path string) (*Store, error) {
	s := &Store{path: path, now: time.Now}
	b, err := os.ReadFile(path)
	if errors.Is(err, os.ErrNotExist) {
		return s, nil
	}
	if err != nil {
		return nil, err
	}
	if err := json.Unmarshal(b, &s.st); err != nil {
		return nil, err
	}
	return s, nil
}

func (s *Store) save() error {
	now := s.now()
	s.st.Invites = slices.DeleteFunc(s.st.Invites, func(i Invite) bool { return !now.Before(i.Expires) })
	b, err := json.MarshalIndent(s.st, "", "  ")
	if err != nil {
		return err
	}
	tmp, err := os.CreateTemp(filepath.Dir(s.path), ".relay-*.json")
	if err != nil {
		return err
	}
	defer os.Remove(tmp.Name())
	if _, err := tmp.Write(b); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Sync(); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	return os.Rename(tmp.Name(), s.path)
}

// NormalizeCode quita guiones y espacios, pasa a mayúsculas y corrige las letras que se confunden
// (O por 0; I y L por 1), como manda Crockford.
func NormalizeCode(code string) string {
	r := strings.NewReplacer("-", "", " ", "", "O", "0", "I", "1", "L", "1")
	return r.Replace(strings.ToUpper(strings.TrimSpace(code)))
}

// hashCode es lo que se guarda de cada código. SHA-256 a propósito, no un hash lento (bcrypt,
// argon2): esos protegen contraseñas que elige una persona, que se adivinan con diccionario. Los
// códigos son aleatorios (60 bits), se gastan al usarse y caducan: a la hora si no se dice otra
// cosa, y a los siete días como mucho (maxInviteTTL). Con el fichero robado, recorrer 2^60 con una
// GPU lleva del orden de un año. Un hash lento solo encarecería cada intento de alta y pondría más
// fácil saturar el relay.
func hashCode(code string) string {
	h := sha256.Sum256([]byte(NormalizeCode(code)))
	return hex.EncodeToString(h[:])
}

func randomChars(n int) string {
	b := make([]byte, n)
	rand.Read(b)
	for i := range b {
		b[i] = codeChars[b[i]&31]
	}
	return string(b)
}

func formatCode(c string) string {
	var parts []string
	for i := 0; i < len(c); i += codeGroup {
		parts = append(parts, c[i:min(i+codeGroup, len(c))])
	}
	return strings.Join(parts, "-")
}

// NewInvite crea un código que vale durante ttl. router vacío: alta de un router nuevo.
func (s *Store) NewInvite(router string, ttl time.Duration) (string, time.Time, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if router != "" && s.routerIndex(router) < 0 {
		return "", time.Time{}, ErrNotFound
	}
	code := formatCode(randomChars(codeLen))
	exp := s.now().Add(ttl).UTC().Truncate(time.Second)
	s.st.Invites = append(s.st.Invites, Invite{Hash: hashCode(code), Router: router, Expires: exp})
	return code, exp, s.save()
}

func (s *Store) inviteIndex(code string) int {
	h, now := hashCode(code), s.now()
	return slices.IndexFunc(s.st.Invites, func(i Invite) bool { return i.Hash == h && now.Before(i.Expires) })
}

// InviteValid dice si el código existe y no ha caducado (no lo gasta).
func (s *Store) InviteValid(code string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.inviteIndex(code) >= 0
}

// ParseKey acepta solo llaves ed25519 y las devuelve en formato authorized_keys sin comentario.
func ParseKey(text string) (ssh.PublicKey, string, error) {
	k, _, _, _, err := ssh.ParseAuthorizedKey([]byte(text))
	if err != nil || k.Type() != ssh.KeyAlgoED25519 {
		return nil, "", ErrInvalidKey
	}
	return k, keyString(k), nil
}

func keyString(k ssh.PublicKey) string {
	return strings.TrimSpace(string(ssh.MarshalAuthorizedKey(k)))
}

func cleanName(name string) string {
	name = strings.Map(func(r rune) rune {
		if unicode.IsPrint(r) {
			return r
		}
		return -1
	}, strings.TrimSpace(name))
	if r := []rune(name); len(r) > maxNameRunes {
		name = string(r[:maxNameRunes])
	}
	return name
}

func (s *Store) keyInUse(key string) bool {
	return slices.ContainsFunc(s.st.Routers, func(r Router) bool { return r.Key == key }) ||
		slices.ContainsFunc(s.st.Phones, func(p Phone) bool { return p.Key == key })
}

// Enroll gasta el código y da de alta lo que trae. Con un código de router nuevo hacen falta las
// dos llaves; con uno de teléfono, solo la del teléfono. Devuelve el ID del router.
func (s *Store) Enroll(code, routerKey, phoneKey, name string) (string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	i := s.inviteIndex(code)
	if i < 0 {
		return "", ErrInvalidCode
	}
	inv := s.st.Invites[i]
	_, pk, err := ParseKey(phoneKey)
	if err != nil {
		return "", err
	}
	var rk string
	if inv.Router == "" {
		if _, rk, err = ParseKey(routerKey); err != nil {
			return "", err
		}
		if rk == pk {
			return "", ErrKeyInUse
		}
	} else if strings.TrimSpace(routerKey) != "" {
		return "", ErrInvalidKey
	}
	if s.keyInUse(pk) || (rk != "" && s.keyInUse(rk)) {
		return "", ErrKeyInUse
	}
	now := s.now().UTC().Truncate(time.Second)
	name = cleanName(name)
	id := inv.Router
	if id == "" {
		id = s.newRouterID()
		s.st.Routers = append(s.st.Routers, Router{ID: id, Name: name, Key: rk, Created: now})
	}
	s.st.Phones = append(s.st.Phones, Phone{Key: pk, Router: id, Name: name, Created: now})
	s.st.Invites = slices.Delete(s.st.Invites, i, i+1)
	return id, s.save()
}

// AddRouter da de alta un router por su llave, sin código ni teléfono: para quien administra el
// relay (y las pruebas de VM). Los teléfonos se añaden luego con un código de teléfono.
func (s *Store) AddRouter(routerKey, name string) (string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	_, rk, err := ParseKey(routerKey)
	if err != nil {
		return "", err
	}
	if s.keyInUse(rk) {
		return "", ErrKeyInUse
	}
	id := s.newRouterID()
	now := s.now().UTC().Truncate(time.Second)
	s.st.Routers = append(s.st.Routers, Router{ID: id, Name: cleanName(name), Key: rk, Created: now})
	return id, s.save()
}

func (s *Store) newRouterID() string {
	id := ""
	for id == "" || s.routerIndex(id) >= 0 {
		id = strings.ToLower(randomChars(routerIDLen))
	}
	return id
}

func (s *Store) routerIndex(id string) int {
	return slices.IndexFunc(s.st.Routers, func(r Router) bool { return r.ID == id })
}

// RouterByKey devuelve el router con esa llave.
func (s *Store) RouterByKey(k ssh.PublicKey) (Router, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	key := keyString(k)
	i := slices.IndexFunc(s.st.Routers, func(r Router) bool { return r.Key == key })
	if i < 0 {
		return Router{}, false
	}
	return s.st.Routers[i], true
}

// PhoneByKey devuelve el teléfono con esa llave.
func (s *Store) PhoneByKey(k ssh.PublicKey) (Phone, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	key := keyString(k)
	i := slices.IndexFunc(s.st.Phones, func(p Phone) bool { return p.Key == key })
	if i < 0 {
		return Phone{}, false
	}
	return s.st.Phones[i], true
}

// Touch apunta que el router acaba de conectar.
func (s *Store) Touch(id string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	i := s.routerIndex(id)
	if i < 0 {
		return ErrNotFound
	}
	s.st.Routers[i].LastSeen = s.now().UTC().Truncate(time.Second)
	return s.save()
}

// Fingerprint es la huella SHA256 de una llave guardada (así se nombra a un teléfono).
func Fingerprint(key string) string {
	k, _, _, _, err := ssh.ParseAuthorizedKey([]byte(key))
	if err != nil {
		return ""
	}
	return ssh.FingerprintSHA256(k)
}

// Revoke borra un router (con sus teléfonos) por su ID, o un teléfono por su huella. Devuelve
// qué era: "router" o "phone".
func (s *Store) Revoke(id string) (string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if i := s.routerIndex(id); i >= 0 {
		s.st.Routers = slices.Delete(s.st.Routers, i, i+1)
		s.st.Phones = slices.DeleteFunc(s.st.Phones, func(p Phone) bool { return p.Router == id })
		s.st.Invites = slices.DeleteFunc(s.st.Invites, func(v Invite) bool { return v.Router == id })
		return "router", s.save()
	}
	if i := slices.IndexFunc(s.st.Phones, func(p Phone) bool { return Fingerprint(p.Key) == id }); i >= 0 {
		s.st.Phones = slices.Delete(s.st.Phones, i, i+1)
		return "phone", s.save()
	}
	return "", ErrNotFound
}

// Snapshot es una copia de lo guardado (sin los códigos caducados).
func (s *Store) Snapshot() (routers []Router, phones []Phone, invites int) {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := s.now()
	for _, i := range s.st.Invites {
		if now.Before(i.Expires) {
			invites++
		}
	}
	return slices.Clone(s.st.Routers), slices.Clone(s.st.Phones), invites
}
