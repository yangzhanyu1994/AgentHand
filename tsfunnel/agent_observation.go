package main

import (
	"bytes"
	"encoding/base64"
	"fmt"
	"image"
	_ "image/jpeg"
	_ "image/png"
	"strings"
)

// Build-time switches for device acceptance. Never let model output or an
// MCP client opt the owner into extra captures or speculative navigation.
var agentVisionPolicy = "off"      // off, enforce
var agentOrderPolicy = "shadow"    // off, shadow, enforce
var agentHistoryPolicy = "compact" // compact, original

func decodeAgentFrame(s *visionShot) image.Image {
	if s == nil || s.Width <= 0 || s.Height <= 0 || s.Width > 1080 || s.Height > 4096 || len(s.Base64) > 8<<20 {
		return nil
	}
	raw, err := base64.StdEncoding.DecodeString(s.Base64)
	if err != nil {
		return nil
	}
	cfg, _, err := image.DecodeConfig(bytes.NewReader(raw))
	if err != nil || cfg.Width != s.Width || cfg.Height != s.Height {
		return nil
	}
	img, _, err := image.Decode(bytes.NewReader(raw))
	if err != nil {
		return nil
	}
	return img
}

// Local comparison only. No crop or pixel data enters diagnostics.
// This is a veto for visible changes, never evidence that a write is safe.
func compareAgentTarget(old, live *visionShot, x, y int) string {
	if old == nil || live == nil || old.ID == "" || live.ID == "" || old.Width != live.Width || old.Height != live.Height || x < 0 || x >= old.Width || y < 0 || y >= old.Height {
		return "unavailable"
	}
	d1, ok1 := asInt64(old.Meta["display_id"])
	d2, ok2 := asInt64(live.Meta["display_id"])
	if !ok1 || !ok2 || d1 < 0 || d1 != d2 || old.Meta["blank_frame"] == true || live.Meta["blank_frame"] == true || live.Meta["stale_frame"] == true {
		return "unavailable"
	}
	a, b := decodeAgentFrame(old), decodeAgentFrame(live)
	if a == nil || b == nil {
		return "unavailable"
	}
	region := image.Rect(x-52, y-36, x+53, y+37).Intersect(a.Bounds())
	changed, center := 0, 0
	for j := region.Min.Y; j < region.Max.Y; j++ {
		for i := region.Min.X; i < region.Max.X; i++ {
			r, g, bl, _ := a.At(i, j).RGBA()
			rr, gg, bb, _ := b.At(i, j).RGBA()
			if absInt(int(r)-int(rr))+absInt(int(g)-int(gg))+absInt(int(bl)-int(bb)) > 3*32*257 {
				changed++
				if absInt(x-i) <= 12 && absInt(y-j) <= 12 {
					center++
				}
			}
		}
	}
	if center >= 20 || changed*100 >= region.Dx()*region.Dy()*4 {
		return "changed"
	}
	return "stable"
}

// Compress only consecutive identical history lines. Never compress the
// current tree, constraints, findings or write ledger.
func agentHistoryView(h []string) []string {
	if agentHistoryPolicy != "compact" || len(h) < 3 {
		return h
	}
	out := make([]string, 0, len(h))
	for i := 0; i < len(h); {
		j := i + 1
		for j < len(h) && h[j] == h[i] {
			j++
		}
		if j-i >= 3 {
			out = append(out, fmt.Sprintf("%s（连续%d次）", h[i], j-i))
		} else {
			out = append(out, h[i:j]...)
		}
		i = j
	}
	return out
}

// A single follow-up is allowed only after an observed, successful profile
// transition. Resolve on the new screen and send through normal click guards.
func nextOrderEntry(sc map[string]any, pkg string, previous treeNode) (agentAction, bool) {
	switch strings.TrimSpace(previous.label()) {
	case "我的", "我的淘宝", "我的京东", "我的闲鱼":
	default:
		return agentAction{}, false
	}
	if pkg == "" || screenPackage(sc) != pkg || isScreenStillLoading(sc) {
		return agentAction{}, false
	}
	if tr, _ := screenNeedsFullRefetch(sc); tr {
		return agentAction{}, false
	}
	if state, _ := detectCaptureObstruction(sc, pkg); state != "" {
		return agentAction{}, false
	}
	if reached, _ := verifyTargetPageReached(sc, pkg, "orders_list", nil, false); reached {
		return agentAction{}, false
	}
	id := 0
	for _, node := range parseTreeNodes(screenTreeText(sc)) {
		switch strings.TrimSpace(node.label()) {
		case "我的订单", "查看全部订单", "我买到的":
			if id != 0 || node.ID <= 0 || !node.Clickable || node.Editable || node.Checkable || node.width() == 0 || node.height() == 0 || isPasswordLikeNode(node) {
				return agentAction{}, false
			}
			id = node.ID
		}
	}
	if id == 0 {
		return agentAction{}, false
	}
	return agentAction{Action: "click", HasNodeID: true, NodeID: id, Reason: "进入订单列表"}, true
}

// Detect exact alternating UI transitions, even when node IDs are recycled.
// A different screen, collection, finding or non-navigation step resets it.
type navCycle struct {
	screens  [4]string
	progress int
}

func (n *navCycle) observe(fp string, progress int) bool {
	if fp == "" || n.progress != progress {
		*n = navCycle{progress: progress}
	}
	a := &n.screens
	copy(a[:], a[1:])
	a[3] = fp
	return fp != "" && a[0] != "" && a[0] != a[1] && a[0] == a[2] && a[1] == a[3]
}
