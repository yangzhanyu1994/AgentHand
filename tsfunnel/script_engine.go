package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"math/big"
	"reflect"
	"runtime/metrics"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/dlclark/regexp2/v2"
	"github.com/dop251/goja"
	"github.com/dop251/goja/parser"
)

// A script is plain synchronous JavaScript run by goja, a pure-Go engine.
// It sees ECMAScript built-ins and the phone functions below, nothing else:
// no file, network, process, environment or timer. Every phone function is
// one call over the same RPC the MCP tools use, so the phone side applies
// the same guards (Sensitive App Guard, DroidPod's own screen, pause).
//
// Some failures end the script where it stands, and a try/catch in the
// script cannot stop that: the time limit, a cancelled request, pause, the
// cap on inputs, an input whose delivery is unknown, and the error codes in
// scriptFatalCodes. Anything else a phone function reports is thrown as a JS
// Error with code, outcome, hint and result, which a script may catch.

const (
	defaultScriptTimeout  = 30 * time.Second
	maxScriptTimeout      = 60 * time.Second
	minScriptTimeout      = time.Second
	defaultScriptMutating = 30
	maxScriptMutating     = 60
	// maxScriptInputAttempts caps every input a script tries, sent or
	// not. An input answered not_sent reached nothing and does not count
	// against MaxMutating, so this is what ends a loop of refused inputs.
	maxScriptInputAttempts = 120
	// failureReadBudget bounds the one screen read taken after a script
	// fails, when the failing step brought no screen of its own.
	failureReadBudget    = 3 * time.Second
	minFailureReadBudget = time.Second
	failureReadMaxNodes  = 60
	maxScreenSummary     = 8 << 10
	maxScriptSleep       = 5 * time.Second
	maxScriptLogLines    = 200
	maxScriptLogBytes    = 16 << 10
	maxScriptOutputs     = 100
	maxScriptResultBytes = 256 << 10
	maxScriptCallStack   = 256
	// scriptHeapGrowth is how far the heap may grow while a script runs
	// before it is stopped. The check samples, so a single huge allocation
	// can still get through; it is there for the loop that builds up.
	scriptHeapGrowth  = 96 << 20
	scriptWatchPeriod = 50 * time.Millisecond
	// scriptStepReserve is kept back from each step's phone budget so the
	// phone can still answer before the script's time is up.
	scriptStepReserve = 500 * time.Millisecond
)

// scriptRegexpTimeout bounds one regular-expression search in a script.
// goja runs every JS RegExp on regexp2, a backtracking engine that by
// default never times out, and a running search does not see vm.Interrupt.
// With this bound a catastrophic pattern ("(a+)+$" on "aaaa…b") throws a
// RangeError after at most this long per search, and the script's own time
// limit then ends a script that keeps trying. It is set once, before any
// script compiles a pattern (regexp2 reads it when a pattern is compiled).
const scriptRegexpTimeout = time.Second

func init() {
	regexp2.DefaultMatchTimeout = scriptRegexpTimeout
}

// scriptFatalCodes end a script whatever it catches: they mean the phone is
// not in a state where a script should go on acting.
var scriptFatalCodes = map[string]bool{
	"blocked_app":        true,
	"protected_ui":       true,
	"paused":             true,
	"server_paused":      true,
	"device_locked":      true,
	"insufficient_scope": true,
	"revoked":            true,
}

// scriptLogCodes are the error codes tsfunnel itself gives a script's end.
// The log names only these: a code a script set on an Error it threw is the
// script's text and never reaches the log (it is logged as script_error).
var scriptLogCodes = map[string]bool{
	"script_syntax_error": true, "script_error": true, "script_timeout": true,
	"script_interrupted": true, "script_memory_limit": true, "script_action_limit": true,
	"request_cancelled": true, "bridge_bad_response": true, "bridge_error": true,
	"outcome_unknown": true, "wait_timeout": true, "too_many_outputs": true,
	"output_too_large": true,
}

// scriptLogCode is what the log says about how a script ended.
func scriptLogCode(code string) string {
	if code == "" || scriptLogCodes[code] || scriptFatalCodes[code] {
		return code
	}
	return "script_error"
}

type scriptOptions struct {
	Code        string
	Args        map[string]any
	Timeout     time.Duration
	Caller      rpcCaller
	Control     bool
	LeaseTTLMs  int64
	MaxMutating int
}

// scriptAbort is the value a script is interrupted with.
type scriptAbort struct {
	Code    string
	Message string
	Call    string
	// Thrown marks an end by an uncaught JS error (a failing step, or the
	// script's own throw), as opposed to a stop a try/catch cannot catch.
	Thrown bool
	// failure is the phone step whose Error ended the script, when the
	// uncaught value is that very Error instance (see classify).
	failure *scriptFailure
}

// scriptFailure is the last error a phone function threw: the Error object
// itself, so an end can be matched to it by identity, and the screen its
// result carried, rendered at throw time. The summary is a Go string the
// script never sees, so what the script does to e.result afterwards
// cannot change it.
type scriptFailure struct {
	err     *goja.Object
	code    string
	summary string
	hint    string
}

type scriptRun struct {
	a      *App
	opts   scriptOptions
	vm     *goja.Runtime
	ctx    context.Context
	parent context.Context
	cancel context.CancelFunc
	start  time.Time
	end    time.Time

	calls      int
	mutating   int
	attempts   int
	delivered  int
	uncertain  bool
	failure    *scriptFailure
	editStatus map[string]any

	logs        []string
	logBytes    int
	logCut      bool
	outputs     map[string]any
	outputBytes int
	lastCall    string

	// gopd is the built-in Object.getOwnPropertyDescriptor, taken before
	// the script runs so the script cannot replace it.
	gopd goja.Callable

	mu    sync.Mutex
	abort *scriptAbort
}

// runScript runs one script and returns its structured result. It never
// panics on what the script does.
func (a *App) runScript(parent context.Context, opts scriptOptions) map[string]any {
	if opts.Timeout <= 0 {
		opts.Timeout = defaultScriptTimeout
	}
	if opts.Timeout < minScriptTimeout {
		opts.Timeout = minScriptTimeout
	}
	if opts.Timeout > maxScriptTimeout {
		opts.Timeout = maxScriptTimeout
	}
	if opts.MaxMutating <= 0 {
		opts.MaxMutating = defaultScriptMutating
	}
	if opts.MaxMutating > maxScriptMutating {
		opts.MaxMutating = maxScriptMutating
	}
	s := &scriptRun{a: a, opts: opts, outputs: map[string]any{}, start: time.Now()}
	s.end = s.start.Add(opts.Timeout)
	s.parent = parent
	s.ctx, s.cancel = context.WithDeadline(parent, s.end)
	defer s.cancel()

	// Source maps are off for the script and for anything it evaluates:
	// with them on, a "//# sourceMappingURL=" comment makes the parser read
	// that path from the phone's storage.
	ast, err := goja.Parse("script.js", "(function(){\n"+opts.Code+"\n})()", parser.WithDisableSourceMaps)
	var prog *goja.Program
	if err == nil {
		prog, err = goja.CompileAST(ast, false)
	}
	if err != nil {
		return s.finish(nil, &scriptAbort{Code: "script_syntax_error", Message: clipRunes(err.Error(), 1000)})
	}

	s.vm = goja.New()
	s.vm.SetParserOptions(parser.WithDisableSourceMaps)
	s.vm.SetMaxCallStackSize(maxScriptCallStack)
	if err := s.install(); err != nil {
		return s.finish(nil, &scriptAbort{Code: "script_error", Message: err.Error()})
	}

	done := make(chan struct{})
	go s.watch(parent, done)
	defer close(done)

	if a.isPaused() {
		s.stop("paused", pausedMessage, "")
	}
	val, runErr := s.runProgram(prog)
	return s.finish(val, s.classify(runErr))
}

func (s *scriptRun) runProgram(prog *goja.Program) (val goja.Value, err error) {
	defer func() {
		// goja turns panics inside the engine into errors; this is for
		// anything that escapes it, so a script can never take the
		// process down.
		if r := recover(); r != nil {
			err = fmt.Errorf("script engine failure: %v", r)
		}
	}()
	return s.vm.RunProgram(prog)
}

// watch interrupts the script on timeout, cancellation, pause or runaway
// memory. It runs until done is closed.
func (s *scriptRun) watch(parent context.Context, done chan struct{}) {
	t := time.NewTicker(scriptWatchPeriod)
	defer t.Stop()
	sample := []metrics.Sample{{Name: "/memory/classes/heap/objects:bytes"}}
	metrics.Read(sample)
	var base uint64
	if sample[0].Value.Kind() == metrics.KindUint64 {
		base = sample[0].Value.Uint64()
	}
	for {
		select {
		case <-done:
			return
		case <-s.ctx.Done():
			s.stopForContext("")
			return
		case <-t.C:
			if s.a.isPaused() {
				s.stop("paused", pausedMessage, "")
				return
			}
			if s.a.scriptPolicy().Policy == scriptPolicyOff {
				s.stop("script_policy_blocked", "scripting is switched off on this phone", "")
				return
			}
			metrics.Read(sample)
			if sample[0].Value.Kind() == metrics.KindUint64 && sample[0].Value.Uint64() > base+scriptHeapGrowth {
				s.stop("script_memory_limit", "the script used too much memory", "")
				return
			}
		}
	}
}

// stop ends the script with an error a try/catch cannot catch. The first
// reason wins.
func (s *scriptRun) stop(code, msg, call string) {
	s.mu.Lock()
	if s.abort == nil {
		s.abort = &scriptAbort{Code: code, Message: msg, Call: call}
		if s.vm != nil {
			s.vm.Interrupt(s.abort)
		}
	}
	s.mu.Unlock()
	s.cancel()
}

// stopForContext stops the script once its context is done: access was
// revoked, the request went away, or the time limit passed.
func (s *scriptRun) stopForContext(call string) {
	if revokedContext(s.parent) {
		s.stop("revoked", errAccessRevoked.Error(), call)
	} else if scriptsOffContext(s.parent) {
		s.stop("script_policy_blocked", "scripting is switched off on this phone", call)
	} else if s.parent.Err() != nil {
		s.stop("request_cancelled", "the request was cancelled", call)
	} else {
		s.stop("script_timeout", fmt.Sprintf("the script ran longer than %s", s.opts.Timeout), call)
	}
}

func (s *scriptRun) aborted() *scriptAbort {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.abort
}

// classify turns what RunProgram returned into the reason the script
// stopped, or nil when it finished.
func (s *scriptRun) classify(err error) *scriptAbort {
	if ab := s.aborted(); ab != nil {
		return ab
	}
	if err == nil {
		return nil
	}
	var intr *goja.InterruptedError
	if errors.As(err, &intr) {
		if ab, ok := intr.Value().(*scriptAbort); ok {
			return ab
		}
		return &scriptAbort{Code: "script_interrupted", Message: "the script was interrupted"}
	}
	var ex *goja.Exception
	if errors.As(err, &ex) {
		ab := s.safeExceptionAbort(ex)
		ab.Thrown = true
		// Only the exact Error a phone step threw carries that step's
		// screen: a caught one is not reused for a later error, even one
		// with the same code.
		if f := s.failure; f != nil {
			if obj, ok := ex.Value().(*goja.Object); ok && obj == f.err {
				ab.failure = f
			}
		}
		return ab
	}
	return &scriptAbort{Code: "script_error", Message: clipRunes(err.Error(), 1000)}
}

// safeExceptionAbort extracts code, call and message from a JS exception
// without invoking user-defined getters or toString() methods outside the
// guarded run.
func (s *scriptRun) safeExceptionAbort(ex *goja.Exception) (ab *scriptAbort) {
	ab = &scriptAbort{Code: "script_error", Message: "script threw an error"}
	defer func() {
		if recover() != nil {
			ab = &scriptAbort{Code: "script_error", Message: "script threw an error"}
		}
	}()
	v := ex.Value()
	if v == nil || goja.IsUndefined(v) || goja.IsNull(v) {
		return ab
	}
	if obj, ok := v.(*goja.Object); ok && obj != nil {
		e := s.newExporter(4096)
		if name, ok := e.ownStringProp(obj, "name"); ok {
			if msg, ok := e.ownStringProp(obj, "message"); ok && msg != "" {
				ab.Message = clipRunes(name+": "+msg, 1000)
			} else if name != "" {
				ab.Message = clipRunes(name, 1000)
			}
		} else if msg, ok := e.ownStringProp(obj, "message"); ok && msg != "" {
			ab.Message = clipRunes(msg, 1000)
		}
		if code, ok := e.ownStringProp(obj, "code"); ok && code != "" {
			ab.Code = clipRunes(code, 128)
		}
		if call, ok := e.ownStringProp(obj, "call"); ok && call != "" {
			ab.Call = clipRunes(call, 64)
		}
		return ab
	}
	if out, err := s.newExporter(2048).export(v); err == nil {
		if str, ok := out.(string); ok && str != "" {
			ab.Message = clipRunes(str, 1000)
		} else if b, err := json.Marshal(out); err == nil {
			ab.Message = clipRunes(string(b), 1000)
		}
	}
	return ab
}

func (s *scriptRun) outcome() string {
	switch {
	case s.uncertain:
		return outcomeUnknown
	case s.delivered > 0:
		return outcomeSent
	}
	return outcomeNotSent
}

func (s *scriptRun) finish(val goja.Value, ab *scriptAbort) map[string]any {
	// The result is converted first, while the watch still runs, and the
	// counts are read only afterwards. The conversion runs no script code
	// (accessors and proxies are skipped), and if anything stopped the
	// script meanwhile, that is what the answer reports.
	var result any
	truncated := false
	if ab == nil && s.vm != nil {
		r, err := s.newExporter(maxScriptResultBytes).export(val)
		switch {
		case errors.Is(err, errExportTooLarge):
			truncated = true
		case err != nil:
			ab = &scriptAbort{Code: "script_error", Message: clipRunes(err.Error(), 1000)}
		default:
			result = r
		}
		if a2 := s.aborted(); a2 != nil {
			ab, result, truncated = a2, nil, false
		}
	}
	out := map[string]any{
		"ok":             ab == nil,
		"calls":          s.calls,
		"mutating_calls": s.mutating,
		"outputs":        s.outputs,
		"logs":           s.logs,
	}
	if s.logs == nil {
		out["logs"] = []string{}
	}
	out["outcome"] = s.outcome()
	if ab == nil {
		out["result"] = result
		if truncated {
			out["result_truncated"] = true
		}
	} else {
		out["error_code"] = ab.Code
		if ab.failure != nil && ab.failure.hint != "" && ab.Code == "no_focused_field" {
			out["hint"] = ab.failure.hint
		}
		if ab.Call == "type" && s.uncertain {
			for k, v := range s.editStatus {
				out[k] = v
			}
		}
		out["error"] = ab.Message
		if ab.Call != "" {
			out["failed_call"] = ab.Call
		}
		// A step that failed (no_match, wait_timeout, a script error) is
		// easier to fix with the screen it failed on. A stop (pause,
		// revoke, a protection, the time limit) gets none.
		if ab.Thrown {
			// The script can put any code on an error it throws, so the
			// activity log gets the one the failing step itself gave.
			noteFrom(s.parent).code = "script_error"
			if ab.failure != nil {
				noteFrom(s.parent).code = ab.failure.code
			}
			if sum := s.failureScreen(ab); sum != "" {
				out["screen_summary"] = sum
			}
		}
	}
	// Measured after the failure read, which is part of the run.
	out["duration_ms"] = time.Since(s.start).Milliseconds()
	// A result too big for a tool answer is dropped, not cut into
	// something that no longer parses. The screen summary goes first, so
	// the outputs and logs stay whenever they fit without it.
	if !fitsScriptResult(out) {
		delete(out, "screen_summary")
	}
	if !fitsScriptResult(out) {
		out["result"] = nil
		out["outputs"] = map[string]any{}
		out["logs"] = []string{}
		out["result_truncated"] = true
	}
	return out
}

func fitsScriptResult(out map[string]any) bool {
	b, err := json.Marshal(out)
	return err == nil && len(b) <= maxScriptResultBytes
}

// canExposeScreen reports whether the script is still allowed to return a
// failure screen summary (neither stopped, cancelled, paused, off, nor revoked).
func (s *scriptRun) canExposeScreen() bool {
	return s.aborted() == nil && s.ctx.Err() == nil && !s.a.isPaused() &&
		s.a.scriptPolicy().Policy != scriptPolicyOff &&
		!revokedContext(s.ctx) && !s.a.callerRevoked(s.opts.Caller)
}

// failureScreen is the screen a failed script ended on, as compact text:
// the screen the failing step's own result carried, or else one read taken
// now, while the script still holds the screen lease. It is "" when the
// script was stopped, the phone is paused, access was revoked, scripting
// was switched off, no time is left, or the read itself was refused (a
// protected app, DroidPod's own screen, a locked phone).
func (s *scriptRun) failureScreen(ab *scriptAbort) string {
	// The checks come before any screen is shown, the one the failing step
	// already brought included: a pause or revoke after it hides it too.
	if !s.canExposeScreen() {
		return ""
	}
	if f := ab.failure; f != nil && f.summary != "" {
		return f.summary
	}
	if s.vm == nil {
		return ""
	}
	left := time.Until(s.end) - scriptStepReserve
	if left < minFailureReadBudget {
		return ""
	}
	if left > failureReadBudget {
		left = failureReadBudget
	}
	res, err := s.a.callPhoneRPCBudget(s.ctx, "get_tree", map[string]any{"max_nodes": failureReadMaxNodes},
		s.opts.Caller, s.opts.LeaseTTLMs, left.Milliseconds())
	if err != nil || !s.canExposeScreen() {
		return ""
	}
	var m map[string]any
	if json.Unmarshal(res, &m) != nil || m == nil {
		return ""
	}
	if code, _ := m["error_code"].(string); code != "" || nestedFatalCode(m) != "" {
		return ""
	}
	sc, _ := m["screen"].(map[string]any)
	if sc == nil {
		return ""
	}
	return summarizeScreen(sc)
}

// summarizeScreen renders a screen the way tool results show it, cut at a
// line boundary to maxScreenSummary bytes. A screen a guard blanked
// (screen.error) carries no tree and is rendered with its note only.
func summarizeScreen(sc map[string]any) string {
	if code, _ := sc["error"].(string); scriptFatalCodes[code] && code != "blocked_app" {
		return ""
	}
	text := renderScreen(sc)
	if len(text) <= maxScreenSummary {
		return text
	}
	cut := strings.LastIndexByte(text[:maxScreenSummary], '\n')
	if cut <= 0 {
		cut = maxScreenSummary
	}
	return strings.ToValidUTF8(text[:cut], "") + "\n…"
}

// ---------------------------------------------------------------- export

// Limits on a value leaving the script (its result, an output, a log line,
// the options of a phone function). They are enforced while the value is
// walked, so a sparse array (a[1e7] = 1) or a deep or wide object is refused
// before it is expanded, not after.
const (
	maxExportDepth   = 16
	maxExportEntries = 4096
	maxExportString  = 64 << 10
)

var (
	errExportTooLarge = errors.New("the value is too large")
	proxyExportType   = reflect.TypeOf(goja.Proxy{})
)

// exporter turns a JS value into plain JSON values (nil, bool, int64,
// float64, string, []any, map[string]any), the way JSON.stringify would,
// within a budget. It never runs script code: accessor properties and
// proxies are skipped, and only an Array's own length is read.
type exporter struct {
	s       *scriptRun
	entries int
	bytes   int
	stack   map[*goja.Object]bool
}

func (s *scriptRun) newExporter(maxBytes int) *exporter {
	return &exporter{s: s, entries: maxExportEntries, bytes: maxBytes, stack: map[*goja.Object]bool{}}
}

// exportOmit marks a value JSON.stringify leaves out of an object
// (undefined, a function, an accessor).
type exportOmit struct{}

func (e *exporter) export(v goja.Value) (out any, err error) {
	defer func() {
		if r := recover(); r != nil {
			out, err = nil, fmt.Errorf("the value could not be converted: %v", r)
		}
	}()
	out, err = e.value(v, 0)
	if _, omit := out.(exportOmit); omit {
		out = nil
	}
	return out, err
}

func (e *exporter) spend(n int) error {
	e.bytes -= n
	if e.bytes < 0 {
		return errExportTooLarge
	}
	return nil
}

func (e *exporter) value(v goja.Value, depth int) (any, error) {
	if v == nil || goja.IsUndefined(v) {
		return exportOmit{}, nil
	}
	if goja.IsNull(v) {
		return nil, e.spend(4)
	}
	obj, isObj := v.(*goja.Object)
	if !isObj {
		switch x := v.Export().(type) {
		case bool:
			return x, e.spend(5)
		case int64:
			return x, e.spend(20)
		case float64:
			if math.IsNaN(x) || math.IsInf(x, 0) {
				return nil, e.spend(4)
			}
			return x, e.spend(24)
		case string:
			if len(x) > maxExportString {
				return nil, errExportTooLarge
			}
			return x, e.spend(len(x) + 2)
		case *big.Int:
			str := x.String()
			return str, e.spend(len(str) + 2)
		}
		return exportOmit{}, nil // a symbol
	}
	if depth >= maxExportDepth || e.stack[obj] {
		return nil, errExportTooLarge
	}
	if obj.ExportType() == proxyExportType {
		return exportOmit{}, nil
	}
	switch obj.ClassName() {
	case "Function", "AsyncFunction", "GeneratorFunction":
		return exportOmit{}, nil
	case "Date":
		if t, ok := obj.Export().(time.Time); ok {
			str := t.UTC().Format("2006-01-02T15:04:05.000Z")
			return str, e.spend(len(str) + 2)
		}
		return nil, e.spend(4)
	case "Array":
		e.stack[obj] = true
		defer delete(e.stack, obj)
		return e.array(obj, depth)
	case "Object", "Error":
		// A typed array or an ArrayBuffer also reports Object; its
		// elements are not walked.
		if t := obj.ExportType(); t != nil && t.Kind() != reflect.Map {
			return map[string]any{}, e.spend(2)
		}
		e.stack[obj] = true
		defer delete(e.stack, obj)
		return e.object(obj, depth)
	}
	// Map, Set, RegExp, Promise, wrappers: JSON.stringify gives {} for most.
	return map[string]any{}, e.spend(2)
}

func (e *exporter) array(obj *goja.Object, depth int) (any, error) {
	n := obj.Get("length").ToInteger()
	if n < 0 || n > int64(e.entries) {
		return nil, errExportTooLarge
	}
	e.entries -= int(n)
	if err := e.spend(2 + int(n)); err != nil {
		return nil, err
	}
	out := make([]any, 0, n)
	for i := int64(0); i < n; i++ {
		v, ok := e.prop(obj, strconv.FormatInt(i, 10))
		if !ok {
			out = append(out, nil)
			continue
		}
		x, err := e.value(v, depth+1)
		if err != nil {
			return nil, err
		}
		if _, omit := x.(exportOmit); omit {
			x = nil
		}
		out = append(out, x)
	}
	return out, nil
}

func (e *exporter) object(obj *goja.Object, depth int) (any, error) {
	keys := obj.Keys()
	if len(keys) > e.entries {
		return nil, errExportTooLarge
	}
	e.entries -= len(keys)
	if err := e.spend(2); err != nil {
		return nil, err
	}
	out := make(map[string]any, len(keys))
	for _, k := range keys {
		v, ok := e.prop(obj, k)
		if !ok {
			continue
		}
		x, err := e.value(v, depth+1)
		if err != nil {
			return nil, err
		}
		if _, omit := x.(exportOmit); omit {
			continue
		}
		if err := e.spend(len(k) + 4); err != nil {
			return nil, err
		}
		out[k] = x
	}
	return out, nil
}

// prop reads an own data property through the built-in
// Object.getOwnPropertyDescriptor. An accessor is skipped, so no getter
// runs (and no phone function can be called) while a value is converted.
// Keys on the descriptor itself are checked via desc.Keys() so getters placed
// on Object.prototype cannot fire either.
func (e *exporter) prop(obj *goja.Object, key string) (goja.Value, bool) {
	if e.s.gopd == nil {
		return nil, false
	}
	d, err := e.s.gopd(goja.Undefined(), obj, e.s.vm.ToValue(key))
	if err != nil {
		panic(err)
	}
	desc, ok := d.(*goja.Object)
	if !ok {
		return nil, false
	}
	hasValue := false
	for _, k := range desc.Keys() {
		switch k {
		case "get", "set":
			return nil, false
		case "value":
			hasValue = true
		}
	}
	if !hasValue {
		return nil, false
	}
	return desc.Get("value"), true
}

func (e *exporter) ownStringProp(obj *goja.Object, key string) (string, bool) {
	v, ok := e.prop(obj, key)
	if !ok || v == nil || goja.IsUndefined(v) || goja.IsNull(v) {
		return "", false
	}
	out, err := e.export(v)
	if err != nil {
		return "", false
	}
	str, ok := out.(string)
	return str, ok
}

// exportJSON converts v within maxBytes and returns it as plain JSON values.
func (s *scriptRun) exportJSON(v goja.Value, maxBytes int) (any, error) {
	return s.newExporter(maxBytes).export(v)
}

// ---------------------------------------------------------------- the API

func (s *scriptRun) install() error {
	vm := s.vm
	if gopd, ok := goja.AssertFunction(vm.Get("Object").ToObject(vm).Get("getOwnPropertyDescriptor")); ok {
		s.gopd = gopd
	} else {
		return errors.New("Object.getOwnPropertyDescriptor is missing")
	}
	set := func(name string, fn func(goja.FunctionCall) goja.Value) error {
		return vm.Set(name, fn)
	}
	phone := func(name, action string, mutating bool, build func(goja.FunctionCall) map[string]any, post func(map[string]any) goja.Value) func(goja.FunctionCall) goja.Value {
		return func(call goja.FunctionCall) goja.Value {
			params := build(call)
			res := s.call(name, action, mutating, params)
			if res == nil {
				return goja.Undefined()
			}
			if post != nil {
				return post(res)
			}
			return vm.ToValue(res)
		}
	}
	noArgs := func(goja.FunctionCall) map[string]any { return map[string]any{} }
	firstObj := func(call goja.FunctionCall) map[string]any { return s.objArg(call.Argument(0)) }

	fns := map[string]func(goja.FunctionCall) goja.Value{
		"status": phone("status", "status", false, noArgs, nil),
		"read": phone("read", "get_tree", false, func(call goja.FunctionCall) map[string]any {
			p := map[string]any{"format": "json"}
			mergeInto(p, s.objArg(call.Argument(0)))
			return p
		}, func(res map[string]any) goja.Value {
			if sc, ok := res["screen"]; ok {
				return vm.ToValue(sc)
			}
			return vm.ToValue(res)
		}),
		"find": phone("find", "find", false, func(call goja.FunctionCall) map[string]any {
			return s.selectorArg(call.Argument(0), "text")
		}, nil),
		"click": phone("click", "click", true, func(call goja.FunctionCall) map[string]any {
			p := s.selectorArg(call.Argument(0), "text")
			mergeInto(p, s.objArg(call.Argument(1)))
			if v := p["return_screenshot"]; v != nil && v != false {
				s.throw("click", "invalid_args", outcomeNotSent, "Use phone_click outside a script to return an image.", nil)
			}
			return p
		}, nil),
		"type": phone("type", "type", true, func(call goja.FunctionCall) map[string]any {
			p := map[string]any{}
			if t := call.Argument(0); !goja.IsUndefined(t) && !goja.IsNull(t) {
				p["text"] = t.String()
			}
			mergeInto(p, s.objArg(call.Argument(1)))
			return p
		}, nil),
		"scroll": phone("scroll", "scroll", true, func(call goja.FunctionCall) map[string]any {
			p := s.selectorArg(call.Argument(0), "direction")
			mergeInto(p, s.objArg(call.Argument(1)))
			return p
		}, nil),
		"wait": phone("wait", "wait", false, func(call goja.FunctionCall) map[string]any {
			p := map[string]any{"return_tree": false}
			// wait("Done") is wait({text: "Done"}); an object is a condition
			// or a selector, and a second object adds options (timeout_ms).
			if arg := call.Argument(0); arg != nil && !goja.IsUndefined(arg) && !goja.IsNull(arg) {
				if _, isObj := arg.(*goja.Object); isObj {
					mergeInto(p, s.objArg(arg))
				} else {
					p["text"] = arg.String()
				}
			}
			mergeInto(p, s.objArg(call.Argument(1)))
			return p
		}, func(res map[string]any) goja.Value {
			if m, _ := res["matched"].(bool); !m {
				s.throw("wait", "wait_timeout", "", "the condition did not hold within timeout_ms", res)
			}
			return vm.ToValue(res)
		}),
		"globalAction": phone("globalAction", "global_action", true, func(call goja.FunctionCall) map[string]any {
			return s.selectorArg(call.Argument(0), "action")
		}, nil),
		"openApp": phone("openApp", "open_app", true, func(call goja.FunctionCall) map[string]any {
			p := s.selectorArg(call.Argument(0), "app")
			mergeInto(p, s.objArg(call.Argument(1)))
			return p
		}, nil),
		"closeApp": phone("closeApp", "close_app", true, func(call goja.FunctionCall) map[string]any {
			return s.selectorArg(call.Argument(0), "app")
		}, nil),
		"openUrl": phone("openUrl", "open_url", true, func(call goja.FunctionCall) map[string]any {
			p := s.selectorArg(call.Argument(0), "url")
			mergeInto(p, s.objArg(call.Argument(1)))
			return p
		}, nil),
		"apps": phone("apps", "list_apps", false, func(call goja.FunctionCall) map[string]any {
			return s.selectorArg(call.Argument(0), "query")
		}, nil),
		"notifications":     phone("notifications", "get_notifications", false, firstObj, nil),
		"replyNotification": phone("replyNotification", "reply_notification", true, firstObj, nil),
		"readList":          phone("readList", "read_list", true, firstObj, nil),
		"sleep":             s.sleep,
		"log":               s.log,
		"output":            s.output,
	}
	for name, fn := range fns {
		if err := set(name, fn); err != nil {
			return err
		}
	}
	// args is a frozen copy: the script can read it but changes nothing.
	argsJSON, err := json.Marshal(s.opts.Args)
	if err != nil || s.opts.Args == nil {
		argsJSON = []byte("{}")
	}
	if err := vm.Set("__argsJSON", string(argsJSON)); err != nil {
		return err
	}
	_, err = vm.RunString(scriptPrelude)
	return err
}

// scriptPrelude defines what is easier said in JavaScript.
const scriptPrelude = `
(function (g) {
  function deepFreeze(o) {
    if (o && typeof o === 'object' && !Object.isFrozen(o)) {
      Object.freeze(o);
      Object.keys(o).forEach(function (k) { deepFreeze(o[k]); });
    }
    return o;
  }
  g.args = deepFreeze(JSON.parse(g.__argsJSON));
  delete g.__argsJSON;
  var log = g.log;
  g.console = Object.freeze({ log: log, info: log, warn: log, error: log, debug: log });
  g.readField = function (selector, opts) {
    opts = opts || {};
    var take = opts.take;
    if (take !== undefined && take !== null &&
        ['text', 'desc', 'hint', 'res_id', 'class'].indexOf(take) < 0) {
      var bad = new Error('readField: take must be one of text, desc, hint, res_id, class');
      bad.code = 'invalid_args'; bad.outcome = 'not_sent'; bad.call = 'readField';
      throw bad;
    }
    var r = g.find(selector);
    var i = opts.index || 0;
    if (!r || !r.matches || r.matches.length <= i) {
      var e = new Error('no node matches the selector');
      e.code = 'not_found'; e.outcome = 'not_sent'; e.call = 'readField'; e.result = r;
      throw e;
    }
    var m = r.matches[i];
    var v = take ? (m[take] || '') : (m.text || m.desc || '');
    if (opts.regex) {
      var mm = new RegExp(opts.regex, opts.flags || '').exec(v);
      if (!mm) return null;
      return mm.length > 1 && mm[1] !== undefined ? mm[1] : mm[0];
    }
    return v;
  };
})(this);
`

func mergeInto(dst, src map[string]any) {
	for k, v := range src {
		dst[k] = v
	}
}

// objArg reads an options object; anything else counts as no options. One
// too large to send is thrown as invalid_args.
func (s *scriptRun) objArg(v goja.Value) map[string]any {
	if v == nil || goja.IsUndefined(v) || goja.IsNull(v) {
		return map[string]any{}
	}
	if _, ok := v.(*goja.Object); !ok {
		return map[string]any{}
	}
	x, err := s.exportJSON(v, maxScriptResultBytes)
	if err != nil {
		s.throw("options", "invalid_args", outcomeNotSent, "the options object is too large or cannot be sent", nil)
	}
	// A round trip through JSON gives the phone plain values only.
	b, err := json.Marshal(x)
	if err != nil {
		return map[string]any{}
	}
	var m map[string]any
	if json.Unmarshal(b, &m) != nil || m == nil {
		return map[string]any{}
	}
	return m
}

// selectorArg reads the first argument of a phone function: an object is
// taken as it is, a number as a node_id and anything else as the value of key.
func (s *scriptRun) selectorArg(v goja.Value, key string) map[string]any {
	if v == nil || goja.IsUndefined(v) || goja.IsNull(v) {
		return map[string]any{}
	}
	if _, ok := v.(*goja.Object); ok {
		return s.objArg(v)
	}
	if x, ok := v.Export().(int64); ok && key == "text" {
		return map[string]any{"node_id": x}
	}
	if x, ok := v.Export().(float64); ok && key == "text" {
		return map[string]any{"node_id": int64(x)}
	}
	return map[string]any{key: v.String()}
}

// call runs one phone action for the script. It returns nil after it has
// stopped the script; a non-fatal failure is thrown as a JS error.
func (s *scriptRun) call(name, action string, mutating bool, params map[string]any) map[string]any {
	if s.aborted() != nil {
		return nil
	}
	if s.ctx.Err() != nil {
		s.stopForContext(name)
		return nil
	}
	if s.a.isPaused() {
		s.stop("paused", pausedMessage, name)
		return nil
	}
	if s.a.scriptPolicy().Policy == scriptPolicyOff {
		s.stop("script_policy_blocked", "scripting is switched off on this phone", name)
		return nil
	}
	// The caller's access is checked again before every step: Revoke on
	// the phone also cancels the run, and this closes the gap in between.
	if revokedContext(s.ctx) || s.a.callerRevoked(s.opts.Caller) {
		s.stop("revoked", errAccessRevoked.Error(), name)
		return nil
	}
	if mutating && !s.opts.Control {
		s.stop("insufficient_scope", "this connection was approved for "+scopeRead+" only, so a script cannot call "+name, name)
		return nil
	}
	if mutating && s.mutating >= s.opts.MaxMutating {
		s.stop("script_action_limit", fmt.Sprintf("the script reached its limit of %d inputs", s.opts.MaxMutating), name)
		return nil
	}
	if mutating && s.attempts >= maxScriptInputAttempts {
		s.stop("script_action_limit", fmt.Sprintf("the script tried %d inputs, the most it may try", maxScriptInputAttempts), name)
		return nil
	}
	left := time.Until(s.end) - scriptStepReserve
	if left < 200*time.Millisecond {
		s.stop("script_timeout", fmt.Sprintf("the script ran longer than %s", s.opts.Timeout), name)
		return nil
	}
	s.calls++
	if mutating {
		s.mutating++
		s.attempts++
	}
	// An input the phone answered not_sent reached nothing: it gives back
	// its place under MaxMutating (attempts still counts it).
	notSent := func(outcome string) {
		if mutating && outcome == outcomeNotSent && s.mutating > 0 {
			s.mutating--
		}
	}
	s.lastCall = name
	res, err := s.a.callPhoneRPCBudget(s.ctx, action, params, s.opts.Caller, s.opts.LeaseTTLMs, left.Milliseconds())
	if ab := s.aborted(); ab != nil {
		// Stopped while the step was out: if it was an input, nobody knows
		// whether it landed.
		if mutating {
			s.uncertain = true
		}
		return nil
	}
	if err != nil {
		var pe *phoneError
		if !errors.As(err, &pe) {
			pe = &phoneError{outcomeUnknown, "bridge_error", err.Error()}
		}
		notSent(pe.Outcome)
		if pe.Outcome == outcomeUnknown {
			if mutating {
				s.uncertain = true
			}
			s.stop(pe.Code, pe.Msg, name)
			return nil
		}
		if scriptFatalCodes[pe.Code] {
			s.stop(pe.Code, pe.Msg, name)
			return nil
		}
		m := map[string]any{"error_code": pe.Code, "error": pe.Msg}
		if mutating {
			m["outcome"] = pe.Outcome
		}
		s.throw(name, pe.Code, pe.Outcome, pe.Msg, m)
		return nil
	}
	var m map[string]any
	if json.Unmarshal(res, &m) != nil || m == nil {
		if mutating {
			s.uncertain = true
		}
		s.stop("bridge_bad_response", "phone bridge sent an unreadable answer", name)
		return nil
	}
	outcome, _ := m["outcome"].(string)
	notSent(outcome)
	if mutating {
		switch outcome {
		case outcomeSent:
			s.delivered++
		case outcomeUnknown:
			s.uncertain = true
		}
	}
	code, _ := m["error_code"].(string)
	// A guard can also answer inside the result: the tree a step returns
	// (screen.error), or the reason a loop stopped (stopped_by). Those end
	// the script the same way as a top-level error_code.
	if fatal := nestedFatalCode(m); fatal != "" {
		msg, _ := m["error"].(string)
		if msg == "" {
			msg = "the phone refused to go on: " + fatal
		}
		s.stop(fatal, msg, name)
		return nil
	}
	if stopped, _ := m["stopped_by"].(string); stopped == outcomeUnknown {
		if mutating {
			s.uncertain = true
		}
		s.stop("outcome_unknown", unknownHint, name)
		return nil
	}
	if outcome == outcomeUnknown {
		// Keep only verification flags from the terminal step, never the draft or its screen.
		if name == "type" && m["method"] == "ime_direct" {
			s.editStatus = map[string]any{}
			for _, k := range []string{"value_matches", "submit_sent"} {
				if v, ok := m[k]; ok && (v == nil || v == false || v == true) {
					s.editStatus[k] = v
				}
			}
		}
		if code == "" {
			code = "outcome_unknown"
		}
		msg, _ := m["error"].(string)
		if msg == "" {
			msg = unknownHint
		}
		s.stop(code, msg, name)
		return nil
	}
	if code != "" {
		msg, _ := m["error"].(string)
		if scriptFatalCodes[code] {
			if msg == "" {
				msg = code
			}
			s.stop(code, msg, name)
			return nil
		}
		s.throw(name, code, outcome, msg, m)
		return nil
	}
	return m
}

// nestedFatalCode finds a scriptFatalCodes code anywhere a phone answer can
// carry one: error_code, screen.error / screen.error_code, stopped_by.
func nestedFatalCode(m map[string]any) string {
	candidates := []any{m["error_code"], m["stopped_by"], m["screen_skipped"]}
	if sc, ok := m["screen"].(map[string]any); ok {
		candidates = append(candidates, sc["error"], sc["error_code"])
	}
	for _, c := range candidates {
		if code, _ := c.(string); scriptFatalCodes[code] {
			return code
		}
	}
	return ""
}

// throw raises a JS Error the script may catch.
func (s *scriptRun) throw(call, code, outcome, msg string, result map[string]any) {
	if msg == "" {
		msg = code
	}
	obj, err := s.vm.New(s.vm.Get("Error"), s.vm.ToValue(call+": "+msg))
	if err != nil {
		panic(s.vm.ToValue(call + ": " + msg))
	}
	_ = obj.Set("code", code)
	_ = obj.Set("call", call)
	if outcome != "" {
		_ = obj.Set("outcome", outcome)
	}
	f := &scriptFailure{err: obj, code: code}
	if code == "no_focused_field" {
		f.hint, _ = result["hint"].(string)
	}
	if f.hint != "" {
		_ = obj.Set("hint", f.hint)
	} else if h := hintFor(code, result); h != "" {
		_ = obj.Set("hint", h)
	}
	if sc, ok := result["screen"].(map[string]any); ok {
		f.summary = summarizeScreen(sc)
	}
	if result != nil {
		_ = obj.Set("result", result)
	}
	s.failure = f
	panic(obj)
}

func (s *scriptRun) sleep(call goja.FunctionCall) goja.Value {
	if revokedContext(s.ctx) || s.a.callerRevoked(s.opts.Caller) {
		s.stop("revoked", errAccessRevoked.Error(), "sleep")
		return goja.Undefined()
	}
	ms := call.Argument(0).ToInteger()
	if ms <= 0 {
		return goja.Undefined()
	}
	d := time.Duration(ms) * time.Millisecond
	if d > maxScriptSleep {
		d = maxScriptSleep
	}
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-t.C:
	case <-s.ctx.Done():
		s.stopForContext("sleep")
	}
	return goja.Undefined()
}

func (s *scriptRun) log(call goja.FunctionCall) goja.Value {
	if s.logCut {
		return goja.Undefined()
	}
	parts := make([]string, 0, len(call.Arguments))
	for _, v := range call.Arguments {
		parts = append(parts, s.formatLogValue(v))
	}
	line := strings.Join(parts, " ")
	if len(s.logs) >= maxScriptLogLines || s.logBytes+len(line) > maxScriptLogBytes {
		s.logs = append(s.logs, "… (log truncated)")
		s.logCut = true
		return goja.Undefined()
	}
	s.logs = append(s.logs, line)
	s.logBytes += len(line)
	return goja.Undefined()
}

func (s *scriptRun) formatLogValue(v goja.Value) string {
	if v == nil || goja.IsUndefined(v) {
		return "undefined"
	}
	if goja.IsNull(v) {
		return "null"
	}
	if _, ok := v.(*goja.Object); !ok {
		str := v.String()
		if len(str) > maxScriptLogBytes {
			return str[:maxScriptLogBytes]
		}
		return str
	}
	x, err := s.exportJSON(v, maxScriptLogBytes)
	if err != nil {
		return "[value too large to log]"
	}
	if b, err := json.Marshal(x); err == nil {
		return string(b)
	}
	return "[value]"
}

func (s *scriptRun) output(call goja.FunctionCall) goja.Value {
	key := clipRunes(call.Argument(0).String(), 64)
	if _, exists := s.outputs[key]; !exists && len(s.outputs) >= maxScriptOutputs {
		s.throw("output", "too_many_outputs", "", fmt.Sprintf("at most %d outputs", maxScriptOutputs), nil)
	}
	left := maxScriptResultBytes - s.outputBytes
	x, err := s.exportJSON(call.Argument(1), left)
	var size int
	if err == nil {
		b, mErr := json.Marshal(x)
		size, err = len(b)+len(key), mErr
		if err == nil && size > left {
			err = errExportTooLarge
		}
	}
	if err != nil {
		s.throw("output", "output_too_large", "", fmt.Sprintf("outputs are limited to %d bytes in all", maxScriptResultBytes), nil)
	}
	s.outputs[key] = x
	s.outputBytes += size
	return goja.Undefined()
}
