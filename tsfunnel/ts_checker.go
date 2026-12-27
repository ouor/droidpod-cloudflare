package main

import (
	"context"
	"crypto/sha256"
	"errors"
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/HyunSeob/libtsgo/ast"
	"github.com/HyunSeob/libtsgo/checker"
	"github.com/HyunSeob/libtsgo/compiler"
	"github.com/HyunSeob/libtsgo/core"
	"github.com/HyunSeob/libtsgo/diagnostics"
	"github.com/HyunSeob/libtsgo/evaluator"
	"github.com/HyunSeob/libtsgo/gojalibs"
	"github.com/HyunSeob/libtsgo/parser"
	"github.com/HyunSeob/libtsgo/scanner"
	"github.com/HyunSeob/libtsgo/tsoptions"
	"github.com/HyunSeob/libtsgo/tspath"
	"github.com/HyunSeob/libtsgo/vfs"
	"github.com/HyunSeob/libtsgo/vfs/iovfs"
	"github.com/dop251/goja"
	"tailscale.com/util/lru"
)

const (
	tsCheckTimeout   = 2 * time.Second
	tsMaxDiagnostics = 8
	tsMaxDepth       = 200
	tsMaxJSBytes     = 512 << 10
	tsMaxCacheBytes  = 2 << 20
	tsScriptPath     = "/script.ts"
	tsAPIPath        = "/api.d.ts"
	tsGlobalsPath    = "/globals.d.ts"
	tsPrefix         = "function __droidpod_run() {\n"
	tsCall           = "\n__droidpod_run();"
	tsSuffix         = "\n}" + tsCall
)

type tsRequest struct {
	Code, Target, APIRev string
	Saving               bool
	Args                 map[string]any
	Contract             tsContract
}

// Only the program is shared. The arguments are the validated JSON snapshot
// for this invocation, never part of the cached result.
type checkedScript struct {
	program          *goja.Program
	target, argsJSON string
}

type tsDiagnostic struct {
	Line    int    `json:"line"`
	Column  int    `json:"column"`
	Message string `json:"message"`
}

type tsSignature struct {
	target, apiRev string
	argsType       [32]byte
}

type tsKey struct {
	tsSignature
	source [32]byte
}

// Goja retains the JS source. Charge its UTF-8 size in addition to limiting
// the number of programs (which also bounds fixed per-program overhead).
type tsCompiled struct {
	program *goja.Program
	jsBytes int
}

// Each checker serializes the compiler and its lazy binding caches. Waiting
// callers share the compilation deadline. Execution never holds this gate.
type tsChecker struct {
	gate         chan struct{}
	declarations map[string]*ast.SourceFile
	bases        lru.Cache[tsSignature, *compiler.Program]

	resultsMu sync.Mutex
	results   lru.Cache[tsKey, tsCompiled]
}

func newTSChecker() *tsChecker {
	c := &tsChecker{gate: make(chan struct{}, 1), declarations: make(map[string]*ast.SourceFile)}
	c.bases.MaxEntries = 6
	c.results.MaxEntries = 32
	return c
}

// Recheck access and reserve the requested targets after typechecking, even on a cache hit.
type tsPreflight func(context.Context, tsRequest, func(checkedScript) map[string]any) map[string]any

func (c *tsChecker) preflight(ctx context.Context, req tsRequest, admitAndRun func(checkedScript) map[string]any) map[string]any {
	script, failure := c.check(ctx, req)
	if failure != nil {
		return failure
	}
	if ctx.Err() != nil {
		return tsCanceled(ctx)
	}
	return admitAndRun(script)
}

func tsFailure(code, message string, diagnostics ...tsDiagnostic) map[string]any {
	if len(diagnostics) == 0 {
		diagnostics = []tsDiagnostic{{1, 1, message}}
	}
	return map[string]any{
		"ok": false, "stage": "typecheck", "executed": false, "outcome": outcomeNotSent,
		"calls": 0, "mutating_calls": 0, "error_code": code, "error": message, "diagnostics": diagnostics,
	}
}

func tsCanceled(ctx context.Context) map[string]any {
	cause := context.Cause(ctx)
	switch {
	case revokedContext(ctx):
		return tsFailure("revoked", errAccessRevoked.Error())
	case errors.Is(cause, errScriptPaused):
		return tsFailure("paused", pausedMessage)
	case errors.Is(cause, errOwnerStop):
		return tsFailure("script_interrupted", errOwnerStop.Error())
	case errors.Is(cause, context.DeadlineExceeded), ctx.Err() == context.DeadlineExceeded:
		return tsFailure("script_timeout", "Type checking timed out. Nothing ran.")
	default:
		return tsFailure("request_cancelled", "Type checking was cancelled. Nothing ran.")
	}
}

func (c *tsChecker) cached(key tsKey) *goja.Program {
	c.resultsMu.Lock()
	defer c.resultsMu.Unlock()
	return c.results.Get(key).program
}

// Only the gate holder inserts. Walk at most 32 entries, most recent first,
// so count and byte evictions cannot leave stale accounting behind.
func (c *tsChecker) cache(key tsKey, result tsCompiled) {
	if result.jsBytes > tsMaxCacheBytes {
		return
	}
	c.resultsMu.Lock()
	defer c.resultsMu.Unlock()
	c.results.Set(key, result)
	total, keep := 0, 0
	c.results.ForEach(func(_ tsKey, entry tsCompiled) {
		total += entry.jsBytes
		if total <= tsMaxCacheBytes {
			keep++
		}
	})
	for c.results.Len() > keep {
		c.results.DeleteOldest()
	}
}

func (c *tsChecker) check(parent context.Context, req tsRequest) (script checkedScript, failure map[string]any) {
	ctx, cancel := context.WithTimeout(parent, tsCheckTimeout)
	defer cancel()
	defer func() {
		// Validation (including JSON serialization) can fail before we own
		// the compiler gate. Only compile may reset its protected state.
		if recover() != nil {
			script, failure = checkedScript{}, tsFailure("type_error", "TypeScript preflight failed. Nothing ran.")
		}
		if ctx.Err() != nil {
			script, failure = checkedScript{}, tsCanceled(ctx)
		}
	}()
	if ctx.Err() != nil {
		return checkedScript{}, tsCanceled(ctx)
	}
	if err := validateScriptCode(req.Code); err != nil {
		return checkedScript{}, tsFailure("type_error", err.Error())
	}
	var globals string
	switch req.Target {
	case "phone", "browser", "both":
		if req.Target != "browser" {
			globals += "declare const phone: DroidPod.Phone;\n"
		}
		if req.Target != "phone" {
			globals += "declare const browser: DroidPod.Browser;\n"
		}
	default:
		return checkedScript{}, tsFailure("type_error", "Expected target phone, browser or both.")
	}
	var shape, data string
	var err error
	if req.Saving {
		budget := maxScriptResultBytes / 2
		shape, err = tsJSONType(nil, &tsField{Type: "object", Properties: req.Contract}, false, 0, &budget)
	} else {
		shape, data, err = tsArgs(req.Args, req.Contract)
	}
	if err != nil {
		return checkedScript{}, tsFailure("type_error", err.Error())
	}
	key := tsKey{
		tsSignature: tsSignature{target: req.Target, apiRev: req.APIRev, argsType: sha256.Sum256([]byte(shape))},
		source:      sha256.Sum256([]byte(req.Code)),
	}
	script = checkedScript{c.cached(key), req.Target, data}
	if script.program != nil {
		return script, nil
	}
	select {
	case c.gate <- struct{}{}:
		defer func() { <-c.gate }()
	case <-ctx.Done():
		return checkedScript{}, tsCanceled(ctx)
	}
	// A preceding waiter may have compiled the same script.
	if script.program = c.cached(key); script.program != nil {
		return script, nil
	}
	if ctx.Err() != nil {
		return checkedScript{}, tsCanceled(ctx)
	}
	globals += "declare const args: " + shape + ";\n"
	result, failure := c.compile(ctx, key.tsSignature, globals, req.Code)
	if failure != nil {
		return checkedScript{}, failure
	}
	if ctx.Err() != nil {
		return checkedScript{}, tsCanceled(ctx)
	}
	c.cache(key, result)
	script.program = result.program
	return script, nil
}

// Only the three virtual roots and bundled declarations exist. No OS file
// system, Node package lookup, content mapper or external compiler is used.
type tsFiles struct {
	vfs.FS
	roots map[tspath.RootedFilePath]string
}

func (f tsFiles) FileExists(name tspath.RootedFilePath) bool {
	_, ok := f.roots[name]
	return ok || f.FS.FileExists(name)
}

func (f tsFiles) ReadFile(name tspath.RootedFilePath) (string, bool) {
	if text, ok := f.roots[name]; ok {
		return text, true
	}
	return f.FS.ReadFile(name)
}

type tsHost struct {
	compiler.CompilerHost
	declarations map[string]*ast.SourceFile
	scriptCtx    context.Context
	apiKey       string
}

func (h tsHost) GetSourceFile(opts ast.SourceFileParseOptions) *ast.SourceFile {
	name := opts.FileName
	if name == tsScriptPath {
		text, ok := h.FS().ReadFile(name)
		if !ok {
			return nil
		}
		return parser.ParseSourceFileWithLimits(h.scriptCtx, opts, text, core.ScriptKindTS, parser.ParseLimits{MaxSteps: 25_000, MaxDepth: 256})
	}
	if name == tsGlobalsPath {
		return h.CompilerHost.GetSourceFile(opts)
	}
	key := name.AsString()
	if name == tsAPIPath {
		key = h.apiKey
	}
	if sf := h.declarations[key]; sf != nil {
		return sf
	}
	sf := h.CompilerHost.GetSourceFile(opts)
	if sf != nil {
		h.declarations[key] = sf
	}
	return sf
}

func (c *tsChecker) host(ctx context.Context, globals, body string, target string) tsHost {
	key := tsAPIPath + ":" + target
	fs := tsFiles{iovfs.From(gojalibs.Libraries, tspath.CaseSensitive), map[tspath.RootedFilePath]string{
		tsScriptPath: tsPrefix + body + tsSuffix, tsAPIPath: apiDeclarations(target), tsGlobalsPath: globals,
	}}
	return tsHost{compiler.NewCompilerHost(fs, "/", nil, nil, nil), c.declarations, ctx, key}
}

var errTSEmitLimit = errors.New("Emitted JavaScript exceeds 512 KiB.")

func (c *tsChecker) compile(ctx context.Context, sig tsSignature, globals, body string) (compiled tsCompiled, failure map[string]any) {
	// The embedded compiler runs single-threaded. A resource limit unwinds
	// only this request's checker. Never retry a failure as plain JavaScript.
	defer func() {
		if r := recover(); r != nil {
			compiled = tsCompiled{}
			switch {
			case ctx.Err() != nil:
				failure = tsCanceled(ctx)
			case r == parser.ErrParseLimit:
				failure = tsFailure("type_error", "Script nesting is too deep or parsing is too complex.")
			case r == checker.ErrTypeLimit:
				failure = tsFailure("type_error", "TypeScript type expansion is too complex.")
			case r == evaluator.ErrLiteralLimit:
				failure = tsFailure("type_error", "TypeScript literal expansion is too large.")
			case r == errTSEmitLimit:
				failure = tsFailure("type_error", errTSEmitLimit.Error())
			default:
				clear(c.declarations)
				c.bases.Clear()
				failure = tsFailure("type_error", "TypeScript compilation failed. Nothing ran.")
			}
		}
	}()

	// Keep pristine templates only. UpdateProgram replaces the body and
	// allocates a fresh checker, even after a prior request was cancelled.
	base := c.bases.Get(sig)
	if base == nil {
		opts := &core.CompilerOptions{
			Strict: core.TSTrue, NoUncheckedIndexedAccess: core.TSTrue, SkipLibCheck: core.TSTrue,
			Target: core.ScriptTargetES2018, Lib: []string{"lib.es2020.d.ts"},
			ModuleDetection: core.ModuleDetectionKindLegacy, RemoveComments: core.TSTrue,
			SingleThreaded: core.TSTrue,
			CheckerLimits: core.CheckerLimits{
				MaxTypes: 25_000, MaxTypeElements: 250_000,
				MaxLiteralBytes: 64 << 10, MaxTotalLiteralBytes: 4 << 20,
			},
		}
		roots := []tspath.RootedFilePath{tsAPIPath, tsGlobalsPath, tsScriptPath}
		var err error
		base, err = compiler.NewProgram(ctx, compiler.ProgramOptions{
			ProgramHosts: compiler.ProgramHosts{Host: c.host(context.Background(), globals, "", sig.target)},
			ProgramConfig: compiler.ProgramConfig{
				SingleThreaded: core.TSTrue,
				Config:         tsoptions.NewParsedCommandLine(opts, roots, nil, "/", tspath.CaseSensitive),
			},
		})
		if err != nil || ctx.Err() != nil {
			return tsCompiled{}, tsCanceled(ctx)
		}
		if len(base.GetProgramDiagnostics()) != 0 || len(base.GetSyntacticDiagnostics(ctx, nil)) != 0 {
			return tsCompiled{}, tsFailure("type_error", "TypeScript declarations are unavailable.")
		}
		base.BindSourceFiles()
		c.bases.Set(sig, base)
	}
	if ctx.Err() != nil {
		return tsCompiled{}, tsCanceled(ctx)
	}
	p, _, _, err := base.UpdateProgram(ctx, tsScriptPath, c.host(ctx, globals, body, sig.target), nil, nil)
	if err != nil {
		return tsCompiled{}, tsCanceled(ctx)
	}
	sf := p.GetSourceFile(tsScriptPath)
	if ds := p.GetSyntacticDiagnostics(ctx, sf); len(ds) != 0 {
		return tsCompiled{}, tsErrors(sf, ds)
	}
	if d := tsForbidden(sf); d != nil {
		return tsCompiled{}, tsFailure("type_error", d.Message, *d)
	}
	if ctx.Err() != nil {
		return tsCompiled{}, tsCanceled(ctx)
	}
	ds := tsSemanticDiagnostics(ctx, p, sf)
	if ctx.Err() != nil {
		return tsCompiled{}, tsCanceled(ctx)
	}
	if len(ds) != 0 {
		return tsCompiled{}, tsErrors(sf, ds)
	}
	if len(p.GetGlobalDiagnostics(ctx)) != 0 {
		return tsCompiled{}, tsFailure("type_error", "TypeScript globals are unavailable.")
	}

	var js string
	result := p.Emit(ctx, compiler.EmitOptions{
		TargetSourceFiles: []*ast.SourceFile{sf},
		CheckOutput: func(size int) {
			if err := ctx.Err(); err != nil {
				panic(err)
			}
			if size > tsMaxJSBytes {
				panic(errTSEmitLimit)
			}
		},
		WriteFile: func(name tspath.RootedFilePath, text string, _ *compiler.WriteFileData) error {
			if strings.HasSuffix(name.AsString(), ".js") {
				js = text
			}
			return nil
		},
	})
	if ctx.Err() != nil {
		return tsCompiled{}, tsCanceled(ctx)
	}
	if result == nil || result.EmitSkipped || len(result.Diagnostics) != 0 || js == "" {
		return tsCompiled{}, tsFailure("type_error", "TypeScript emit failed. Nothing ran.")
	}
	if len(js) > tsMaxJSBytes {
		return tsCompiled{}, tsFailure("type_error", errTSEmitLimit.Error())
	}
	// compileScript checks the emitted AST after enum inlining and lowering.
	prog, err := compileScript(js)
	if err == errLogicalFold || err == errBigIntFold {
		return tsCompiled{}, tsFailure("type_error", err.Error())
	}
	if err != nil {
		return tsCompiled{}, tsFailure("type_error", "The emitted script cannot run in Goja.")
	}
	return tsCompiled{prog, len(js)}, nil
}

// Goja supports native BigInt literals. Keep ES2018 lowering for optional
// chaining and nullish coalescing, and retain every other type diagnostic.
func tsSemanticDiagnostics(ctx context.Context, p *compiler.Program, sf *ast.SourceFile) []*ast.Diagnostic {
	ds := p.GetSemanticDiagnostics(ctx, sf)
	return slices.DeleteFunc(ds, func(d *ast.Diagnostic) bool {
		return d.Code() == diagnostics.BigInt_literals_are_not_available_when_targeting_lower_than_ES2020.Code()
	})
}

func tsPosition(sf *ast.SourceFile, pos int, message string) tsDiagnostic {
	// The wrapper's single opening line cancels the conversion to one-based
	// lines. Clamp EOF errors in the suffix to the end of the submitted body.
	pos = max(len(tsPrefix), min(pos, len(sf.Text())-len(tsSuffix)))
	line, col := scanner.GetECMALineAndUTF16CharacterOfPosition(sf, pos)
	return tsDiagnostic{line, int(col) + 1, clipRunes(message, 512)}
}

func tsErrors(sf *ast.SourceFile, ds []*ast.Diagnostic) map[string]any {
	var out []tsDiagnostic
	for _, d := range ds[:min(len(ds), tsMaxDiagnostics)] {
		out = append(out, tsPosition(sf, d.Pos(), d.String()))
	}
	failure := tsFailure("type_error", out[0].Message, out...)
	if strings.Contains(out[0].Message, "WebTarget") {
		failure["hint"] = webTargetGuide + " Validate strings against snapshot nodes before passing them to page.click."
	}
	return failure
}

const tsSuppressionMessage = "TypeScript diagnostic suppression directives are disabled."

func tsForbidden(sf *ast.SourceFile) *tsDiagnostic {
	if len(sf.CommentDirectives) > 0 {
		d := tsPosition(sf, sf.CommentDirectives[0].Loc.Pos(), tsSuppressionMessage)
		return &d
	}
	stmts := sf.Statements.Nodes
	// The only top-level statements must be our complete function and
	// its fixed invocation. Reject any early closing brace in the body.
	if len(stmts) != 2 || !ast.IsFunctionDeclaration(stmts[0]) || stmts[0].Body().End() != len(sf.Text())-len(tsCall) {
		return &tsDiagnostic{1, 1, "Submit only a function body."}
	}
	// The wrapper moves @ts-nocheck past the file prologue. Use the parsed
	// regexp and template boundaries when scanning for comments, since a
	// standalone scanner cannot disambiguate / or template continuations.
	var literals map[int]int
	if strings.Contains(sf.Text(), "@ts-nocheck") {
		literals = make(map[int]int)
	}
	var depth int
	var bad *tsDiagnostic
	var walk ast.Visitor
	walk = func(n *ast.Node) bool {
		if depth >= tsMaxDepth {
			bad = &tsDiagnostic{1, 1, "Script nesting or expression chain is too deep."}
			return true
		}
		if literals != nil && (ast.IsRegularExpressionLiteral(n) || ast.IsTemplateLiteralToken(n)) {
			literals[scanner.GetTokenPosOfNode(n, sf, false)] = n.End()
		}
		message := ""
		switch n.Kind {
		case ast.KindAsyncKeyword:
			message = "Scripts are synchronous. Async functions are disabled."
		case ast.KindImportKeyword, ast.KindImportDeclaration, ast.KindImportEqualsDeclaration:
			message = "External modules are disabled."
		case ast.KindIdentifier, ast.KindStringLiteral, ast.KindNoSubstitutionTemplateLiteral:
			if (n.Text() == "eval" || n.Text() == "Function") && tsValueReference(n) {
				message = "Dynamic code construction is disabled."
			}
		}
		if message != "" {
			d := tsPosition(sf, scanner.GetTokenPosOfNode(n, sf, false), message)
			bad = &d
			return true
		}
		depth++
		stop := n.ForEachChild(walk)
		depth--
		return stop
	}
	walk(stmts[0].Body())
	if bad == nil && literals != nil {
		return tsNoCheckDirective(sf, literals)
	}
	return bad
}

func tsNoCheckDirective(sf *ast.SourceFile, literals map[int]int) *tsDiagnostic {
	s := scanner.NewScanner()
	s.SetText(sf.Text())
	s.SetSkipTrivia(false)
	for kind := s.Scan(); kind != ast.KindEndOfFile; kind = s.Scan() {
		if end, ok := literals[s.TokenStart()]; ok {
			s.ResetPos(end)
			continue
		}
		if kind != ast.KindSingleLineCommentTrivia && kind != ast.KindMultiLineCommentTrivia {
			continue
		}
		comment := s.TokenText()
		for offset := range core.ComputeECMALineStartsSeq(comment) {
			if strings.HasPrefix(strings.TrimLeft(comment[offset:], "/ *\t"), "@ts-nocheck") {
				d := tsPosition(sf, s.TokenStart()+int(offset), tsSuppressionMessage)
				return &d
			}
		}
	}
	return nil
}

// A property name on user data is harmless. Check bare values and direct
// globalThis accesses. The VM also disables computed and aliased constructors.
func tsValueReference(n *ast.Node) bool {
	p := n.Parent
	if (ast.IsPropertyAccessExpression(p) && p.Name() == n) ||
		(ast.IsElementAccessExpression(p) && p.Expression() != n && !ast.IsIdentifier(n)) {
		base := ast.SkipOuterExpressions(p.Expression(), ast.OEKAll)
		return ast.IsIdentifier(base) && base.Text() == "globalThis"
	}
	return ast.IsIdentifier(n) && (ast.IsInExpressionContext(n) || ast.IsShorthandPropertyAssignment(p))
}
