package main

import (
	"bufio"
	"bytes"
	"crypto/sha256"
	"crypto/tls"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/netip"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode/utf8"
)

// Profile mode forwards a small native API over private pipes. Only the desktop
// process knows the site and opens SQLite. The caller never supplies a local command.
type profileRequest struct {
	Operation string                     `json:"operation"`
	Token     string                     `json:"token,omitempty"`
	Version   string                     `json:"version,omitempty"`
	Item      string                     `json:"item,omitempty"`
	Revision  int64                      `json:"revision,omitempty"`
	Page      int                        `json:"page,omitempty"`
	Cursor    string                     `json:"cursor,omitempty"`
	SiteID    string                     `json:"site_id,omitempty"`
	Body      map[string]json.RawMessage `json:"body,omitempty"`
}

type profileReply struct {
	Status int             `json:"status"`
	Data   json.RawMessage `json:"data,omitempty"`
}

// The address selector and server use the same OS view of local interfaces.
// Recheck the chosen address at bind time even if it appeared in this list.
func profileAddresses(output io.Writer) error {
	addresses, err := net.InterfaceAddrs()
	if err != nil {
		return err
	}
	private := []string{}
	for _, address := range addresses {
		prefix, err := netip.ParsePrefix(address.String())
		if err == nil && prefix.Addr().Is4() && prefix.Addr().IsPrivate() {
			private = append(private, prefix.Addr().String())
		}
	}
	slices.Sort(private)
	return json.NewEncoder(output).Encode(slices.Compact(private))
}

func serveProfile(address, directory string, input io.Reader, output io.Writer) error {
	endpoint, err := netip.ParseAddrPort(address)
	if err != nil || !endpoint.Addr().Is4() || !endpoint.Addr().IsPrivate() || endpoint.Port() < 1024 || !filepath.IsAbs(directory) {
		return errors.New("invalid Desktop profile address")
	}
	subnet, err := interfaceNetwork(endpoint.Addr())
	if err != nil {
		return err
	}
	listener, err := net.Listen("tcp4", endpoint.String())
	if err != nil {
		return errors.New("listenFailed")
	}
	defer listener.Close()
	host := endpoint.Addr().String()
	if _, err := os.Stat(directory); errors.Is(err, os.ErrNotExist) {
		if os.Mkdir(directory, 0700) != nil || issueCertificate(host, directory) != nil {
			return errors.New("certificateFailed")
		}
	}
	certificates, err := newCertificateSource(host, filepath.Join(directory, "server.pem"), filepath.Join(directory, "server.key"))
	if err != nil {
		return errors.New("certificateFailed")
	}
	server := &http.Server{
		TLSConfig:         &tls.Config{MinVersion: tls.VersionTLS12, GetCertificate: certificates.getCertificate},
		ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 10 * time.Second, WriteTimeout: 25 * time.Second,
		IdleTimeout: 20 * time.Second, MaxHeaderBytes: 16 << 10, ErrorLog: log.New(io.Discard, "", 0),
	}
	if _, err := fmt.Fprintln(output, "READY"); err != nil {
		return err
	}
	server.Handler = restrictLAN(endpoint.String(), subnet, profileAPI(profilePipe(input, output, func() { server.Close() })))
	err = server.ServeTLS(listener, "", "")
	if errors.Is(err, http.ErrServerClosed) {
		return nil
	}
	return err
}

type exchange func(profileRequest) profileReply

// Never reuse a pipe after a timeout. Otherwise a late response could reach
// another phone. Closing stdin also stops the listener when the parent exits.
func profilePipe(input io.Reader, output io.Writer, stop func()) exchange {
	replies := make(chan profileReply)
	var shutdown sync.Once
	closePipe := func() { shutdown.Do(stop) }
	go func() {
		defer closePipe()
		defer close(replies)
		reader := bufio.NewScanner(input)
		reader.Buffer(nil, 3<<20) // A 2 MiB file is base64-encoded in the pipe.
		for reader.Scan() {
			var reply profileReply
			if json.Unmarshal(reader.Bytes(), &reply) != nil || reply.Status < 200 || reply.Status > 599 {
				return
			}
			select {
			case replies <- reply:
			case <-time.After(15 * time.Second):
				return
			}
		}
	}()
	var lock sync.Mutex
	writer := json.NewEncoder(output)
	writer.SetEscapeHTML(false)
	return func(message profileRequest) profileReply {
		lock.Lock()
		defer lock.Unlock()
		failure := profileReply{Status: 503}
		if err := writer.Encode(message); err != nil {
			closePipe()
			return failure
		}
		select {
		case reply, ok := <-replies:
			if ok {
				return reply
			}
		case <-time.After(15 * time.Second):
			closePipe()
		}
		return failure
	}
}

// Only allow the structured fields used by the bounded mobile operations.
// The profile checks field values, authorization and receipts inside one transaction.
func (m profileRequest) validBody() bool {
	if m.Operation == "workspace" {
		var version string
		request := m.Body["request"]
		if json.Unmarshal(m.Body["version"], &version) != nil || len(version) != 64 || len(request) < 2 || request[0] != '{' {
			return false
		}
		if len(m.Body) == 2 {
			return true
		}
		var operation, original string
		var at int64
		return len(m.Body) == 5 && json.Unmarshal(m.Body["occurredAt"], &at) == nil && at > 0 &&
			json.Unmarshal(m.Body["operationId"], &operation) == nil &&
			json.Unmarshal(m.Body["original"], &original) == nil && len(original) == 64 && len(operation) == 36
	}
	if m.Operation == "movement" {
		if len(m.Body) < 7 || len(m.Body) > 8 {
			return false
		}
		for _, key := range []string{"source", "destination"} {
			var location map[string]string
			if raw, present := m.Body[key]; present && (json.Unmarshal(raw, &location) != nil || (location != nil && (len(location) != 1 || location["id"] == ""))) {
				return false
			}
		}
	}
	if m.Operation == "appendLedger" {
		var entries []struct {
			ID          string
			Delta, Time int64
		}
		decoder := json.NewDecoder(bytes.NewReader(m.Body["movements"]))
		decoder.DisallowUnknownFields()
		if len(m.Body) != 5 || decoder.Decode(&entries) != nil || len(entries) == 0 || len(entries) > 500 {
			return false
		}
	}
	if m.Operation == "batch" {
		var entries []map[string]string
		if json.Unmarshal(m.Body["notes"], &entries) != nil || len(entries) == 0 || len(entries) > 50 {
			return false
		}
	}
	for key, value := range m.Body {
		if (m.Operation == "movement" && (key == "source" || key == "destination")) ||
			(m.Operation == "appendLedger" && key == "movements") {
			continue
		}
		if (m.Operation == "movement" && key == "version") || (m.Operation == "appendLedger" && key == "item_version") {
			if _, err := strconv.ParseInt(string(value), 10, 64); err != nil {
				return false
			}
			continue
		}
		if key == "ids" && m.Operation == "selection" {
			var ids []string
			if json.Unmarshal(value, &ids) != nil || len(ids) == 0 || len(ids) > 4 {
				return false
			}
			continue
		}
		if key == "notes" && m.Operation == "batch" {
			continue
		}
		if len(value) == 0 || value[0] != '"' {
			return false
		}
	}
	return len(m.Body) > 0
}

var historyPath = regexp.MustCompile("^/api/v1/native/offline-plants/([a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12})/history$")
var stockPath = regexp.MustCompile("^/api/v1/native/offline-stock/([a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12})(/ledger)?$")
var downloadPath = regexp.MustCompile("^/api/v1/native/offline-files/([a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12})$")

func profileAPI(send exchange) http.Handler {
	var limit sync.Mutex
	var reset time.Time
	var attempts int
	pending := make(chan struct{}, 8)
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("X-Content-Type-Options", "nosniff")
		w.Header().Set("Content-Type", "application/json")
		var message profileRequest
		switch r.Method + " " + r.URL.EscapedPath() {
		case "POST /api/v1/native/redeem":
			limit.Lock()
			if now := time.Now(); now.After(reset) {
				reset = now.Add(time.Minute)
				attempts = 0
			}
			attempts++
			exceeded := attempts > 15
			limit.Unlock()
			if exceeded {
				w.WriteHeader(429)
				return
			}
			message.Operation = "redeem"
		case "GET /api/v1/native/offline-sites":
			message.Operation = "sites"
		case "POST /api/v1/native/guest-workspace":
			message.Operation = "workspace"
		case "GET /api/v1/native/offline-journal":
			message.Operation = "journal"
		case "GET /api/v1/native/offline-stock":
			message.Operation = "stock"
		case "GET /api/v1/native/offline-plants":
			message.Operation = "plants"
		case "GET /api/v1/native/offline-files":
			message.Operation = "files"
			search := r.URL.Query().Get("search")
			if len(search) > 480 || !utf8.ValidString(search) {
				w.WriteHeader(422)
				return
			}
			value, _ := json.Marshal(search)
			message.Body = map[string]json.RawMessage{"search": value}
		case "POST /api/v1/native/offline-files/selection":
			message.Operation = "selection"
		case "GET /api/v1/native/journal-notes":
			message.Operation = "transfer"
		case "POST /api/v1/native/journal-notes":
			message.Operation = "note"
		case "POST /api/v1/native/journal-notes/batch":
			message.Operation = "batch"
		case "DELETE /api/v1/native/session":
			message.Operation = "disconnect"
		default:
			if path := historyPath.FindStringSubmatch(r.URL.EscapedPath()); path != nil && r.Method == http.MethodGet {
				message.Operation = "history"
				message.Item = path[1]
				break
			}
			if path := stockPath.FindStringSubmatch(r.URL.EscapedPath()); path != nil {
				message.Item = path[1]
				switch r.Method + path[3] {
				case "GET/ledger":
					message.Operation = "ledger"
				case "POST/ledger":
					message.Operation = "appendLedger"
				case "POST":
					message.Operation = "movement"
				default:
					w.WriteHeader(404)
					return
				}
				break
			}
			match := downloadPath.FindStringSubmatch(r.URL.EscapedPath())
			if r.Method != http.MethodGet || match == nil {
				w.WriteHeader(404)
				return
			}
			message.Operation = "download"
			id, _ := json.Marshal(match[1])
			message.Body = map[string]json.RawMessage{"id": id}
		}
		if message.Operation != "redeem" {
			value, ok := strings.CutPrefix(r.Header.Get("Authorization"), "Bearer ")
			if !ok || len(value) != 64 || len(r.Header.Values("Authorization")) != 1 {
				w.WriteHeader(401)
				return
			}
			if _, err := hex.DecodeString(value); err != nil {
				w.WriteHeader(401)
				return
			}
			message.Token = value
		}
		if message.Operation == "stock" || message.Operation == "ledger" || message.Operation == "history" {
			query := r.URL.Query()
			message.Version = query.Get("version")
			if len(message.Version) != 64 {
				w.WriteHeader(409)
				return
			}
			if message.Operation != "stock" {
				field := "item_version"
				if message.Operation == "history" {
					field = "plant_version"
					message.Cursor = query.Get("after")
					if len(message.Cursor) > 20 {
						w.WriteHeader(422)
						return
					}
				}
				revision, err := strconv.ParseInt(query.Get(field), 10, 64)
				if err != nil || revision < 1 {
					w.WriteHeader(422)
					return
				}
				message.Revision = revision
			}
		}
		if message.Operation == "plants" {
			query := r.URL.Query()
			message.Version = query.Get("version")
			if len(message.Version) != 64 {
				w.WriteHeader(409)
				return
			}
			if query.Has("page") {
				page, err := strconv.Atoi(query.Get("page"))
				if err != nil || page < 1 || page > 20 {
					w.WriteHeader(422)
					return
				}
				message.Page = page
			}
		}
		if message.Operation == "journal" {
			query := r.URL.Query()
			message.Version = query.Get("version")
			message.Cursor = query.Get("cursor")
			if len(message.Version) != 64 || len(message.Cursor) > 20 {
				w.WriteHeader(409)
				return
			}
		}
		if message.Operation == "transfer" {
			query := r.URL.Query()
			message.Version = query.Get("version")
			message.Cursor = query.Get("after")
			message.SiteID = query.Get("site_id")
			if len(message.Version) != 64 || len(message.SiteID) != 36 || (message.Cursor != "" && len(message.Cursor) != 36) {
				w.WriteHeader(422)
				return
			}
		}
		if r.Method == http.MethodPost {
			maxBody := int64(32 << 10)
			if message.Operation == "appendLedger" {
				maxBody = 56 << 10 // 500 movements plus the envelope fit in the host's 64 KiB frame.
			}
			if r.ContentLength > maxBody {
				w.WriteHeader(413)
				return
			}
			if !strings.EqualFold(strings.TrimSpace(strings.SplitN(r.Header.Get("Content-Type"), ";", 2)[0]), "application/json") {
				w.WriteHeader(415)
				return
			}
			data, err := io.ReadAll(http.MaxBytesReader(w, r.Body, maxBody))
			var oversized *http.MaxBytesError
			if errors.As(err, &oversized) {
				w.WriteHeader(413)
				return
			}
			if err != nil || !utf8.Valid(data) || json.Unmarshal(data, &message.Body) != nil || !message.validBody() {
				w.WriteHeader(422)
				return
			}
		}
		if message.Operation == "appendLedger" || message.Operation == "movement" || message.Operation == "workspace" {
			frame, err := json.Marshal(message)
			if err != nil || len(frame) >= 65535 {
				w.WriteHeader(413)
				return
			}
		}
		select {
		case pending <- struct{}{}:
			defer func() { <-pending }()
		default:
			w.WriteHeader(503)
			return
		}
		result := send(message)
		if message.Operation == "download" && result.Status == http.StatusOK {
			var content []byte
			if json.Unmarshal(result.Data, &content) != nil || len(content) == 0 || len(content) > 2<<20 {
				w.WriteHeader(http.StatusBadGateway)
				return
			}
			w.Header().Set("ETag", fmt.Sprintf("\"%x\"", sha256.Sum256(content)))
			w.Header().Set("Content-Type", "application/octet-stream")
			w.Header().Set("Content-Disposition", "attachment")
			http.ServeContent(w, r, "", time.Time{}, bytes.NewReader(content))
			return
		}
		w.WriteHeader(result.Status)
		if result.Status != 204 {
			json.NewEncoder(w).Encode(result)
		}
	})
}
