//go:build unix

package main

import (
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"github.com/dop251/goja"
)

// watchFIFO counts every attempt to open path for reading: a writer can
// open a FIFO without blocking only while a reader has it open. Each reader
// is handed an empty source map so it does not hang.
func watchFIFO(t *testing.T, path string) *atomic.Int32 {
	t.Helper()
	var opens atomic.Int32
	stop := make(chan struct{})
	done := make(chan struct{})
	go func() {
		defer close(done)
		for {
			select {
			case <-stop:
				return
			default:
			}
			if f, err := os.OpenFile(path, os.O_WRONLY|syscall.O_NONBLOCK, 0); err == nil {
				opens.Add(1)
				f.WriteString(`{"version":3,"sources":["SECRET-FROM-DISK.js"],"names":[],"mappings":"AAAA"}`)
				f.Close()
			}
			time.Sleep(2 * time.Millisecond)
		}
	}()
	t.Cleanup(func() { close(stop); <-done })
	return &opens
}

// "//# sourceMappingURL=<path>" must not make the parser read a file from the
// phone, in the script itself or in code it evaluates (eval, Function).
func TestScriptSourceMapsAreDisabled(t *testing.T) {
	fifo := filepath.Join(t.TempDir(), "probe.map")
	if err := syscall.Mkfifo(fifo, 0600); err != nil {
		t.Skipf("mkfifo: %v", err)
	}
	// goja resolves the path against the script's name, which turns an
	// absolute path into one relative to the working directory; tsfunnel
	// runs from /, so the test does too.
	t.Chdir("/")
	opens := watchFIFO(t, fifo)
	tail := `\n//# sourceMappingURL=` + fifo
	vectors := map[string]string{
		"eval":     `eval("1` + tail + `");`,
		"Function": `new Function("return 1` + tail + `")();`,
	}

	// Control: a goja runtime with source maps on does open the file.
	for name, v := range vectors {
		before := opens.Load()
		vm := goja.New()
		done := make(chan struct{})
		go func() { vm.RunString(v); close(done) }()
		select {
		case <-done:
		case <-time.After(3 * time.Second):
			t.Fatalf("control %s hung", name)
		}
		if opens.Load() == before {
			t.Logf("control: %s did not read the map", name)
		}
	}
	if opens.Load() == 0 {
		t.Skip("goja read no source map even with maps on; the probe proves nothing")
	}

	app, _ := newScriptApp(t, nil)
	before := opens.Load()
	code := strings.Join([]string{vectors["eval"], vectors["Function"], "return 1;", "//# sourceMappingURL=" + fifo}, "\n")
	out := runTestScript(t, app, fullCaller, code, nil)
	if out["error_code"] != "type_error" {
		t.Fatal(out)
	}
	out = runTestScript(t, app, fullCaller, "return 1;\n//# sourceMappingURL="+fifo, nil)
	if out["ok"] != true {
		t.Fatalf("probe script = %v", out)
	}
	time.Sleep(50 * time.Millisecond)
	if n := opens.Load() - before; n != 0 {
		t.Errorf("a script made the parser read a source map file %d times", n)
	}
	out = runTestScript(t, app, fullCaller, "throw new Error('boom');\n//# sourceMappingURL=/etc/hosts", nil)
	if strings.Contains(strings.ToLower(out["error"].(string)), "localhost") {
		t.Errorf("/etc/hosts leaked: %v", out)
	}
}
