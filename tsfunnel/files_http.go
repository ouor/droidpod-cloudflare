package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"mime"
	"mime/multipart"
	"net/http"
	"net/url"
	"strings"
)

const (
	// maxMultipartFileBody adds 64 KiB of envelope headroom for multipart/form-data
	// headers while the decoded file bytes remain strictly capped at maxHTTPFileBytes.
	maxMultipartFileBody = maxHTTPFileBytes + (64 << 10)
)

// localFileURL derives the sibling LocalLink path (e.g. /rpc/file-upload) from
// a.localRPCURL (e.g. http://127.0.0.1:18787/rpc).
func (a *App) localFileURL(path string) string {
	u, err := url.Parse(a.localRPCURL)
	if err != nil {
		return "http://127.0.0.1:18787" + path
	}
	u.Path = path
	u.RawQuery = ""
	u.Fragment = ""
	return u.String()
}

// authenticateFileRequest enforces OAuth Bearer auth and
// pause state for /files and /files/{id}. Returns ok=false after writing the
// refusal response.
func (a *App) authenticateFileRequest(w http.ResponseWriter, r *http.Request) (rpcCaller, bool) {
	caller, ok := a.authenticateBearer(r)
	if !ok {
		setCORS(w)
		w.Header().Set("WWW-Authenticate", fmt.Sprintf(`Bearer resource_metadata="%s/.well-known/oauth-protected-resource"`, a.baseURL(r)))
		writeJSON(w, http.StatusUnauthorized, map[string]any{"error": "unauthorized"})
		return rpcCaller{}, false
	}
	if a.isPaused() {
		writeJSON(w, http.StatusServiceUnavailable, map[string]any{
			"error":   "server_paused",
			"message": pausedMessage,
		})
		return rpcCaller{}, false
	}
	return caller, true
}

func (a *App) recordFileHTTP(caller rpcCaller, detail string, startedMs int64, ok bool, errCode string) {
	res := outcomeSent
	if !ok {
		res = outcomeNotSent
	}
	dur := a.now().UnixMilli() - startedMs
	if dur < 0 {
		dur = 0
	}
	a.activity.add(activityEntry{
		Kind:       activityCall,
		At:         startedMs,
		ClientID:   caller.ClientID,
		ClientName: caller.ClientName,
		Tool:       "files",
		Detail:     detail,
		Result:     res,
		ErrorCode:  errCode,
		DurationMS: dur,
	})
}

// handleFileUpload handles POST /files (raw binary or multipart/form-data) and
// returns a short-lived client-bound file_id (up to 8 MiB) for files copy.
func (a *App) handleFileUpload(w http.ResponseWriter, r *http.Request) {
	epoch := a.take.epoch.Load()
	if epoch&1 != 0 {
		writeJSON(w, http.StatusConflict, map[string]any{"error": "owner_control"})
		return
	}
	if r.Method != http.MethodPost {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"error": "method_not_allowed"})
		return
	}
	caller, ok := a.authenticateFileRequest(w, r)
	if !ok {
		return
	}
	started := a.now().UnixMilli()
	ctx, untrack := a.trackRun(withCaller(r.Context(), caller), caller.ClientID)
	defer untrack()
	if a.callerRevoked(caller) {
		writeJSON(w, http.StatusUnauthorized, map[string]any{"error": "unauthorized"})
		return
	}

	rawFilename := strings.TrimSpace(r.Header.Get("X-Filename"))
	if rawFilename == "" {
		rawFilename = strings.TrimSpace(r.URL.Query().Get("filename"))
	}
	expectedSha := strings.TrimSpace(r.Header.Get("X-Sha256"))
	if expectedSha == "" {
		expectedSha = strings.TrimSpace(r.URL.Query().Get("sha256"))
	}

	data, declaredMIME, partFilename, errCode, status, errMsg := a.readUploadPayload(w, r)
	if errCode != "" {
		a.recordFileHTTP(caller, "upload", started, false, errCode)
		resp := map[string]any{"error": errCode, "error_code": errCode, "message": errMsg}
		if errCode == "file_too_large" {
			resp["max_bytes"] = maxHTTPFileBytes
		}
		writeJSON(w, status, resp)
		return
	}
	// Body receipt does not access the phone. A slow sender must not hold
	// up a claim, and its payload cannot cross a claim and return.
	if !a.take.enter(epoch) {
		writeJSON(w, http.StatusConflict, map[string]any{"error": "owner_control"})
		return
	}
	defer a.take.leave()
	defer interruptWriteOnCancel(ctx, w)()
	if rawFilename == "" {
		rawFilename = partFilename
	}
	if len(data) == 0 {
		a.recordFileHTTP(caller, "upload", started, false, "invalid_args")
		writeJSON(w, http.StatusBadRequest, map[string]any{
			"error":      "invalid_args",
			"error_code": "invalid_args",
			"message":    "Uploaded file must not be empty.",
		})
		return
	}
	if len(data) > maxHTTPFileBytes {
		a.recordFileHTTP(caller, "upload", started, false, "file_too_large")
		writeJSON(w, http.StatusRequestEntityTooLarge, map[string]any{
			"error":      "file_too_large",
			"error_code": "file_too_large",
			"max_bytes":  maxHTTPFileBytes,
			"message":    fmt.Sprintf("Uploaded file exceeds the %d byte limit.", maxHTTPFileBytes),
		})
		return
	}

	normMIME := normalizeFileMIME(declaredMIME)
	if normMIME == "" || normMIME == "application/octet-stream" {
		normMIME = detectAllowedMIME(declaredMIME, rawFilename, data)
	}
	if normMIME == "" || !isAllowedFileMIME(normMIME) || !matchesMIMEContent(normMIME, data) {
		a.recordFileHTTP(caller, "upload", started, false, "invalid_file_type")
		writeJSON(w, http.StatusUnsupportedMediaType, map[string]any{
			"error":      "invalid_file_type",
			"error_code": "invalid_file_type",
			"message":    "Unsupported or mismatched file type. Allowed: image/jpeg, image/png, image/webp, application/pdf, text/plain, text/csv.",
		})
		return
	}

	if expectedSha != "" {
		if !isValidSHA256Hex(expectedSha) {
			a.recordFileHTTP(caller, "upload", started, false, "invalid_args")
			writeJSON(w, http.StatusBadRequest, map[string]any{
				"error":      "invalid_args",
				"error_code": "invalid_args",
				"message":    "sha256 must be a 64-character lowercase hex string.",
			})
			return
		}
		if sha256HexBytes(data) != expectedSha {
			a.recordFileHTTP(caller, "upload", started, false, "checksum_mismatch")
			writeJSON(w, http.StatusBadRequest, map[string]any{
				"error":      "checksum_mismatch",
				"error_code": "checksum_mismatch",
				"message":    "Uploaded file SHA-256 does not match X-Sha256.",
			})
			return
		}
	}

	if a.callerRevoked(caller) || ctx.Err() != nil {
		writeJSON(w, http.StatusUnauthorized, map[string]any{"error": "unauthorized"})
		return
	}

	safeName := sanitizeFilename(rawFilename, normMIME, "")
	metaBytes, _ := json.Marshal(map[string]any{
		"caller_id": caller.ClientID,
		"filename":  safeName,
		"mime_type": normMIME,
		"sha256":    expectedSha,
	})
	frame, err := encodeFileFrame(metaBytes, data)
	if err != nil {
		a.recordFileHTTP(caller, "upload", started, false, "internal_error")
		writeJSON(w, http.StatusInternalServerError, map[string]any{"error": "internal_error"})
		return
	}

	linkStatus, body, lerr := a.link.call(ctx, a.httpClient, a.localFileURL(linkFileUploadPath), http.MethodPost, frame)
	if lerr != nil {
		pe := linkPhoneError(lerr)
		a.recordFileHTTP(caller, "upload", started, false, pe.Code)
		writeJSON(w, http.StatusBadGateway, map[string]any{
			"error":      pe.Code,
			"error_code": pe.Code,
			"message":    pe.Msg,
		})
		return
	}

	var parsed map[string]any
	if err := json.Unmarshal(body, &parsed); err != nil {
		a.recordFileHTTP(caller, "upload", started, false, "bridge_bad_response")
		writeJSON(w, http.StatusBadGateway, map[string]any{"error": "bridge_bad_response"})
		return
	}
	if linkStatus != http.StatusCreated && linkStatus != http.StatusOK {
		code, _ := parsed["error_code"].(string)
		if code == "" {
			code = "bridge_error"
		}
		a.recordFileHTTP(caller, "upload", started, false, code)
		writeJSON(w, linkStatus, parsed)
		return
	}
	delete(parsed, "ok")
	a.recordFileHTTP(caller, "upload", started, true, "")
	log.Printf("[Files] upload ok (client=%s, bytes=%d)", caller.ClientID, len(data))
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, http.StatusCreated, parsed)
}

func (a *App) readUploadPayload(w http.ResponseWriter, r *http.Request) (data []byte, declaredMIME, filename, errCode string, status int, errMsg string) {
	ct := r.Header.Get("Content-Type")
	mediaType, params, _ := mime.ParseMediaType(ct)
	if strings.HasPrefix(mediaType, "multipart/") {
		boundary := params["boundary"]
		if boundary == "" {
			return nil, "", "", "invalid_args", http.StatusBadRequest, "multipart upload missing boundary."
		}
		raw, err := readBody(w, r, maxMultipartFileBody, a.bodyTimeout)
		if err != nil {
			if errors.Is(err, errBodyTooLarge) {
				return nil, "", "", "file_too_large", http.StatusRequestEntityTooLarge, fmt.Sprintf("Uploaded file exceeds the %d byte limit.", maxHTTPFileBytes)
			}
			return nil, "", "", "bad_request", bodyErrorStatus(err), err.Error()
		}
		mr := multipart.NewReader(bytes.NewReader(raw), boundary)
		var found bool
		var outData []byte
		var outMIME, outName string
		for {
			part, err := mr.NextPart()
			if errors.Is(err, io.EOF) {
				break
			}
			if err != nil {
				return nil, "", "", "invalid_args", http.StatusBadRequest, "Malformed multipart body."
			}
			if part.FormName() != "file" {
				_ = part.Close()
				continue
			}
			if found {
				_ = part.Close()
				return nil, "", "", "invalid_args", http.StatusBadRequest, "Multipart upload must include only one \"file\" field."
			}
			partData, rerr := io.ReadAll(io.LimitReader(part, maxHTTPFileBytes+1))
			_ = part.Close()
			if rerr != nil {
				return nil, "", "", "bad_request", http.StatusBadRequest, "Could not read multipart file."
			}
			if len(partData) > maxHTTPFileBytes {
				return nil, "", "", "file_too_large", http.StatusRequestEntityTooLarge, fmt.Sprintf("Uploaded file exceeds the %d byte limit.", maxHTTPFileBytes)
			}
			found = true
			outData = partData
			outMIME = part.Header.Get("Content-Type")
			outName = part.FileName()
		}
		if !found {
			return nil, "", "", "invalid_args", http.StatusBadRequest, "Multipart upload must include a \"file\" field."
		}
		return outData, outMIME, outName, "", 0, ""
	}

	raw, err := readBody(w, r, maxHTTPFileBytes, a.bodyTimeout)
	if err != nil {
		if errors.Is(err, errBodyTooLarge) {
			return nil, "", "", "file_too_large", http.StatusRequestEntityTooLarge, fmt.Sprintf("Uploaded file exceeds the %d byte limit.", maxHTTPFileBytes)
		}
		return nil, "", "", "bad_request", bodyErrorStatus(err), err.Error()
	}
	return raw, ct, "", "", 0, ""
}

// handleFileDownload handles GET /files/{id} and streams back the exact bytes
// of an owner-confirmed inbox file or a handle belonging to this client.
func (a *App) handleFileDownload(w http.ResponseWriter, r *http.Request) {
	epoch := a.take.epoch.Load()
	if epoch&1 != 0 {
		writeJSON(w, http.StatusConflict, map[string]any{"error": "owner_control"})
		return
	}
	if r.Method != http.MethodGet {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"error": "method_not_allowed"})
		return
	}
	caller, ok := a.authenticateFileRequest(w, r)
	if !ok {
		return
	}
	started := a.now().UnixMilli()
	ctx, untrack := a.trackRun(withCaller(r.Context(), caller), caller.ClientID)
	defer untrack()
	if a.callerRevoked(caller) {
		writeJSON(w, http.StatusUnauthorized, map[string]any{"error": "unauthorized"})
		return
	}

	if !a.take.enter(epoch) {
		writeJSON(w, http.StatusConflict, map[string]any{"error": "owner_control"})
		return
	}
	defer a.take.leave()
	defer interruptWriteOnCancel(ctx, w)()
	fileID := strings.TrimPrefix(r.URL.Path, "/files/")
	if !isValidFileID(fileID) {
		a.recordFileHTTP(caller, "download", started, false, "invalid_args")
		writeJSON(w, http.StatusBadRequest, map[string]any{
			"error":      "invalid_args",
			"error_code": "invalid_args",
			"message":    "Invalid file_id.",
		})
		return
	}

	reqBody, _ := json.Marshal(map[string]any{
		"caller_id": caller.ClientID,
		"file_id":   fileID,
	})
	linkStatus, body, lerr := a.link.call(ctx, a.httpClient, a.localFileURL("/rpc/file-download"), http.MethodPost, reqBody)
	if lerr != nil {
		pe := linkPhoneError(lerr)
		a.recordFileHTTP(caller, "download", started, false, pe.Code)
		writeJSON(w, http.StatusBadGateway, map[string]any{
			"error":      pe.Code,
			"error_code": pe.Code,
			"message":    pe.Msg,
		})
		return
	}
	if linkStatus != http.StatusOK {
		var parsed map[string]any
		if json.Unmarshal(body, &parsed) != nil {
			parsed = map[string]any{"error": "bridge_error", "error_code": "bridge_error"}
		}
		code, _ := parsed["error_code"].(string)
		if code == "" {
			code = "bridge_error"
		}
		a.recordFileHTTP(caller, "download", started, false, code)
		writeJSON(w, linkStatus, parsed)
		return
	}

	metaJSON, data, err := decodeFileFrame(body)
	if err != nil {
		a.recordFileHTTP(caller, "download", started, false, "bridge_bad_response")
		writeJSON(w, http.StatusBadGateway, map[string]any{"error": "bridge_bad_response"})
		return
	}
	var meta struct {
		Filename string `json:"filename"`
		MimeType string `json:"mime_type"`
		Sha256   string `json:"sha256"`
	}
	if err := json.Unmarshal(metaJSON, &meta); err != nil {
		a.recordFileHTTP(caller, "download", started, false, "bridge_bad_response")
		writeJSON(w, http.StatusBadGateway, map[string]any{"error": "bridge_bad_response"})
		return
	}
	if a.callerRevoked(caller) || ctx.Err() != nil {
		writeJSON(w, http.StatusUnauthorized, map[string]any{"error": "unauthorized"})
		return
	}

	mimeType := normalizeFileMIME(meta.MimeType)
	if !isAllowedFileMIME(mimeType) {
		mimeType = "application/octet-stream"
	}
	safeName := sanitizeFilename(meta.Filename, mimeType, "file")
	a.recordFileHTTP(caller, "download", started, true, "")
	log.Printf("[Files] download ok (client=%s, bytes=%d)", caller.ClientID, len(data))

	setCORS(w)
	w.Header().Set("Content-Type", mimeType)
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Content-Disposition", mime.FormatMediaType("attachment", map[string]string{"filename": safeName}))
	if meta.Sha256 != "" {
		w.Header().Set("X-Sha256", meta.Sha256)
	}
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write(data)
}
