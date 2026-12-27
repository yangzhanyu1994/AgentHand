package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"image"
	"image/color"
	"image/draw"
	"image/png"
	"net/http"
	"strings"
	"sync/atomic"
	"testing"
)

func testAgentFrame(t *testing.T, rect image.Rectangle) *visionShot {
	t.Helper()
	img := image.NewRGBA(image.Rect(0, 0, 300, 200))
	draw.Draw(img, img.Bounds(), image.Black, image.Point{}, draw.Src)
	draw.Draw(img, rect, image.NewUniform(color.White), image.Point{}, draw.Src)
	var buf bytes.Buffer
	if err := png.Encode(&buf, img); err != nil {
		t.Fatal(err)
	}
	return &visionShot{ID: "frame", Base64: base64.StdEncoding.EncodeToString(buf.Bytes()), Width: 300, Height: 200, Meta: map[string]any{"display_id": float64(8)}}
}
func TestAgentTargetComparison(t *testing.T) {
	orig := testAgentFrame(t, image.Rectangle{})
	far := testAgentFrame(t, image.Rect(220, 0, 300, 60))
	near := testAgentFrame(t, image.Rect(90, 90, 105, 101))
	if compareAgentTarget(orig, far, 100, 100) != "stable" || compareAgentTarget(orig, near, 100, 100) != "changed" {
		t.Fatal("target and unrelated changes not distinguished")
	}
	for _, k := range []string{"blank_frame", "stale_frame", "display_id"} {
		other := testAgentFrame(t, image.Rectangle{})
		other.Meta[k] = true
		if compareAgentTarget(orig, other, 100, 100) != "unavailable" {
			t.Fatalf("accepted %s", k)
		}
	}
	far.Base64 = "broken"
	if compareAgentTarget(orig, far, 100, 100) != "unavailable" {
		t.Error("invalid data")
	}
}
func TestAgentHistoryAndAlternation(t *testing.T) {
	h := []string{"first", "blocked", "blocked", "blocked", "last"}
	if got := agentHistoryView(h); len(got) != 3 || !strings.Contains(got[1], "3") || got[2] != "last" || h[1] != "blocked" {
		t.Fatalf("history: %v", got)
	}
	var cycle navCycle
	for _, fp := range []string{"A", "B", "A"} {
		if cycle.observe(fp, 1) {
			t.Error("premature warning")
		}
	}
	if !cycle.observe("B", 1) || cycle.observe("A", 2) {
		t.Error("progress must reset cycle")
	}
}
func TestAgentFollowupRequiresUniqueOrderEntry(t *testing.T) {
	source := treeNode{Text: "我的"}
	sc := navFixture(3, "我的订单")
	sc["tree"] = screenTreeText(sc) + "\n[5] Button \"首页\" clickable [0,500,100,550]\n[6] Button \"购物车\" clickable [100,500,200,550]"
	pkg := screenPackage(sc)
	if act, ok := nextOrderEntry(sc, pkg, source); !ok || act.NodeID != 3 || !act.HasNodeID || act.Action != "click" {
		t.Fatalf("missing unique candidate %+v", act)
	}
	if _, ok := nextOrderEntry(sc, "other", source); ok {
		t.Error("cross-package followup")
	}
	if _, ok := nextOrderEntry(sc, pkg, treeNode{Text: "发送"}); ok {
		t.Error("unexpected prior action")
	}
	tree := screenTreeText(sc)
	for _, line := range []string{"[7] Button \"我的订单\" clickable [5,8,100,50]", "[8] TextView \"正在加载\"", "[9] TextView \"安全验证\""} {
		sc["tree"] = tree + "\n" + line
		if _, ok := nextOrderEntry(sc, pkg, source); ok {
			t.Errorf("unsafe followup: %s", line)
		}
	}
}

func TestVisionPolicyVetoesMovedTarget(t *testing.T) {
	old := agentVisionPolicy
	agentVisionPolicy = "enforce"
	t.Cleanup(func() { agentVisionPolicy = old })
	var shots, clicks, models atomic.Int32
	before, after := testAgentFrame(t, image.Rectangle{}), testAgentFrame(t, image.Rect(75, 80, 130, 118))
	app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		reply := `{"action":"click","x":100,"y":100}`
		if models.Add(1) > 1 {
			reply = `{"action":"need_user","summary":"target moved"}`
		}
		json.NewEncoder(w).Encode(map[string]any{"choices": []any{map[string]any{"message": map[string]any{"content": reply}}}})
	}, func(req bridgeRequest) any {
		switch req.Action {
		case "screenshot":
			data := before.Base64
			n := shots.Add(1)
			if n > 1 {
				data = after.Base64
			}
			return map[string]any{"display_id": 8, "screenshot_id": fmt.Sprint(n), "base64": data, "mime_type": "image/png", "image_width": 300, "image_height": 200}
		case "click":
			clicks.Add(1)
		}
		return map[string]any{"screen": map[string]any{"package": "com.example.shop", "node_count": 6, "tree": "[1] FrameLayout [0,0,300,200]\n[2] ViewGroup [0,0,300,200]\n[3] View [0,0,200,200]"}}
	})
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	blocks, _ := callToolFull(t, app, ctx, "phone_agent", map[string]any{"goal": "检查弹窗"})
	r := firstTextJSON(t, blocks)
	stats, _ := r["execution_timing"].(map[string]any)
	if stats["visual_changes"] != float64(1) || clicks.Load() != 0 || shots.Load() != 2 || models.Load() != 2 {
		t.Fatalf("clicks=%v shots=%v models=%v stats=%v", clicks.Load(), shots.Load(), models.Load(), stats)
	}
}

func TestAgentOrderPolicyShadowAndEnforce(t *testing.T) {
	old := agentOrderPolicy
	t.Cleanup(func() { agentOrderPolicy = old })
	for _, mode := range []string{"off", "shadow", "enforce"} {
		t.Run(mode, func(t *testing.T) {
			agentOrderPolicy = mode
			var clicks, models atomic.Int32
			app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
				reply := `{"action":"done","summary":"已查看页面"}`
				if models.Add(1) == 1 {
					reply = `{"action":"click","node_id":1}`
				}
				json.NewEncoder(w).Encode(map[string]any{"choices": []any{map[string]any{"message": map[string]any{"content": reply}}}})
			}, func(req bridgeRequest) any {
				if req.Action == "skill_lookup" {
					return map[string]any{"available": false}
				}
				sc := navFixture(1, "我的")
				if req.Action == "click" {
					n := clicks.Add(1)
					sc = navFixture(3, "我的订单")
					sc["tree"] = screenTreeText(sc) + "\n[5] Button \"首页\" clickable [0,500,100,550]\n[6] Button \"购物车\" clickable [100,500,200,550]"
					if n == 2 {
						if req.Params["node_id"] != float64(3) || req.Params["_require_original_node"] != true {
							t.Error("wrong or unguarded target")
						}
						sc = navFixture(9, "订单列表")
					}
				}
				return map[string]any{"outcome": outcomeSent, "package": "com.example.shop", "screen": sc}
			})
			ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
			blocks, _ := callToolFull(t, app, ctx, "phone_agent", map[string]any{"goal": "查看我的订单", "app": "com.example.shop"})
			res := firstTextJSON(t, blocks)
			stats, _ := res["execution_timing"].(map[string]any)
			want := int32(1)
			if mode == "enforce" {
				want = 2
			}
			if clicks.Load() != want || models.Load() != 2 || (stats["order_candidates"] == float64(1)) != (mode != "off") {
				t.Fatalf("%s: clicks=%d models=%d stats=%v status=%v", mode, clicks.Load(), models.Load(), stats, res["status"])
			}
		})
	}
}
