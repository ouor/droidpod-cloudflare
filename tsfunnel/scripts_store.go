package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"os"
	"regexp"
	"sort"
	"strings"
	"sync"
	"time"
	"unicode/utf8"
)

// Saved scripts live in <stateDir>/scripts.json, next to the OAuth state and
// inside the app's private storage, which is never backed up. The file holds
// script code only: no token, secret or argument a script was run with.
const (
	maxSavedScripts       = 100
	maxScriptCodeBytes    = 32 << 10
	maxScriptDescRunes    = 500
	scriptsFileName       = "scripts.json"
	scriptStoreVersion    = 1
	maxScriptCreatorRunes = 64
)

var scriptNamePattern = regexp.MustCompile(`^[a-z0-9][a-z0-9_-]{0,63}$`)

type scriptDefinition struct {
	APIVersion string     `json:"api_version,omitempty"`
	Target     string     `json:"target,omitempty"`
	Contract   tsContract `json:"args_schema,omitempty"`
}

// Phone-side changes must also detect a target or argument contract change.
func (d scriptDefinition) versionHash(code string) string {
	if d.APIVersion == "" {
		return codeHash(code)
	}
	raw, _ := json.Marshal(d)
	return codeHash(string(raw) + "\x00" + code)
}
func (s *SavedScript) version() string { return s.versionHash(s.Code) }
func codeHash(code string) string {
	sum := sha256.Sum256([]byte(code))
	return hex.EncodeToString(sum[:])
}

// SavedScript is one reusable script.
type SavedScript struct {
	scriptDefinition
	Name        string `json:"name"`
	Description string `json:"description"`
	Code        string `json:"code"`
	CreatedBy   string `json:"created_by"`
	CreatedAt   int64  `json:"created_at"`
	UpdatedAt   int64  `json:"updated_at"`
	LastRunAt   int64  `json:"last_run_at,omitempty"`
	RunCount    int64  `json:"run_count"`
}

// scriptSummary is a saved script without its code, for lists.
type scriptSummary struct {
	APIVersion  string `json:"api_version,omitempty"`
	Target      string `json:"target,omitempty"`
	Name        string `json:"name"`
	Description string `json:"description"`
	CreatedBy   string `json:"created_by"`
	CreatedAt   int64  `json:"created_at"`
	UpdatedAt   int64  `json:"updated_at"`
	LastRunAt   int64  `json:"last_run_at,omitempty"`
	RunCount    int64  `json:"run_count"`
	// CodeHash names the version: an owner who deletes
	// a script from a list sends it back, and the change applies only to
	// that version (errScriptChanged otherwise).
	CodeHash string `json:"code_hash"`
}

func (s *SavedScript) summary() scriptSummary {
	return scriptSummary{
		Name: s.Name, Description: s.Description, CreatedBy: s.CreatedBy,
		CreatedAt: s.CreatedAt, UpdatedAt: s.UpdatedAt, LastRunAt: s.LastRunAt,
		RunCount: s.RunCount,
		CodeHash: s.version(), APIVersion: s.APIVersion, Target: s.Target,
	}
}

type scriptFile struct {
	Version int            `json:"version"`
	Scripts []*SavedScript `json:"scripts"`
}

// scriptStore keeps the saved scripts in memory and writes every change
// through to disk.
type scriptStore struct {
	mu       sync.Mutex
	path     string
	now      func() time.Time
	scripts  map[string]*SavedScript
	readOnly bool
}

var (
	errScriptNotFound  = errors.New("no saved script has that name")
	errScriptStoreFull = fmt.Errorf("at most %d scripts can be saved; delete one first", maxSavedScripts)
	errScriptReadOnly  = errors.New("the script file is unreadable and was left untouched")
	// errScriptChanged refuses a change bound to a version of a script that
	// is no longer the one saved.
	errScriptChanged = errors.New("the saved script changed after it was shown; review it again")
)

func newScriptStore(path string, now func() time.Time) *scriptStore {
	st := &scriptStore{path: path, now: now, scripts: map[string]*SavedScript{}}
	st.load()
	return st
}

// load reads the file. One that is there but cannot be used is moved aside,
// like the state file, so nothing in it is lost and the store starts empty.
func (st *scriptStore) load() {
	st.mu.Lock()
	defer st.mu.Unlock()
	raw, err := os.ReadFile(st.path)
	if errors.Is(err, os.ErrNotExist) {
		return
	}
	if err == nil {
		if len(bytes.TrimSpace(raw)) == 0 {
			return
		}
		var f scriptFile
		if err = json.Unmarshal(raw, &f); err == nil {
			loaded, vErr := validScriptFile(f)
			if vErr == nil {
				st.scripts = loaded
				return
			}
			err = vErr
		}
	}
	aside := fmt.Sprintf("%s.unreadable-%d", st.path, st.now().UnixMilli())
	if mvErr := os.Rename(st.path, aside); mvErr != nil {
		st.readOnly = true
		log.Printf("[Scripts] The script file cannot be read or moved aside; saved scripts are not loaded and nothing will be saved")
		return
	}
	log.Printf("[Scripts] The script file could not be read and was kept aside; saved scripts start empty")
}

// validScriptFile checks a loaded file against the limits a save enforces:
// a file that breaks them was not written by this store, and is treated as
// damaged rather than partly trusted.
func validScriptFile(f scriptFile) (map[string]*SavedScript, error) {
	if len(f.Scripts) > maxSavedScripts {
		return nil, errScriptStoreFull
	}
	out := make(map[string]*SavedScript, len(f.Scripts))
	for _, s := range f.Scripts {
		if s == nil {
			return nil, errors.New("empty script entry")
		}
		if err := validateScriptName(s.Name); err != nil {
			return nil, err
		}
		if err := validateScriptCode(s.Code); err != nil {
			return nil, err
		}
		if _, dup := out[s.Name]; dup {
			return nil, errors.New("duplicate script name")
		}
		s.Description = clipRunes(s.Description, maxScriptDescRunes)
		s.CreatedBy = clipRunes(s.CreatedBy, maxScriptCreatorRunes)
		if s.APIVersion != "" && s.Contract == nil {
			s.Contract = tsContract{}
		}
		out[s.Name] = s
	}
	return out, nil
}

// saveLocked writes the store; the caller holds st.mu.
func (st *scriptStore) saveLocked() error {
	if st.readOnly {
		return errScriptReadOnly
	}
	f := scriptFile{Version: scriptStoreVersion, Scripts: st.sortedLocked()}
	b, err := json.MarshalIndent(f, "", "  ")
	if err != nil {
		return err
	}
	return writeFileAtomic(st.path, b)
}

func (st *scriptStore) sortedLocked() []*SavedScript {
	out := make([]*SavedScript, 0, len(st.scripts))
	for _, s := range st.scripts {
		out = append(out, s)
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Name < out[j].Name })
	return out
}

func validateScriptName(name string) error {
	if !scriptNamePattern.MatchString(name) {
		return errors.New("name must match ^[a-z0-9][a-z0-9_-]{0,63}$")
	}
	return nil
}

func validateScriptCode(code string) error {
	if strings.TrimSpace(code) == "" {
		return errors.New("code is required")
	}
	if len(code) > maxScriptCodeBytes {
		return fmt.Errorf("code is larger than %d bytes", maxScriptCodeBytes)
	}
	if !utf8.ValidString(code) {
		return errors.New("code is not valid UTF-8")
	}
	return nil
}

// scriptDescription returns the description to store: the given one, or the
// first // comment line of the code, cut to maxScriptDescRunes.
func scriptDescription(desc, code string) string {
	desc = strings.TrimSpace(desc)
	if desc == "" {
		for _, line := range strings.Split(code, "\n") {
			line = strings.TrimSpace(line)
			if line == "" {
				continue
			}
			if strings.HasPrefix(line, "//") {
				desc = strings.TrimSpace(strings.TrimPrefix(line, "//"))
			}
			break
		}
	}
	if r := []rune(desc); len(r) > maxScriptDescRunes {
		desc = string(r[:maxScriptDescRunes])
	}
	return desc
}

func clipRunes(s string, n int) string {
	if r := []rune(s); len(r) > n {
		return string(r[:n])
	}
	return s
}

func copyScript(s *SavedScript) *SavedScript {
	if s == nil {
		return nil
	}
	cp := *s
	return &cp
}

func (st *scriptStore) list() []scriptSummary {
	st.mu.Lock()
	defer st.mu.Unlock()
	out := make([]scriptSummary, 0, len(st.scripts))
	for _, s := range st.sortedLocked() {
		out = append(out, s.summary())
	}
	return out
}

func (st *scriptStore) count() int {
	st.mu.Lock()
	defer st.mu.Unlock()
	return len(st.scripts)
}

func (st *scriptStore) get(name string) (*SavedScript, bool) {
	st.mu.Lock()
	defer st.mu.Unlock()
	s, ok := st.scripts[name]
	return copyScript(s), ok
}

// put creates or replaces a script. A replaced script keeps its creation
// time and run history.
func (st *scriptStore) put(name, desc, code, createdBy string) (*SavedScript, error) {
	return st.saveIfHash(name, desc, code, createdBy, false, "")
}

// saveIfHash is put that, when check is set, applies only if what is saved
// under name is still what the owner saw: no script when prevHash is "", or
// the version whose code hashes to prevHash.
func (st *scriptStore) saveIfHash(name, desc, code, createdBy string, check bool, prevHash string, definition ...scriptDefinition) (*SavedScript, error) {
	if err := validateScriptName(name); err != nil {
		return nil, err
	}
	if err := validateScriptCode(code); err != nil {
		return nil, err
	}
	st.mu.Lock()
	defer st.mu.Unlock()
	now := st.now().UnixMilli()
	prev, exists := st.scripts[name]
	if check {
		cur := ""
		if exists {
			cur = prev.version()
		}
		if cur != prevHash {
			return nil, errScriptChanged
		}
	}
	if !exists && len(st.scripts) >= maxSavedScripts {
		return nil, errScriptStoreFull
	}
	s := &SavedScript{
		Name:        name,
		Description: scriptDescription(desc, code),
		Code:        code,
		CreatedBy:   clipRunes(strings.TrimSpace(createdBy), maxScriptCreatorRunes),
		CreatedAt:   now,
		UpdatedAt:   now,
	}
	if len(definition) > 0 {
		s.scriptDefinition = definition[0]
	}
	if exists {
		s.CreatedAt = prev.CreatedAt
		s.LastRunAt = prev.LastRunAt
		s.RunCount = prev.RunCount
	}
	st.scripts[name] = s
	if err := st.saveLocked(); err != nil {
		if exists {
			st.scripts[name] = prev
		} else {
			delete(st.scripts, name)
		}
		return nil, err
	}
	return copyScript(s), nil
}

func (st *scriptStore) remove(name string) error {
	return st.deleteIfHash(name, "")
}

// deleteIfHash deletes name if its code still hashes to expectedHash ("" to
// skip the check). The check and the delete happen under one lock.
func (st *scriptStore) deleteIfHash(name, expectedHash string) error {
	st.mu.Lock()
	defer st.mu.Unlock()
	prev, ok := st.scripts[name]
	if !ok {
		return errScriptNotFound
	}
	if expectedHash != "" && prev.version() != expectedHash {
		return errScriptChanged
	}
	delete(st.scripts, name)
	if err := st.saveLocked(); err != nil {
		st.scripts[name] = prev
		return err
	}
	return nil
}

// recordRun notes a run. Losing it to a failed write costs only statistics.
func (st *scriptStore) recordRun(name string) {
	st.mu.Lock()
	defer st.mu.Unlock()
	s, ok := st.scripts[name]
	if !ok {
		return
	}
	next := *s
	next.LastRunAt = st.now().UnixMilli()
	next.RunCount++
	st.scripts[name] = &next
	_ = st.saveLocked()
}

// clearAll is not used by Revoke All: scripts are the owner's code, not
// access. It exists for tests.
func (st *scriptStore) clearAll() {
	st.mu.Lock()
	defer st.mu.Unlock()
	st.scripts = map[string]*SavedScript{}
	_ = st.saveLocked()
}
