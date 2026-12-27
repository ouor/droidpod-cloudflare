package main

import (
	"fmt"
	"runtime"
	"strings"
	"testing"
	"time"
)

func tupleScript(uses int) string {
	var src strings.Builder
	src.WriteString("type R<N extends any[]>=N['length'] extends 990?N:R<[...N,1]>;")
	for i := range uses {
		fmt.Fprintf(&src, "type T%d=R<[%d]>;\n", i, i)
	}
	return src.String() + "return 0"
}

func mappedKeys(keys int) string {
	var src strings.Builder
	src.WriteString("type K=never")
	for i := range keys {
		fmt.Fprintf(&src, "|'key%d'", i)
	}
	return src.String() + ";"
}

// Index both dimensions to force the cross product. Remapping to one
// property instead grows a succession of unions sharing the same types.
const (
	mappedPairs = "type M={[P in K]:{[Q in K]:[P,Q]}};type All=M[K][K];return 0"
	mappedUnion = "type M={[P in K as 'x']:P};type All=M['x'];return 0"
)

func measureCompile(t *testing.T, code string, run func()) (time.Duration, uint64) {
	t.Helper()
	var before, after runtime.MemStats
	runtime.ReadMemStats(&before)
	start := time.Now()
	run()
	elapsed := time.Since(start)
	runtime.ReadMemStats(&after)
	allocated := after.TotalAlloc - before.TotalAlloc
	t.Logf("%d bytes of source: %s, %d bytes allocated", len(code), elapsed, allocated)
	return elapsed, allocated
}

func TestTSCompileLimits(t *testing.T) {
	c := newTSChecker()
	if _, fail := c.check(t.Context(), tsRequest{Target: "phone", Code: "return 0"}); fail != nil {
		t.Fatal(fail)
	}
	const (
		logical = "Logical expression"
		parse   = "parsing is too complex"
		types   = "type expansion"
	)
	for i, tc := range []struct {
		name, code, want string
		ms               int
		mib              uint64
	}{
		{"or", "return " + strings.Repeat("0||", 60) + "0", logical, 50, 8},
		{"and", "return " + strings.Repeat("1&&", 60) + "1", logical, 50, 8},
		{"enum", "const enum E{A=0};return " + strings.Repeat("E.A||", 40) + "E.A", logical, 50, 8},
		{"nested", "return " + strings.Repeat("a<(b=", 18) + "0" + strings.Repeat(")", 18), parse, 100, 8},
		{"less", "return " + strings.Repeat("a<", 15000) + "a", parse, 100, 8},
		{"params", "return " + strings.Repeat("(x=", 10600) + "0", parse, 100, 8},
		{"tuple2", tupleScript(2), types, 250, 24},
		{"tuple10", tupleScript(10), types, 250, 24},
		{"mapped", mappedKeys(1550) + mappedPairs, types, 250, 24},
		{"remapped", mappedKeys(1550) + mappedUnion, types, 250, 24},
		{"shift", "return 1n << 1000000n", "BigInt constant", 50, 8},
	} {
		t.Run(tc.name, func(t *testing.T) {
			entries := c.results.Len()
			var s checkedScript
			var fail map[string]any
			elapsed, allocated := measureCompile(t, tc.code, func() {
				s, fail = c.check(t.Context(), tsRequest{Target: "phone", Code: tc.code})
			})
			if s.program != nil || fail["error_code"] != "type_error" || fail["executed"] != false ||
				!strings.Contains(fmt.Sprint(fail["error"]), tc.want) {
				t.Fatalf("expected %q, got %v", tc.want, fail)
			}
			if elapsed >= time.Duration(tc.ms)*time.Millisecond || allocated >= tc.mib<<20 {
				t.Errorf("exceeded %d ms or %d MiB", tc.ms, tc.mib)
			}
			if len(c.gate) != 0 || c.bases.Len() != 1 || c.results.Len() != entries {
				t.Fatal("held gate, lost template or cached failed check")
			}
			// A cache hit skips the gate, so compile a fresh script each time.
			if _, fail := c.check(t.Context(), tsRequest{Target: "phone", Code: fmt.Sprintf("return %d", i+1)}); fail != nil {
				t.Fatal(fail)
			}
		})
	}
}

func TestTSModerateTypeExpansion(t *testing.T) {
	c := newTSChecker()
	for _, code := range []string{
		mappedKeys(20) + mappedPairs,
		mappedKeys(20) + mappedUnion,
		strings.Replace(tupleScript(2), "990", "20", 1),
	} {
		if _, fail := c.check(t.Context(), tsRequest{Target: "phone", Code: code}); fail != nil {
			t.Fatal(fail)
		}
	}
}

func TestScriptFoldLimits(t *testing.T) {
	if _, err := compileScript(strings.Repeat("0||", 12) + "0"); err != nil {
		t.Fatalf("rejected a chain at the limit: %v", err)
	}
	mixed := "0"
	for range 8 {
		mixed = "((" + mixed + "+0+0)||0)"
	}
	for _, code := range []string{
		mixed,
		strings.Repeat("0||", 13) + "0",
		strings.Repeat("0||", 60) + "0",
		strings.Repeat("1&&", 60) + "1",
		strings.Repeat("null??", 60) + "0",
		"function f(){var x=" + strings.Repeat("0||", 60) + "0}",
		"const f = (x = " + strings.Repeat("0||", 60) + "0) => x",
		strings.Repeat("!(", 20) + "0" + strings.Repeat("||0)", 20),
	} {
		var err error
		elapsed, _ := measureCompile(t, code, func() { _, err = compileScript(code) })
		if err != errLogicalFold || elapsed >= 50*time.Millisecond {
			t.Fatalf("logical expression took %s, err=%v", elapsed, err)
		}
	}
	for _, code := range []string{"1n << 1000000n", "(1n << 400000n)" + strings.Repeat("||0", 8)} {
		if _, err := compileScript(code); err != errBigIntFold {
			t.Fatalf("%s: expected BigInt limit, got %v", code, err)
		}
	}
	// The large count is harmless to the compiler when the base is dynamic.
	if _, err := compileScript("function shift(n) { return n << 1000000n }"); err != nil {
		t.Fatal(err)
	}
}

func TestTSDynamicBigInt(t *testing.T) {
	app, _ := newScriptApp(t, nil)
	if out := runTS(t, app, tsRequest{Target: "phone", Code: "return 0"}); out["ok"] != true {
		t.Fatal(out)
	}
	for _, tc := range []struct{ code, want string }{
		{"const i=4; return (1n << BigInt(i)).toString()", "16"},
		{"const n=3n; return (2n ** n).toString()", "8"},
		{"const n=2n; return (n ** 3n).toString()", "8"},
	} {
		var out map[string]any
		measureCompile(t, tc.code, func() {
			out = runTS(t, app, tsRequest{Target: "phone", Code: tc.code})
		})
		if out["ok"] != true || out["result"] != tc.want {
			t.Errorf("%s: %v", tc.code, out)
		}
	}
}
