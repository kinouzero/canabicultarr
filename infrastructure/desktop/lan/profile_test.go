package main

import (
	"encoding/json"
	"io"
	"net/http/httptest"
	"net/netip"
	"strings"
	"testing"
	"time"
)

func TestProfileAllowsOnlyNativeMobileRequestsFromTheSelectedNetwork(t *testing.T) {
	var received []profileRequest
	api := restrictLAN("192.168.10.2:8420", netip.MustParsePrefix("192.168.10.0/24"), profileAPI(func(m profileRequest) profileReply {
		received = append(received, m)
		return profileReply{Status: 200, Data: json.RawMessage(`{"result":true}`)}
	}))
	token := strings.Repeat("a", 64)
	site := "c2826f3b-9ba7-4096-99c8-ab17bdead731"
	after := "edb7ad88-8943-4f25-8316-47931feae478"
	for _, test := range []struct {
		method, path, body      string
		authenticated, neighbor bool
		status                  int
	}{
		{"POST", "invite", "{}", true, true, 404},
		{"GET", "offline-sites", "", false, true, 401},
		{"GET", "offline-sites", "", true, false, 403},
		{"POST", "journal-notes", "{}", true, true, 422},
		{"POST", "journal-notes", strings.Repeat("x", 33000), true, true, 413},
		{"POST", "redeem", `{"operation":"invite","local":"true"}`, false, true, 200},
		{"GET", "offline-sites", "", true, true, 200},
		{"GET", "offline-journal?version=" + token + "&cursor=3", "", true, true, 200},
		{"GET", "journal-notes?version=" + token, "", true, true, 422},
		{"GET", "journal-notes?version=" + token + "&site_id=" + site + "&after=" + after, "", true, true, 200},
		{"DELETE", "session", "", true, true, 200},
	} {
		r := httptest.NewRequest(test.method, "/api/v1/native/"+test.path, strings.NewReader(test.body))
		r.Host = "192.168.10.2:8420"
		r.Header.Set("Content-Type", "application/json; charset=utf-8")
		if test.authenticated {
			r.Header.Set("Authorization", "Bearer "+token)
		}
		if test.neighbor {
			r.RemoteAddr = "192.168.10.24:5543"
		}
		w := httptest.NewRecorder()
		api.ServeHTTP(w, r)
		if w.Code != test.status {
			t.Errorf("%s returned %d, want %d", test.path, w.Code, test.status)
		}
	}
	if len(received) != 5 || received[0].Operation != "redeem" || received[1].Token != token ||
		received[2].Cursor != "3" || received[2].Version != token || received[3].Operation != "transfer" ||
		received[3].SiteID != site || received[3].Cursor != after || received[4].Operation != "disconnect" {
		t.Error("a blocked route reached the profile or the request changed")
	}
}

func TestGuestWorkspaceOnlyForwardsBoundedAuthenticatedRequests(t *testing.T) {
	version := strings.Repeat("a", 64)
	body := `{"version":"` + version + `","request":{"screen":"serverHome"}}`
	var received []profileRequest
	api := profileAPI(func(m profileRequest) profileReply {
		received = append(received, m)
		return profileReply{Status: 200}
	})
	for _, test := range []struct {
		body       string
		authorized bool
		want       int
	}{
		{body, false, 401}, {body, true, 200},
		{strings.TrimSuffix(body, "}") + `,"occurredAt":1798386000000,"operationId":"0cf8e3cc-ad00-4146-90d8-20fce9477f2a","original":"` + version + `"}`, true, 200},
		{strings.TrimSuffix(body, "}") + `,"original":"` + version + `"}`, true, 422},
		{`{"request":{}}`, true, 422},
		{strings.Replace(body, "request", "operation", 1), true, 422},
		{strings.Replace(body, "serverHome", strings.Repeat("x", 32768), 1), true, 413},
	} {
		r := httptest.NewRequest("POST", "/api/v1/native/guest-workspace", strings.NewReader(test.body))
		r.Header.Set("Content-Type", "application/json")
		if test.authorized {
			r.Header.Set("Authorization", "Bearer "+version)
		}
		w := httptest.NewRecorder()
		api.ServeHTTP(w, r)
		if w.Code != test.want {
			t.Errorf("got %d, want %d", w.Code, test.want)
		}
	}
	if len(received) != 2 || received[0].Operation != "workspace" || received[0].Token != version {
		t.Fatal("invalid guest request forwarded")
	}
}

func TestProfilePlantPages(t *testing.T) {
	token := strings.Repeat("a", 64)
	version := strings.Repeat("b", 64)
	var pages []int
	api := profileAPI(func(m profileRequest) profileReply {
		if m.Operation != "plants" || m.Token != token || m.Version != version || m.SiteID != "" {
			t.Fatal("invalid plant request forwarded")
		}
		pages = append(pages, m.Page)
		return profileReply{Status: 200}
	})
	for _, test := range []struct {
		params string
		status int
	}{
		{"", 409},
		{"version=" + version, 200},
		{"version=" + version + "&page=2&site_id=other", 200},
		{"version=" + version + "&page=0", 422},
		{"version=" + version + "&page=21", 422},
		{"version=" + version + "&page=x", 422},
	} {
		r := httptest.NewRequest("GET", "/api/v1/native/offline-plants?"+test.params, nil)
		r.Header.Set("Authorization", "Bearer "+token)
		w := httptest.NewRecorder()
		api.ServeHTTP(w, r)
		if w.Code != test.status {
			t.Errorf("returned %d, want %d", w.Code, test.status)
		}
	}
	if len(pages) != 2 || pages[0] != 0 || pages[1] != 2 {
		t.Fatal("unexpected plant pages")
	}
}

func TestProfileJournalBatch(t *testing.T) {
	const payload = `{"version":"revision","notes":[{"title":"First\nline"},{"title":"Deuxième"}]}`
	calls := 0
	api := profileAPI(func(m profileRequest) profileReply {
		calls++
		if m.Operation != "batch" || string(m.Body["notes"]) != `[{"title":"First\nline"},{"title":"Deuxième"}]` {
			t.Fatal("journal batch changed in transit")
		}
		return profileReply{Status: 201}
	})
	for _, test := range []struct {
		path, body string
		auth       bool
		status     int
	}{
		{"journal-notes/batch", payload, true, 201},
		{"journal-notes/batch", payload, false, 401},
		{"journal-notes/batch", strings.Repeat("x", 33000), true, 413},
		{"journal-notes/batch", "{\"notes\":[{\"body\":\"\xff\"}]}", true, 422},
		{"journal-notes/batch", `{"notes":[]}`, true, 422},
		{"journal-notes/batch", `{"notes":[{"title":{"nested":"x"}}]}`, true, 422},
		{"journal-notes/batch", `{"notes":[` + strings.Repeat("{},", 50) + `{}]}`, true, 422},
		{"journal-notes", payload, true, 422},
	} {
		r := httptest.NewRequest("POST", "/api/v1/native/"+test.path, strings.NewReader(test.body))
		r.ContentLength = -1 // A streamed request has no declared length.
		r.Header.Set("Content-Type", "application/json")
		if test.auth {
			r.Header.Set("Authorization", "Bearer "+strings.Repeat("a", 64))
		}
		w := httptest.NewRecorder()
		api.ServeHTTP(w, r)
		if w.Code != test.status {
			t.Errorf("%s returned %d, want %d", test.path, w.Code, test.status)
		}
	}
	if calls != 1 {
		t.Fatalf("unexpected requests forwarded to profile: %d", calls)
	}
}

func TestProfilePipesAndOwnerShutdown(t *testing.T) {
	input, writer := io.Pipe()
	reader, output := io.Pipe()
	defer reader.Close()
	defer output.Close()
	defer input.Close()
	closed := make(chan struct{})
	send := profilePipe(input, output, func() { close(closed) })
	result := make(chan profileReply, 1)
	go func() {
		result <- send(profileRequest{Operation: "note", Body: map[string]json.RawMessage{"title": json.RawMessage(`"Un\nDeux"`)}})
	}()
	var request profileRequest
	if err := json.NewDecoder(reader).Decode(&request); err != nil || string(request.Body["title"]) != `"Un\nDeux"` {
		t.Fatal("broken request frame")
	}
	if err := json.NewEncoder(writer).Encode(profileReply{Status: 201}); err != nil {
		t.Fatal(err)
	}
	if reply := <-result; reply.Status != 201 {
		t.Fatal("missing response")
	}
	writer.Close()
	select {
	case <-closed:
	case <-time.After(2 * time.Second):
		t.Fatal("profile kept listening after owner exit")
	}
}

func TestProfileDownloadsAreAuthenticatedAndResumable(t *testing.T) {
	id := "c2826f3b-9ba7-4096-99c8-ab17bdead731"
	const prefix = "/api/v1/native/offline-files/"
	api := profileAPI(func(m profileRequest) profileReply {
		if m.Operation != "download" || string(m.Body["id"]) != "\""+id+"\"" {
			t.Fatalf("unexpected operation %s", m.Operation)
		}
		data, _ := json.Marshal([]byte("abcdefgh"))
		return profileReply{Status: 200, Data: data}
	})
	tag := ""
	for _, test := range []struct {
		path     string
		status   int
		expected string
	}{
		{id, 401, ""}, {"%2F" + id, 404, ""}, {"selection", 404, ""}, {id, 200, "abcdefgh"}, {id, 206, "efgh"},
	} {
		r := httptest.NewRequest("GET", prefix+test.path, nil)
		if test.status != 401 {
			r.Header.Set("Authorization", "Bearer "+strings.Repeat("a", 64))
		}
		if test.status == 206 {
			r.Header.Set("Range", "bytes=4-")
			r.Header.Set("If-Range", tag)
		}
		w := httptest.NewRecorder()
		api.ServeHTTP(w, r)
		if w.Code != test.status || w.Body.String() != test.expected {
			t.Fatalf("expected %d, received %d", test.status, w.Code)
		}
		if test.status == 200 {
			tag = w.Header().Get("ETag")
			if len(tag) != 66 {
				t.Fatal("missing checksum")
			}
		}
	}
}
