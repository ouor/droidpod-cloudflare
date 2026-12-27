package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"io"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

var (
	testPNG1x1 = func() []byte {
		b, _ := base64.StdEncoding.DecodeString("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=")
		return b
	}()
	testJPEGBytes = []byte{0xff, 0xd8, 0xff, 0xe0, 0x00, 0x10, 'J', 'F', 'I', 'F', 0x00, 0xff, 0xd9}
	testWebPBytes = []byte{'R', 'I', 'F', 'F', 0x10, 0x00, 0x00, 0x00, 'W', 'E', 'B', 'P', 'V', 'P', '8', ' '}
	testPDFBytes  = []byte("%PDF-1.7\n1 0 obj<<>>endobj\n%%EOF\n")
)

func TestFileRulesValidationAndSniffing(t *testing.T) {
	if !matchesMIMEContent(mimePNG, testPNG1x1) {
		t.Error("valid PNG rejected")
	}
	if !matchesMIMEContent(mimeJPEG, testJPEGBytes) {
		t.Error("valid JPEG rejected")
	}
	if !matchesMIMEContent(mimeWebP, testWebPBytes) {
		t.Error("valid WebP rejected")
	}
	if !matchesMIMEContent(mimePDF, testPDFBytes) {
		t.Error("valid PDF rejected")
	}
	if !matchesMIMEContent(mimeText, []byte("hello world\n")) {
		t.Error("valid text rejected")
	}
	if !matchesMIMEContent(mimeCSV, []byte("a,b\n1,2\n")) {
		t.Error("valid csv rejected")
	}

	// Mismatches and dangerous payloads disguised as text/images must be rejected.
	if matchesMIMEContent(mimePNG, testJPEGBytes) {
		t.Error("JPEG accepted as PNG")
	}
	if matchesMIMEContent(mimeText, []byte("<html><script>alert(1)</script></html>")) {
		t.Error("HTML accepted as text/plain")
	}
	if matchesMIMEContent(mimeText, []byte("\uFEFF  <!DOCTYPE html><body>x</body>")) {
		t.Error("BOM HTML accepted as text/plain")
	}
	if matchesMIMEContent(mimeText, []byte("<svg onload=alert(1)>")) {
		t.Error("SVG accepted as text/plain")
	}
	if matchesMIMEContent(mimeText, []byte{'P', 'K', 3, 4, 'a', 'p', 'k'}) {
		t.Error("ZIP/APK magic accepted as text/plain")
	}
	if matchesMIMEContent(mimeText, []byte{0x7f, 'E', 'L', 'F', 0x02}) {
		t.Error("ELF binary accepted as text/plain")
	}
	if matchesMIMEContent(mimeText, []byte{'h', 'i', 0x00, 'x'}) {
		t.Error("NUL byte accepted as text/plain")
	}
	if matchesMIMEContent(mimeText, []byte{0xff, 0xfe, 0xfd}) {
		t.Error("invalid UTF-8 accepted as text/plain")
	}

	if isMIMEAllowedForDestination(mimePDF, fileDestGallery) {
		t.Error("PDF should not be allowed in gallery")
	}
	if !isMIMEAllowedForDestination(mimePDF, fileDestDownloads) {
		t.Error("PDF should be allowed in downloads")
	}

	for _, bad := range []string{"", "   ", " lead.png", "../a.png", "a/b.png", "a\\b.png", ".hidden.png", "a..b.png", "a:b.png", strings.Repeat("a", 129)} {
		if validateFilename(bad) == "" {
			t.Errorf("validateFilename(%q) unexpectedly succeeded", bad)
		}
	}
	if msg := validateFilename("openchat-cover.png"); msg != "" {
		t.Errorf("valid filename failed: %s", msg)
	}
	if got := sanitizeFilename("../../evil/cover.png", mimePNG, "fallback"); got != "cover.png" {
		t.Errorf("sanitizeFilename = %q, want cover.png", got)
	}
	// M5: Unicode code-point length parity with Java (50 Hangul chars = 150 UTF-8 bytes but 50 runes -> valid).
	korean50 := strings.Repeat("가", 50) + ".png"
	if msg := validateFilename(korean50); msg != "" {
		t.Errorf("50-rune Korean filename should be valid, got: %s", msg)
	}
	korean129 := strings.Repeat("가", 129)
	if validateFilename(korean129) == "" {
		t.Errorf("129-rune Korean filename should be rejected")
	}
	clipped := sanitizeFilename(strings.Repeat("한", 140)+".png", mimePNG, "fb")
	if !strings.HasSuffix(clipped, ".png") || len([]rune(clipped)) > maxFilenameLen {
		t.Errorf("rune-clipped Korean filename invalid: %q (runes=%d)", clipped, len([]rune(clipped)))
	}
	if got := routeLabel("/files/file_super_secret_token"); got != "/files/(id)" {
		t.Errorf("routeLabel leaked file_id: %q", got)
	}
	if got := routeLabel("/files"); got != "/files" {
		t.Errorf("routeLabel(/files) = %q", got)
	}
}

func TestPhoneFilesMCPValidation(t *testing.T) {
	app := newBridgeApp(t, func(req bridgeRequest) any {
		return map[string]any{"outcome": outcomeSent, "action": req.Params["action"]}
	})
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", ClientName: "Agent"})

	validWrite := map[string]any{
		"action":       "write",
		"filename":     "openchat-cover.png",
		"mime_type":    "image/png",
		"destination":  "gallery",
		"operation_id": "op-1",
		"sha256":       sha256HexBytes(testPNG1x1),
		"data_base64":  base64.StdEncoding.EncodeToString(testPNG1x1),
	}
	text, isErr := callTool(t, app, ctx, "files", validWrite)
	if isErr {
		t.Fatalf("valid write failed: %s", text)
	}

	// Oversized inline payload returns file_too_large with max_bytes.
	big := make([]byte, maxInlineFileBytes+1)
	copy(big, testPNG1x1)
	text, isErr = callTool(t, app, ctx, "files", map[string]any{
		"action":       "write",
		"filename":     "huge.png",
		"mime_type":    "image/png",
		"destination":  "gallery",
		"operation_id": "op-big",
		"data_base64":  base64.StdEncoding.EncodeToString(big),
	})
	out := decode(t, text)
	if !isErr || out["error_code"] != "file_too_large" || out["max_bytes"] != float64(maxInlineFileBytes) {
		t.Fatalf("oversized write: isErr=%v %v", isErr, out)
	}

	// Wrong magic bytes returns invalid_file_type.
	text, isErr = callTool(t, app, ctx, "files", map[string]any{
		"action":       "write",
		"filename":     "fake.png",
		"mime_type":    "image/png",
		"destination":  "gallery",
		"operation_id": "op-fake",
		"data_base64":  base64.StdEncoding.EncodeToString([]byte("not a png")),
	})
	out = decode(t, text)
	if !isErr || out["error_code"] != "invalid_file_type" {
		t.Fatalf("mismatched mime: isErr=%v %v", isErr, out)
	}

	// PDF to gallery returns invalid_file_type.
	text, isErr = callTool(t, app, ctx, "files", map[string]any{
		"action":       "write",
		"filename":     "doc.pdf",
		"mime_type":    "application/pdf",
		"destination":  "gallery",
		"operation_id": "op-pdf-gallery",
		"data_base64":  base64.StdEncoding.EncodeToString(testPDFBytes),
	})
	out = decode(t, text)
	if !isErr || out["error_code"] != "invalid_file_type" {
		t.Fatalf("pdf to gallery: isErr=%v %v", isErr, out)
	}

	// Checksum mismatch returns checksum_mismatch.
	text, isErr = callTool(t, app, ctx, "files", map[string]any{
		"action":       "write",
		"filename":     "cover.png",
		"mime_type":    "image/png",
		"destination":  "gallery",
		"operation_id": "op-sha",
		"sha256":       strings.Repeat("0", 64),
		"data_base64":  base64.StdEncoding.EncodeToString(testPNG1x1),
	})
	out = decode(t, text)
	if !isErr || out["error_code"] != "checksum_mismatch" {
		t.Fatalf("checksum mismatch: isErr=%v %v", isErr, out)
	}

	// Cross-action arguments rejected with invalid_args.
	text, isErr = callTool(t, app, ctx, "files", map[string]any{
		"action":      "copy",
		"source":      "file_abc",
		"destination": "downloads",
		"data_base64": "AAAA",
	})
	out = decode(t, text)
	if !isErr || out["error_code"] != "invalid_args" {
		t.Fatalf("cross-action args: isErr=%v %v", isErr, out)
	}

	// list and get valid calls pass validation.
	if text, isErr := callTool(t, app, ctx, "files", map[string]any{"action": "list", "location": "inbox", "limit": 10}); isErr {
		t.Fatalf("valid list failed: %s", text)
	}
	if text, isErr := callTool(t, app, ctx, "files", map[string]any{"action": "get", "file_id": "inbox_abc123", "encoding": "metadata"}); isErr {
		t.Fatalf("valid get failed: %s", text)
	}
}

func TestHTTPFileUploadAndDownload(t *testing.T) {
	link := newLocalLink("file-test-secret")
	stored := map[string]struct {
		client   string
		filename string
		mimeType string
		sha256   string
		data     []byte
	}{}

	bridge := httptest.NewServer(link.handler(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case linkFileUploadPath:
			raw, _ := io.ReadAll(r.Body)
			metaJSON, data, err := decodeFileFrame(raw)
			if err != nil {
				http.Error(w, "bad frame", http.StatusBadRequest)
				return
			}
			var meta struct {
				CallerID string `json:"caller_id"`
				Filename string `json:"filename"`
				MimeType string `json:"mime_type"`
			}
			_ = json.Unmarshal(metaJSON, &meta)
			id := "file_uploaded01"
			sha := sha256HexBytes(data)
			stored[id] = struct {
				client   string
				filename string
				mimeType string
				sha256   string
				data     []byte
			}{meta.CallerID, meta.Filename, meta.MimeType, sha, append([]byte(nil), data...)}
			w.WriteHeader(http.StatusCreated)
			_ = json.NewEncoder(w).Encode(map[string]any{
				"ok":                  true,
				"file_id":             id,
				"file_id_ttl_seconds": 300,
				"filename":            meta.Filename,
				"mime_type":           meta.MimeType,
				"size_bytes":          len(data),
				"sha256":              sha,
				"download_path":       "/files/" + id,
			})
		case "/rpc/file-download":
			var req struct {
				CallerID string `json:"caller_id"`
				FileID   string `json:"file_id"`
			}
			_ = json.NewDecoder(r.Body).Decode(&req)
			item, ok := stored[req.FileID]
			if !ok || item.client != req.CallerID {
				w.WriteHeader(http.StatusNotFound)
				_ = json.NewEncoder(w).Encode(map[string]any{"ok": false, "error_code": "file_id_not_found"})
				return
			}
			meta, _ := json.Marshal(map[string]any{
				"ok":        true,
				"file_id":   req.FileID,
				"filename":  item.filename,
				"mime_type": item.mimeType,
				"sha256":    item.sha256,
			})
			framed, _ := encodeFileFrame(meta, item.data)
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write(framed)
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	})))
	t.Cleanup(bridge.Close)

	app, _, srv := newTestApp(t)
	app.localRPCURL = bridge.URL + "/rpc"
	app.link = link

	// Pair one control client and one read-only client.
	controlTok := seedToken(app, "client_ctrl", "Controller")
	otherTok := seedToken(app, "client_other", "Other")

	// 1. Unauthenticated upload/download -> 401.
	resp, err := http.Post(srv.URL+"/files", "image/png", bytes.NewReader(testPNG1x1))
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("unauth upload status = %d, want 401", resp.StatusCode)
	}

	// 3. Paused -> 503 server_paused.
	app.setPaused(true)
	req, _ := http.NewRequest(http.MethodPost, srv.URL+"/files", bytes.NewReader(testPNG1x1))
	req.Header.Set("Authorization", "Bearer "+controlTok)
	req.Header.Set("Content-Type", "image/png")
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusServiceUnavailable {
		t.Fatalf("paused upload status = %d, want 503", resp.StatusCode)
	}
	app.setPaused(false)

	// 4. Raw binary upload with X-Filename + X-Sha256 -> 201 Created.
	req, _ = http.NewRequest(http.MethodPost, srv.URL+"/files", bytes.NewReader(testPNG1x1))
	req.Header.Set("Authorization", "Bearer "+controlTok)
	req.Header.Set("Content-Type", "image/png")
	req.Header.Set("X-Filename", "openchat-cover.png")
	req.Header.Set("X-Sha256", sha256HexBytes(testPNG1x1))
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	var up map[string]any
	_ = json.NewDecoder(resp.Body).Decode(&up)
	resp.Body.Close()
	if resp.StatusCode != http.StatusCreated || up["file_id"] != "file_uploaded01" {
		t.Fatalf("raw upload: status=%d body=%v", resp.StatusCode, up)
	}

	// 5. Multipart upload: ignores non-"file" file fields, rejects duplicate "file" fields, accepts valid "file".
	var mbWrong bytes.Buffer
	mwWrong := multipart.NewWriter(&mbWrong)
	thumb, _ := mwWrong.CreateFormFile("thumbnail", "thumb.png")
	_, _ = thumb.Write(testPNG1x1)
	_ = mwWrong.Close()
	req, _ = http.NewRequest(http.MethodPost, srv.URL+"/files", &mbWrong)
	req.Header.Set("Authorization", "Bearer "+controlTok)
	req.Header.Set("Content-Type", mwWrong.FormDataContentType())
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusBadRequest {
		t.Fatalf("multipart without file field status = %d, want 400", resp.StatusCode)
	}

	var mbDup bytes.Buffer
	mwDup := multipart.NewWriter(&mbDup)
	p1, _ := mwDup.CreateFormFile("file", "a.pdf")
	_, _ = p1.Write(testPDFBytes)
	p2, _ := mwDup.CreateFormFile("file", "b.pdf")
	_, _ = p2.Write(testPDFBytes)
	_ = mwDup.Close()
	req, _ = http.NewRequest(http.MethodPost, srv.URL+"/files", &mbDup)
	req.Header.Set("Authorization", "Bearer "+controlTok)
	req.Header.Set("Content-Type", mwDup.FormDataContentType())
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusBadRequest {
		t.Fatalf("multipart duplicate file fields status = %d, want 400", resp.StatusCode)
	}

	var mb bytes.Buffer
	mw := multipart.NewWriter(&mb)
	otherPart, _ := mw.CreateFormFile("thumbnail", "thumb.png")
	_, _ = otherPart.Write(testPNG1x1)
	part, _ := mw.CreateFormFile("file", "quote.pdf")
	_, _ = part.Write(testPDFBytes)
	_ = mw.Close()
	req, _ = http.NewRequest(http.MethodPost, srv.URL+"/files", &mb)
	req.Header.Set("Authorization", "Bearer "+controlTok)
	req.Header.Set("Content-Type", mw.FormDataContentType())
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusCreated {
		t.Fatalf("multipart upload status = %d, want 201", resp.StatusCode)
	}

	// 6. Download own handle -> 200 OK with security headers and exact bytes.
	req, _ = http.NewRequest(http.MethodGet, srv.URL+"/files/file_uploaded01", nil)
	req.Header.Set("Authorization", "Bearer "+controlTok)
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	dlBytes, _ := io.ReadAll(resp.Body)
	resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("download status = %d, want 200", resp.StatusCode)
	}
	if !bytes.Equal(dlBytes, testPDFBytes) {
		t.Fatalf("downloaded bytes mismatch: got %d bytes", len(dlBytes))
	}
	if resp.Header.Get("X-Content-Type-Options") != "nosniff" {
		t.Errorf("missing nosniff header")
	}
	if resp.Header.Get("Cache-Control") != "no-store" {
		t.Errorf("missing no-store header")
	}
	if !strings.Contains(resp.Header.Get("Content-Disposition"), "attachment") {
		t.Errorf("Content-Disposition = %q", resp.Header.Get("Content-Disposition"))
	}
	if resp.Header.Get("X-Sha256") != sha256HexBytes(testPDFBytes) {
		t.Errorf("X-Sha256 mismatch: %q", resp.Header.Get("X-Sha256"))
	}

	// 7. Another client cannot download c1's handle -> 404.
	req, _ = http.NewRequest(http.MethodGet, srv.URL+"/files/file_uploaded01", nil)
	req.Header.Set("Authorization", "Bearer "+otherTok)
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusNotFound {
		t.Fatalf("other client download status = %d, want 404", resp.StatusCode)
	}

	// 8. Activity log recorded upload and download without leaking filenames or tokens.
	entries := app.activity.list()
	seenUpload, seenDownload := false, false
	for _, e := range entries {
		if e.Tool == "files" && e.Detail == "upload" && e.Result == outcomeSent {
			seenUpload = true
		}
		if e.Tool == "files" && e.Detail == "download" && e.Result == outcomeSent {
			seenDownload = true
		}
		raw, _ := json.Marshal(e)
		if strings.Contains(string(raw), "openchat-cover") || strings.Contains(string(raw), "file_uploaded01") {
			t.Fatalf("activity log leaked file metadata: %s", raw)
		}
	}
	if !seenUpload || !seenDownload {
		t.Fatalf("expected upload and download activity entries, got %+v", entries)
	}
	// M3: read-only file operations (list/get/download) must be classified as quiet (reads group).
	for _, detail := range []string{"list", "get", "download"} {
		e := activityEntry{Kind: activityCall, Tool: "files", Detail: detail, Result: outcomeSent}
		if !e.quiet() {
			t.Errorf("files %s should be quiet (reads group), not inputs group", detail)
		}
	}
	for _, detail := range []string{"copy", "write", "upload"} {
		e := activityEntry{Kind: activityCall, Tool: "files", Detail: detail, Result: outcomeSent}
		if e.quiet() {
			t.Errorf("files %s should be non-quiet (inputs group)", detail)
		}
	}
}

func seedToken(app *App, clientID, clientName string) string {
	tok := "tok_" + clientID
	app.mu.Lock()
	defer app.mu.Unlock()
	app.state.Clients[clientID] = OAuthClient{ClientID: clientID, ClientName: clientName}
	app.state.Tokens[tokenHash(tok)] = TokenRecord{ClientID: clientID}
	return tok
}
