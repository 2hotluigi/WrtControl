// wrtc-relay es el servidor intermedio del acceso remoto de WrtControl y su administración.
//
//	wrtc-relay serve [-listen :2443] [-data /data] [-public nombre:443]
//	wrtc-relay invite [-ttl 1h]      código de un solo uso para dar de alta un router
//	wrtc-relay list                  routers, si están conectados, y sus teléfonos
//	wrtc-relay revoke ID|HUELLA      quita un router (con sus teléfonos) o un teléfono
//	wrtc-relay hostkey               llave y huella del relay
//	wrtc-relay add-router [-key K]   da de alta un router por su llave (sin código; sin -key, de la entrada)
//	wrtc-relay probe ID              ¿se llega a la web del router por su túnel?
package main

import (
	"bufio"
	"context"
	"errors"
	"flag"
	"fmt"
	"log/slog"
	"net"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"time"

	"golang.org/x/crypto/ssh"

	"dev.angel.wrtcontrol/relay"
)

const (
	storeFile   = "relay.json"
	hostKeyFile = "host_ed25519"
	socketFile  = "admin.sock"
	timeLayout  = "2006-01-02 15:04"
)

func main() {
	if len(os.Args) < 2 {
		usage()
	}
	cmd, args := os.Args[1], os.Args[2:]
	fs := flag.NewFlagSet(cmd, flag.ExitOnError)
	data := fs.String("data", envOr("WRTC_RELAY_DATA", "/data"), "carpeta de datos")
	var err error
	switch cmd {
	case "serve":
		listen := fs.String("listen", ":2443", "dirección donde escucha")
		public := fs.String("public", os.Getenv("WRTC_RELAY_PUBLIC"), "nombre:puerto visto desde internet")
		fs.Parse(args)
		err = serve(*data, *listen, *public)
	case "invite":
		ttl := fs.Duration("ttl", time.Hour, "cuánto vale el código")
		fs.Parse(args)
		err = invite(*data, *ttl)
	case "list":
		fs.Parse(args)
		err = list(*data)
	case "revoke":
		fs.Parse(args)
		if fs.NArg() != 1 {
			usage()
		}
		err = revoke(*data, fs.Arg(0))
	case "hostkey":
		fs.Parse(args)
		err = hostkey(*data)
	case "add-router":
		key := fs.String("key", "", "llave pública del router (ssh-ed25519 …)")
		name := fs.String("name", "", "nombre para la lista")
		fs.Parse(args)
		err = addRouter(*data, *key, *name)
	case "probe":
		fs.Parse(args)
		if fs.NArg() != 1 {
			usage()
		}
		err = probe(*data, fs.Arg(0))
	default:
		usage()
	}
	if err != nil {
		fmt.Fprintln(os.Stderr, "error:", err)
		os.Exit(1)
	}
}

func usage() {
	fmt.Fprintln(os.Stderr, "uso: wrtc-relay serve|invite|list|revoke|hostkey|add-router|probe [opciones]")
	os.Exit(2)
}

func envOr(name, def string) string {
	if v := os.Getenv(name); v != "" {
		return v
	}
	return def
}

func serve(data, listen, public string) error {
	log := slog.New(slog.NewTextHandler(os.Stderr, nil))
	key, err := relay.LoadOrCreateHostKey(filepath.Join(data, hostKeyFile))
	if err != nil {
		return err
	}
	store, err := relay.OpenStore(filepath.Join(data, storeFile))
	if err != nil {
		return err
	}
	srv := relay.New(relay.Config{HostKey: key, Store: store, Log: log})

	sock := filepath.Join(data, socketFile)
	os.Remove(sock)
	adm, err := net.Listen("unix", sock)
	if err != nil {
		return err
	}
	defer adm.Close()
	os.Chmod(sock, 0o600)
	go srv.ServeAdmin(adm, public)

	ln, err := net.Listen("tcp", listen)
	if err != nil {
		return err
	}
	log.Info("relay en marcha", "escucha", listen, "huella", ssh.FingerprintSHA256(key.PublicKey()))

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	go func() {
		<-ctx.Done()
		ln.Close()
	}()
	err = srv.Serve(ln)
	srv.Shutdown(context.Background())
	if ctx.Err() != nil && errors.Is(err, net.ErrClosed) {
		return nil
	}
	return err
}

func socket(data string) string { return filepath.Join(data, socketFile) }

func invite(data string, ttl time.Duration) error {
	r, err := relay.Admin(socket(data), relay.AdminRequest{Cmd: "invite", TTL: ttl})
	if err != nil {
		return err
	}
	fmt.Printf("Código:  %s\nCaduca:  %s\nHuella:  %s\n", r.Code, r.Expires.Local().Format(timeLayout), r.Fingerprint)
	if r.Link != "" {
		fmt.Printf("Enlace:  %s\n", r.Link)
	}
	return nil
}

func list(data string) error {
	r, err := relay.Admin(socket(data), relay.AdminRequest{Cmd: "list"})
	if err != nil {
		return err
	}
	if len(r.Routers) == 0 {
		fmt.Println("Ningún router dado de alta.")
	}
	for _, rt := range r.Routers {
		state := "desconectado"
		if rt.Online {
			state = "conectado"
		}
		seen := "nunca"
		if !rt.LastSeen.IsZero() {
			seen = rt.LastSeen.Local().Format(timeLayout)
		}
		fmt.Printf("%s  %-12s  %s (última conexión: %s)  %q\n", rt.ID, state, rt.Key, seen, rt.Name)
		for _, p := range rt.Phones {
			fmt.Printf("    teléfono %s  desde %s  %q\n", p.Fingerprint, p.Created.Local().Format(timeLayout), p.Name)
		}
	}
	if r.Invites > 0 {
		fmt.Printf("Códigos sin usar: %d\n", r.Invites)
	}
	return nil
}

func revoke(data, id string) error {
	r, err := relay.Admin(socket(data), relay.AdminRequest{Cmd: "revoke", ID: id})
	if err != nil {
		return err
	}
	what := map[string]string{"router": "Router", "phone": "Teléfono"}[r.Revoked]
	fmt.Printf("%s quitado y desconectado.\n", what)
	return nil
}

func hostkey(data string) error {
	r, err := relay.Admin(socket(data), relay.AdminRequest{Cmd: "hostkey"})
	if err != nil {
		return err
	}
	fmt.Printf("%s\n%s\n", r.HostKey, r.Fingerprint)
	return nil
}

func addRouter(data, key, name string) error {
	if key == "" { // sin -key, de la entrada estándar (así no hay comillas que se pierdan por ssh)
		line, err := bufio.NewReader(os.Stdin).ReadString('\n')
		if err != nil && line == "" {
			return err
		}
		key = strings.TrimSpace(line)
	}
	r, err := relay.Admin(socket(data), relay.AdminRequest{Cmd: "add-router", Key: key, Name: name})
	if err != nil {
		return err
	}
	fmt.Println(r.RouterID)
	return nil
}

func probe(data, id string) error {
	if _, err := relay.Admin(socket(data), relay.AdminRequest{Cmd: "probe", ID: id}); err != nil {
		return err
	}
	fmt.Println("El router contesta en su web por el túnel.")
	return nil
}
