package main

import (
	"crypto/tls"
	"fmt"
	"net"
	"net/http"
	"net/netip"
	"os"
	"path/filepath"
	"testing"
	"time"
)

// The mobile acceptance runner builds this package with go test -c. Only that
// test executable can serve a profile on loopback. The app still requires a LAN.
func TestMain(m *testing.M) {
	switch {
	case len(os.Args) == 2 && os.Args[1] == "addresses":
		fmt.Println(`["127.0.0.1"]`)
	case len(os.Args) == 4 && os.Args[1] == "profile":
		if err := serveLoopback(os.Args[2], os.Args[3]); err != nil {
			os.Exit(1)
		}
	default:
		os.Exit(m.Run())
	}
}

func serveLoopback(address, directory string) error {
	endpoint, err := netip.ParseAddrPort(address)
	if err != nil || endpoint.Addr().String() != "127.0.0.1" || endpoint.Port() < 1024 {
		return fmt.Errorf("expected a loopback test endpoint")
	}
	cert, err := tls.LoadX509KeyPair(filepath.Join(directory, "server.pem"), filepath.Join(directory, "server.key"))
	if err != nil {
		return err
	}
	listener, err := net.Listen("tcp4", endpoint.String())
	if err != nil {
		return err
	}
	defer listener.Close()
	server := &http.Server{
		ReadTimeout: 10 * time.Second, WriteTimeout: 25 * time.Second,
		TLSConfig: &tls.Config{MinVersion: tls.VersionTLS12, Certificates: []tls.Certificate{cert}},
	}
	server.Handler = profileAPI(profilePipe(os.Stdin, os.Stdout, func() { server.Close() }))
	fmt.Println("READY")
	if err := server.ServeTLS(listener, "", ""); err != http.ErrServerClosed {
		return err
	}
	return nil
}
