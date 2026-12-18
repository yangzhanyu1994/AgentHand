package main

import (
	"bytes"
	"encoding/json"
	"fmt"
	"strings"
	"sync"
)

// screenDiffCache 按客户端保存最近一次看到的紧凑树基线，
// 同窗口、同 App 且变化可控时只返回 screen_diff 以大幅压缩 token。
type screenDiffCache struct {
	mu       sync.Mutex
	byClient map[string]*cachedScreen
}

type cachedScreen struct {
	pkg     string
	treePkg string
	winSig  string
	lines   []string
}

func newScreenDiffCache() *screenDiffCache {
	return &screenDiffCache{byClient: make(map[string]*cachedScreen)}
}

func (c *screenDiffCache) clearAll() {
	if c == nil {
		return
	}
	c.mu.Lock()
	clear(c.byClient)
	c.mu.Unlock()
}

func (c *screenDiffCache) clearClient(clientID string) {
	if c == nil {
		return
	}
	c.mu.Lock()
	delete(c.byClient, clientID)
	c.mu.Unlock()
}

func (c *screenDiffCache) swap(clientID string, next *cachedScreen) *cachedScreen {
	if c == nil {
		return nil
	}
	c.mu.Lock()
	prev := c.byClient[clientID]
	if next == nil {
		delete(c.byClient, clientID)
	} else {
		c.byClient[clientID] = next
	}
	c.mu.Unlock()
	return prev
}

func windowsSignature(sc map[string]any) string {
	ws, _ := sc["windows"].([]any)
	if len(ws) == 0 {
		return ""
	}
	var b strings.Builder
	for i, raw := range ws {
		w, _ := raw.(map[string]any)
		if w == nil {
			continue
		}
		if i > 0 {
			b.WriteByte('|')
		}
		fmt.Fprintf(&b, "%s:%s:%s:%s:%v",
			field(w["type"]), field(w["package"]), field(w["title"]),
			string(compactJSON(w["bounds"])), w["active"] == true)
	}
	return b.String()
}

func splitTreeLines(tree string) []string {
	if tree == "" {
		return nil
	}
	raw := strings.Split(tree, "\n")
	out := make([]string, 0, len(raw))
	for _, line := range raw {
		if line != "" {
			out = append(out, line)
		}
	}
	return out
}

func (c *screenDiffCache) renderScreen(clientID string, sc map[string]any, m map[string]any, allowDiff bool) string {
	fullText := renderScreen(sc)
	if c == nil {
		return fullText
	}
	if f, _ := sc["format"].(string); f == "json" {
		return fullText
	}
	if sc["error"] != nil || sc["blocked_package"] != nil {
		c.clearClient(clientID)
		return fullText
	}

	treeStr, hasTree := sc["tree"].(string)
	if !hasTree {
		return fullText
	}
	newLines := splitTreeLines(treeStr)
	cur := &cachedScreen{
		pkg:     field(sc["package"]),
		treePkg: fmt.Sprint(sc["tree_package"]),
		winSig:  windowsSignature(sc),
		lines:   newLines,
	}
	prev := c.swap(clientID, cur)

	if !allowDiff || prev == nil || len(prev.lines) < 6 {
		return fullText
	}
	if m != nil && (m["window_changed"] == true || m["app_changed"] == true) {
		return fullText
	}
	if prev.pkg != cur.pkg || prev.treePkg != cur.treePkg || prev.winSig != cur.winSig {
		return fullText
	}

	oldCounts := make(map[string]int, len(prev.lines))
	for _, line := range prev.lines {
		oldCounts[line]++
	}
	newCounts := make(map[string]int, len(newLines))
	for _, line := range newLines {
		newCounts[line]++
	}

	var added []string
	unchanged := 0
	remOld := make(map[string]int, len(oldCounts))
	for k, v := range oldCounts {
		remOld[k] = v
	}
	for _, line := range newLines {
		if remOld[line] > 0 {
			remOld[line]--
			unchanged++
		} else {
			added = append(added, line)
		}
	}

	remNew := make(map[string]int, len(newCounts))
	for k, v := range newCounts {
		remNew[k] = v
	}
	var removed []string
	for _, line := range prev.lines {
		if remNew[line] > 0 {
			remNew[line]--
		} else {
			removed = append(removed, line)
		}
	}

	if len(added) == 0 && len(removed) == 0 {
		var b strings.Builder
		fmt.Fprintf(&b, "screen_diff: package=%s screen_on=%s is_locked=%s ime_visible=%s nodes=%s unchanged=%d added=0 removed=0 (no changes)",
			field(sc["package"]), field(sc["screen_on"]), field(sc["is_locked"]),
			field(sc["ime_visible"]), field(sc["node_count"]), unchanged)
		return b.String()
	}

	if len(added)+len(removed) >= len(newLines) {
		return fullText
	}

	var b strings.Builder
	fmt.Fprintf(&b, "screen_diff: package=%s", field(sc["package"]))
	if tp, _ := sc["tree_package"].(string); tp != "" {
		fmt.Fprintf(&b, " tree_package=%s", tp)
	}
	fmt.Fprintf(&b, " screen_on=%s is_locked=%s ime_visible=%s truncated=%s nodes=%s unchanged=%d added=%d removed=%d",
		field(sc["screen_on"]), field(sc["is_locked"]), field(sc["ime_visible"]),
		field(sc["truncated"]), field(sc["node_count"]), unchanged, len(added), len(removed))
	for _, line := range removed {
		b.WriteString("\n- ")
		b.WriteString(line)
	}
	for _, line := range added {
		b.WriteString("\n+ ")
		b.WriteString(line)
	}
	if _, hasHidden := sc["hidden_protected"]; hasHidden {
		b.WriteString("\nnote: " + hiddenProtectedNote)
	}
	diffText := b.String()
	if len(diffText) >= len(fullText)*70/100 {
		return fullText
	}
	return diffText
}

func shouldUseScreenDiff(name string, args map[string]any) bool {
	if args != nil {
		if args["full"] == true || args["tree_mode"] == "full" {
			return false
		}
		if args["tree_mode"] == "diff" {
			return true
		}
		if name == "phone_get_tree" {
			return args["diff"] == true
		}
	}
	return name != "phone_get_tree"
}

func (a *App) renderToolResultForClient(clientID, name string, args map[string]any, raw json.RawMessage) (string, bool) {
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	var m map[string]any
	if err := dec.Decode(&m); err != nil || m == nil {
		var buf bytes.Buffer
		if json.Compact(&buf, raw) == nil {
			return buf.String(), false
		}
		return string(raw), false
	}
	return a.renderResultMapForClient(clientID, name, args, m)
}

func (a *App) renderResultMapForClient(clientID, name string, args map[string]any, m map[string]any) (string, bool) {
	isError := false
	if code, _ := m["error_code"].(string); code != "" {
		isError = true
		addHint(m, code)
	}
	screenText := ""
	if sc, ok := m["screen"].(map[string]any); ok {
		if f, _ := sc["format"].(string); f == "json" {
			delete(sc, "format")
		} else {
			if a != nil && a.screenDiff != nil {
				screenText = a.screenDiff.renderScreen(clientID, sc, m, shouldUseScreenDiff(name, args))
			} else {
				screenText = renderScreen(sc)
			}
			delete(m, "screen")
		}
	}
	var parts []string
	if len(m) > 0 {
		parts = append(parts, marshalResult(m))
	}
	if screenText != "" {
		parts = append(parts, screenText)
	}
	return strings.Join(parts, "\n"), isError
}
