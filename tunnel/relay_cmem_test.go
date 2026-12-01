//go:build linux

package wrtcvpn

import (
	"strings"
	"syscall"
	"testing"

	"golang.org/x/crypto/ssh"
)

// La llave que llega de Java por gomobile no está en la memoria de Go (no se copia). Aquí se pone
// en memoria de mmap, que tampoco es de Go, para comprobar que se puede entrar en el relay (firmar)
// y seguir usándolo después de que esa memoria se suelte. Antes de copiarla, el runtime de Go
// abortaba ("getWeakHandle on invalid pointer") y se llevaba el proceso.
func TestRelayKeyOutsideGoMemory(t *testing.T) {
	r := newFakeRelay(t)
	phone := NewRelayKey()
	pk, _ := RelayAuthorizedKey(phone)
	r.addPhone(pk)

	mem, err := syscall.Mmap(-1, 0, syscall.Getpagesize(), syscall.PROT_READ|syscall.PROT_WRITE, syscall.MAP_ANON|syscall.MAP_PRIVATE)
	if err != nil {
		t.Skip("sin mmap:", err)
	}
	foreign := mem[:len(phone)]
	copy(foreign, phone)

	hostKey := strings.TrimSpace(string(ssh.MarshalAuthorizedKey(r.hostKey)))
	tun, err := StartRelay(r.addr, hostKey, foreign, r.routerID, 5000)
	if err != nil {
		t.Fatal(err)
	}
	defer tun.Stop()
	// Java ya soltó su memoria: aquí se borra y se quita para que, si se usara, fallara.
	for i := range foreign {
		foreign[i] = 0
	}
	if err := syscall.Munmap(mem); err != nil {
		t.Fatal(err)
	}
	r.dropAll() // obliga a volver a entrar (a firmar otra vez) con la llave guardada
	if got := echo(t, tun.LocalPort()); got != "router:hola" {
		t.Fatalf("tras soltar la memoria de la llave: %q", got)
	}
}
