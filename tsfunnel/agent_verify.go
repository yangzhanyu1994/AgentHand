package main

import (
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"math"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	agentMaxSessions = 16
	agentSessionTTL  = 30 * time.Minute
)

var (
	treeLineNodeRe   = regexp.MustCompile(`^\[(\d+)\]\s+(\S+)(.*)$`)
	treeBoundsRe     = regexp.MustCompile(`\[(\d+),(\d+),(\d+),(\d+)\]\s*$`)
	treeResIDRe      = regexp.MustCompile(`#(\S+)`)
	treeDescRe       = regexp.MustCompile(`desc="([^"]*)"`)
	treeHintRe       = regexp.MustCompile(`hint="([^"]*)"`)
	priceNumberRe    = regexp.MustCompile(`(?:(?:¥|￥)\s*|\b)(\d+(?:\.\d{1,2})?)(?:\s*元)?`)
	specUnitRe       = regexp.MustCompile(`(?i)(\d+(?:\.\d+)?)\s*(kg|g|克|千克|斤|两|ml|l|升|毫升|个|只|份|盒|袋|瓶|罐|条|块|片|支|颗|寸|英寸)`)
	quantityTokenRe  = regexp.MustCompile(`^(?:x|×)?\s*(\d{1,2})\s*(?:份|件|个|袋|盒|瓶)?$`)
	quantityInlineRe = regexp.MustCompile(`(?i)(?:[x×]\s*(\d{1,2})|(?:共|数量[:：]?)\s*(\d{1,2})\s*(?:份|件|袋|盒|个|瓶)?|[-－−]\s*\|\s*(\d{1,2})\s*\|\s*[+＋])`)
)

// treeNode 是对紧凑屏幕树单行文本的结构化解析，用于通用目标绑定与最小面积按钮定位。
type treeNode struct {
	ID         int
	Class      string
	Text       string
	Desc       string
	Hint       string
	ResID      string
	Clickable  bool
	Editable   bool
	Scrollable bool
	Checkable  bool
	Checked    bool
	HasBounds  bool
	Bounds     [4]int // left, top, right, bottom
	RawLine    string
}

func (n treeNode) width() int {
	if !n.HasBounds || n.Bounds[2] <= n.Bounds[0] {
		return 0
	}
	return n.Bounds[2] - n.Bounds[0]
}

func (n treeNode) height() int {
	if !n.HasBounds || n.Bounds[3] <= n.Bounds[1] {
		return 0
	}
	return n.Bounds[3] - n.Bounds[1]
}

func (n treeNode) area() int {
	return n.width() * n.height()
}

func (n treeNode) centerY() int {
	return (n.Bounds[1] + n.Bounds[3]) / 2
}

func (n treeNode) centerX() int {
	return (n.Bounds[0] + n.Bounds[2]) / 2
}

func (n treeNode) label() string {
	var parts []string
	if n.Text != "" {
		parts = append(parts, n.Text)
	}
	if n.Desc != "" && n.Desc != n.Text {
		parts = append(parts, n.Desc)
	}
	if n.Hint != "" && n.Hint != n.Text && n.Hint != n.Desc {
		parts = append(parts, n.Hint)
	}
	return strings.Join(parts, " | ")
}

func (n treeNode) contains(other treeNode) bool {
	if !n.HasBounds || !other.HasBounds {
		return false
	}
	const tol = 8
	return n.Bounds[0] <= other.Bounds[0]+tol &&
		n.Bounds[1] <= other.Bounds[1]+tol &&
		n.Bounds[2] >= other.Bounds[2]-tol &&
		n.Bounds[3] >= other.Bounds[3]-tol
}

// detectUnreadableEmptyScreen 判断当前屏幕是否为无障碍不可读空容器页（如淘宝 Weex 购物车、Flutter/Canvas/空 WebView）。
func detectUnreadableEmptyScreen(sc map[string]any) (unreadable bool, detail string) {
	if sc == nil {
		return true, "当前屏幕无可用无障碍树"
	}
	tree := strings.TrimSpace(screenTreeText(sc))
	nodes := parseTreeNodes(tree)
	if len(nodes) == 0 {
		return true, "当前屏幕无障碍树为空（0 个节点），疑似自绘/Weex/WebView 页面"
	}
	textNodes := 0
	var ids []string
	seenID := map[string]bool{}
	for _, n := range nodes {
		if strings.TrimSpace(n.Text) != "" || strings.TrimSpace(n.Desc) != "" || strings.TrimSpace(n.Hint) != "" || n.Editable {
			textNodes++
		}
		if n.ResID != "" {
			short := n.ResID
			if idx := strings.LastIndex(short, "/"); idx >= 0 && idx+1 < len(short) {
				short = short[idx+1:]
			}
			if !seenID[short] && len(ids) < 3 {
				seenID[short] = true
				ids = append(ids, short)
			}
		}
	}
	if textNodes == 0 {
		if len(ids) > 0 {
			return true, fmt.Sprintf("无障碍树仅含 %d 个无文字空壳节点（%s），疑似 Weex/WebView/Canvas 自绘页", len(nodes), strings.Join(ids, ", "))
		}
		return true, fmt.Sprintf("无障碍树仅含 %d 个无文字空壳节点，疑似 Weex/WebView/Canvas 自绘页", len(nodes))
	}
	return false, ""
}

// visionShot 缓存单张带网格的屏幕截图及其像素映射信息，供视觉兜底循环与 MCP 响应复用。
type visionShot struct {
	Base64   string
	MIME     string
	ID       string
	Width    int
	Height   int
	GridStep int
	Hash     string
	ScreenFP string
	Image    map[string]any
	Meta     map[string]any
}

// parseVisionShot 解析 phone_screenshot 返回的原始 JSON，生成带内容哈希的 visionShot。
func parseVisionShot(raw json.RawMessage, screenFP string) *visionShot {
	img, meta := screenshotContent(raw)
	if img == nil {
		return nil
	}
	data, _ := img["data"].(string)
	if data == "" {
		return nil
	}
	mime, _ := img["mimeType"].(string)
	if mime == "" {
		mime = "image/jpeg"
	}
	if agentVisionPolicy == "enforce" {
		var freshness struct {
			Stale bool `json:"stale_frame"`
		}
		if json.Unmarshal(raw, &freshness) == nil && freshness.Stale {
			meta["stale_frame"] = true
		}
	}
	id, _ := meta["screenshot_id"].(string)
	w, _ := asInt64(meta["image_width"])
	h, _ := asInt64(meta["image_height"])
	gs, _ := asInt64(meta["grid_step"])
	sum := sha256.Sum256([]byte(data))
	return &visionShot{
		Base64:   data,
		MIME:     mime,
		ID:       id,
		Width:    int(w),
		Height:   int(h),
		GridStep: int(gs),
		Hash:     hex.EncodeToString(sum[:])[:16],
		ScreenFP: screenFP,
		Image:    img,
		Meta:     meta,
	}
}

// isVisionUnsupportedError 判断模型返回的 HTTP 错误是否明确表明不支持多模态图片输入。
func isVisionUnsupportedError(statusCode int, err error) bool {
	if err == nil || (statusCode != 400 && statusCode != 415 && statusCode != 422) {
		return false
	}
	msg := strings.ToLower(err.Error())
	for _, kw := range []string{
		"image_url", "multimodal", "vision", "unknown variant",
		"does not support image", "not support image", "unsupported content",
		"invalid content", "expected a string", "must be a string",
		"image input", "not a multimodal", "does not support vision",
	} {
		if strings.Contains(msg, kw) {
			return true
		}
	}
	return false
}

// visionCoordBucket 将视觉点击坐标按 48px 网格分桶，合并同一按钮/标签附近的微小像素抖动。
func visionCoordBucket(x, y int) string {
	if x < 0 {
		x = 0
	}
	if y < 0 {
		y = 0
	}
	return fmt.Sprintf("%d,%d", x/48, y/48)
}

// detectVisionCoordLoop 检测视觉坐标点击是否陷入同区域连点或 ABAB 标签乒乓死循环。
func detectVisionCoordLoop(recentBuckets []string, nextBucket string) (bool, string) {
	if nextBucket == "" {
		return false, ""
	}
	n := len(recentBuckets)
	if n >= 2 && recentBuckets[n-1] == nextBucket && recentBuckets[n-2] == nextBucket {
		return true, "视觉模式连续在同一坐标区域点击且无实质推进，已拦截重复点击；请改点列表卡片正文、滚动页面、按 back 返回，或输出 need_user"
	}
	if n >= 3 && recentBuckets[n-1] != recentBuckets[n-2] && recentBuckets[n-1] == recentBuckets[n-3] && nextBucket == recentBuckets[n-2] {
		return true, "视觉模式检测到在同一组坐标区域之间来回切换（疑似在两个标签/按钮间死循环），已拦截；请立即改点下方列表条目进入详情页、向下滚动页面，或输出 need_user"
	}
	if n >= 4 {
		distinct := map[string]int{nextBucket: 1}
		for _, b := range recentBuckets[n-4:] {
			distinct[b]++
		}
		if len(distinct) <= 2 && distinct[nextBucket] >= 3 {
			return true, "视觉模式近期点击局限于同一组坐标区域且反复未推进，已拦截；请立即改点其他条目、滚动页面、按 back 返回，或输出 need_user"
		}
	}
	return false, ""
}

// isIncompleteDoneResult 检测模型输出的 done 结果是否包含「未获取到/未能读取」等缺失态，避免误报成功。
func isIncompleteDoneResult(summary string, items []any) (bool, string) {
	incompleteKeywords := []string{
		"未获取到", "未能获取", "未读取到", "未能读取", "未能读到",
		"没读到", "没有读到", "无法获取", "无法读取",
		"未能查到", "未查到", "暂未查到", "获取失败", "读取失败",
		"未能打开", "未能进入", "未能查看", "未能完成",
	}
	for _, raw := range items {
		m, ok := raw.(map[string]any)
		if !ok || m == nil {
			continue
		}
		if st, ok := m["status"].(string); ok {
			trimmed := strings.TrimSpace(st)
			low := strings.ToLower(trimmed)
			if trimmed == "未找到" || trimmed == "未知" || low == "unknown" || low == "not found" {
				return true, "返回结果条目中存在「未获取到/未知」等缺失状态，不能标记为 done"
			}
			for _, kw := range incompleteKeywords {
				if strings.Contains(trimmed, kw) {
					return true, "返回结果条目中存在「未获取到/未知」等缺失状态，不能标记为 done"
				}
			}
		}
		for _, field := range []string{"title", "summary", "eta"} {
			if val, ok := m[field].(string); ok {
				for _, kw := range incompleteKeywords {
					if strings.Contains(val, kw) {
						return true, "返回结果条目中存在「未获取到/未知」等缺失状态，不能标记为 done"
					}
				}
			}
		}
	}
	for _, kw := range append(incompleteKeywords, "未找到目标", "没找到订单", "未找到相关") {
		if strings.Contains(summary, kw) {
			return true, "摘要表明尚未获取到目标关键信息，已降级为 partial"
		}
	}
	return false, ""
}

// parseTreeNodes 将紧凑屏幕树解析为节点列表。
func parseTreeNodes(treeText string) []treeNode {
	if strings.TrimSpace(treeText) == "" {
		return nil
	}
	var out []treeNode
	for _, raw := range strings.Split(treeText, "\n") {
		line := strings.TrimSpace(raw)
		if !strings.HasPrefix(line, "[") {
			continue
		}
		m := treeLineNodeRe.FindStringSubmatch(line)
		if len(m) != 4 {
			continue
		}
		id, err := strconv.Atoi(m[1])
		if err != nil {
			continue
		}
		rest := m[3]
		node := treeNode{
			ID:      id,
			Class:   m[2],
			RawLine: line,
		}
		if bm := treeBoundsRe.FindStringSubmatch(rest); len(bm) == 5 {
			l, _ := strconv.Atoi(bm[1])
			t, _ := strconv.Atoi(bm[2])
			r, _ := strconv.Atoi(bm[3])
			b, _ := strconv.Atoi(bm[4])
			node.Bounds = [4]int{l, t, r, b}
			node.HasBounds = true
			rest = strings.TrimSpace(rest[:len(rest)-len(bm[0])])
		}
		if dm := treeDescRe.FindStringSubmatch(rest); len(dm) == 2 {
			node.Desc = strings.TrimSpace(dm[1])
			rest = strings.Replace(rest, dm[0], "", 1)
		}
		if hm := treeHintRe.FindStringSubmatch(rest); len(hm) == 2 {
			node.Hint = strings.TrimSpace(hm[1])
			rest = strings.Replace(rest, hm[0], "", 1)
		}
		if qm := agentQuotedText.FindStringSubmatch(rest); len(qm) == 2 {
			node.Text = strings.TrimSpace(qm[1])
			rest = strings.Replace(rest, qm[0], "", 1)
		}
		if rm := treeResIDRe.FindStringSubmatch(rest); len(rm) == 2 {
			node.ResID = rm[1]
			rest = strings.Replace(rest, rm[0], "", 1)
		}
		for _, tok := range strings.Fields(rest) {
			switch strings.ToLower(tok) {
			case "click", "clickable":
				node.Clickable = true
			case "edit", "editable":
				node.Editable = true
			case "scroll", "scrollable":
				node.Scrollable = true
			case "check", "checkable":
				node.Checkable = true
			case "checked":
				node.Checked = true
				node.Checkable = true
			}
		}
		if strings.Contains(strings.ToLower(node.Class), "edittext") {
			node.Editable = true
		}
		out = append(out, node)
	}
	return out
}

func findTreeNodeByID(nodes []treeNode, id int) (treeNode, bool) {
	for _, n := range nodes {
		if n.ID == id {
			return n, true
		}
	}
	return treeNode{}, false
}

// findCardRegionForNode 基于坐标找到包裹 target 的最小合理卡片容器；若 target 自身即为卡片容器则直接返回自身边界。
func findCardRegionForNode(nodes []treeNode, target treeNode) [4]int {
	return findCardRegionWithAnchor(nodes, target, false)
}

// findCardRegionForTitle 以商品标题节点为顶部锚点查找所属单张商品卡片：
// 无显式单卡容器时只略向上留 32px 并向下延伸 220px，防止把上一行其他商品的文字/价格/数量吞进来。
func findCardRegionForTitle(nodes []treeNode, titleNode treeNode) [4]int {
	return findCardRegionWithAnchor(nodes, titleNode, true)
}

func findCardRegionWithAnchor(nodes []treeNode, target treeNode, isTitleAnchor bool) [4]int {
	if !target.HasBounds {
		return [4]int{0, 0, 10000, 10000}
	}
	maxCardH := 620
	if isTitleAnchor {
		maxCardH = 540
	}
	if target.width() >= 400 && target.height() >= 120 && target.height() <= maxCardH {
		for _, n := range nodes {
			if n.ID != target.ID && n.HasBounds && target.contains(n) && n.area() < target.area() {
				if len(extractAllPrices(collectCardText(nodes, target.Bounds))) < 3 {
					return target.Bounds
				}
				break
			}
		}
	}
	var (
		best    treeNode
		hasBest bool
	)
	for _, n := range nodes {
		if n.ID == target.ID || !n.HasBounds {
			continue
		}
		// 单张卡片容器高度通常在 [60, maxCardH] 像素之间，跳过覆盖多个商品的大分组容器
		h := n.height()
		w := n.width()
		if h < 60 || h > maxCardH || w < target.width()+40 {
			continue
		}
		if !n.contains(target) {
			continue
		}
		if !hasBest || n.area() < best.area() {
			// 多商品大分组容器通常包含 >=3 组独立价格，跳过以免把相邻商品混成同一张卡片
			if len(extractAllPrices(collectCardText(nodes, n.Bounds))) >= 3 {
				continue
			}
			best = n
			hasBest = true
		}
	}
	if hasBest {
		return best.Bounds
	}
	if isTitleAnchor {
		// 商品标题位于卡片顶部：向上仅留 32px 容错（避免吞掉上一行商品），向下覆盖价格与数量控件
		top := target.Bounds[1] - 32
		if top < 0 {
			top = 0
		}
		bottom := target.Bounds[3] + 220
		return [4]int{0, top, 10000, bottom}
	}
	// 按钮锚点（常位于卡片右下角）：向上 180px 找标题、向下 100px
	top := target.Bounds[1] - 180
	if top < 0 {
		top = 0
	}
	bottom := target.Bounds[3] + 100
	return [4]int{0, top, 10000, bottom}
}

// collectCardText 聚合同一卡片区域内所有带文本节点，用于目标绑定与价格/规格校验。
func collectCardText(nodes []treeNode, region [4]int) string {
	var parts []string
	seen := map[string]bool{}
	for _, n := range nodes {
		if !n.HasBounds {
			continue
		}
		cy := n.centerY()
		cx := n.centerX()
		if cy < region[1]-8 || cy > region[3]+8 || cx < region[0]-8 || cx > region[2]+8 {
			continue
		}
		// 跳过整屏或明显比卡片大得多的祖先节点，避免把其他商品文案混进来
		if n.height() > (region[3]-region[1])+80 {
			continue
		}
		lbl := strings.TrimSpace(n.label())
		if lbl == "" || seen[lbl] {
			continue
		}
		seen[lbl] = true
		parts = append(parts, lbl)
	}
	return strings.Join(parts, " | ")
}

// targetConstraint 描述写操作的目标约束（名称/规格/价格/数量）。
type targetConstraint struct {
	Name     string `json:"name,omitempty"`
	Spec     string `json:"spec,omitempty"`
	Price    string `json:"price,omitempty"`
	Quantity int    `json:"quantity,omitempty"`
}

func (c targetConstraint) empty() bool {
	return strings.TrimSpace(c.Name) == "" && strings.TrimSpace(c.Spec) == "" && strings.TrimSpace(c.Price) == ""
}

func (c targetConstraint) key() string {
	parts := []string{normalizeMatchText(c.Name)}
	if s := normalizeSpecText(c.Spec); s != "" {
		parts = append(parts, s)
	}
	if p, ok := parsePriceValue(c.Price); ok {
		parts = append(parts, fmt.Sprintf("%.2f", p))
	}
	return strings.Join(parts, "|")
}

func (c targetConstraint) display() string {
	var parts []string
	if strings.TrimSpace(c.Name) != "" {
		parts = append(parts, strings.TrimSpace(c.Name))
	}
	if strings.TrimSpace(c.Spec) != "" {
		parts = append(parts, strings.TrimSpace(c.Spec))
	}
	if strings.TrimSpace(c.Price) != "" {
		parts = append(parts, "¥"+strings.TrimLeft(strings.TrimSpace(c.Price), "¥￥"))
	}
	if c.Quantity > 0 {
		parts = append(parts, fmt.Sprintf("x%d", c.Quantity))
	}
	return strings.Join(parts, " ")
}

func normalizeMatchText(s string) string {
	s = strings.ToLower(strings.TrimSpace(s))
	repl := strings.NewReplacer(" ", "", "\t", "", "\n", "", "¥", "", "￥", "", "（", "(", "）", ")", "，", ",", "。", ".")
	return repl.Replace(s)
}

type parsedSpec struct {
	value float64
	unit  string // 归一化后的维度单位：g / ml / count / raw
	raw   string
}

func parseSpecs(text string) []parsedSpec {
	matches := specUnitRe.FindAllStringSubmatch(text, -1)
	var out []parsedSpec
	for _, m := range matches {
		if len(m) != 3 {
			continue
		}
		v, err := strconv.ParseFloat(m[1], 64)
		if err != nil || v <= 0 {
			continue
		}
		u := strings.ToLower(m[2])
		dim := u
		switch u {
		case "kg", "千克":
			v *= 1000
			dim = "g"
		case "斤":
			v *= 500
			dim = "g"
		case "两":
			v *= 50
			dim = "g"
		case "g", "克":
			dim = "g"
		case "l", "升":
			v *= 1000
			dim = "ml"
		case "ml", "毫升":
			dim = "ml"
		}
		out = append(out, parsedSpec{value: v, unit: dim, raw: m[0]})
	}
	return out
}

func normalizeSpecText(s string) string {
	specs := parseSpecs(s)
	if len(specs) == 0 {
		return normalizeMatchText(s)
	}
	return fmt.Sprintf("%.0f%s", specs[0].value, specs[0].unit)
}

func parsePriceValue(s string) (float64, bool) {
	s = strings.TrimSpace(s)
	if s == "" {
		return 0, false
	}
	m := priceNumberRe.FindStringSubmatch(s)
	if len(m) < 2 {
		return 0, false
	}
	v, err := strconv.ParseFloat(m[1], 64)
	if err != nil || v <= 0 {
		return 0, false
	}
	return v, true
}

func extractAllPrices(text string) []float64 {
	var out []float64
	idxs := priceNumberRe.FindAllStringSubmatchIndex(text, -1)
	for _, loc := range idxs {
		if len(loc) < 4 || loc[2] < 0 || loc[3] < 0 {
			continue
		}
		full := text[loc[0]:loc[1]]
		numStr := text[loc[2]:loc[3]]
		// 跳过紧挨着单位（如 500g / 1kg / 10.1英寸 / 2.4G）的非价格数字，优先识别带 ¥/￥/元 或纯小数价格
		if !strings.ContainsAny(full, "¥￥元.") {
			continue
		}
		if !strings.ContainsAny(full, "¥￥元") {
			// 纯小数（无货币符号）紧接屏幕尺寸/容量/频段/版本单位时绝不是价格
			rest := strings.TrimSpace(text[loc[1]:])
			if hasNonPriceUnitPrefix(rest) {
				continue
			}
		}
		if v, err := strconv.ParseFloat(numStr, 64); err == nil && v > 0 {
			out = append(out, v)
		}
	}
	return out
}

func hasNonPriceUnitPrefix(rest string) bool {
	if rest == "" {
		return false
	}
	low := strings.ToLower(rest)
	for _, u := range []string{
		"英寸", "寸", "厘米", "毫米", "cm", "mm", "gb", "mb", "tb", "g", "kg", "ml", "l",
		"mah", "hz", "w", "v", "折", "分", "星", "倍", "人", "万", "年", "月", "日", "天",
	} {
		if strings.HasPrefix(low, u) {
			return true
		}
	}
	return false
}

// extractTreePrices 从无障碍树节点文案中提取真实价格：
// 1. 仅读取节点文本/描述（不误读 [node_id] 与 [l,t,r,b] 坐标）；
// 2. 自动合并淘宝/京东把 "¥"/"￥" 与数字 "499"（以及 ".00"）拆在相邻节点中的价格写法。
func extractTreePrices(tree string) []float64 {
	nodes := parseTreeNodes(tree)
	if len(nodes) == 0 {
		return extractAllPrices(tree)
	}
	var out []float64
	seen := map[float64]bool{}
	add := func(v float64) {
		if v > 0 && !seen[v] {
			seen[v] = true
			out = append(out, v)
		}
	}
	for i := 0; i < len(nodes); i++ {
		lbl := strings.TrimSpace(nodes[i].label())
		if lbl == "" {
			continue
		}
		// 相邻拆分价格：前一个节点仅为货币符号 "¥"/"￥"（或以 ¥/￥ 结尾），后一个节点以数字开头
		if (lbl == "¥" || lbl == "￥" || strings.HasSuffix(lbl, "¥") || strings.HasSuffix(lbl, "￥")) && i+1 < len(nodes) {
			nextLbl := strings.TrimSpace(nodes[i+1].label())
			combined := "¥" + nextLbl
			if i+2 < len(nodes) {
				n2 := strings.TrimSpace(nodes[i+2].label())
				if strings.HasPrefix(n2, ".") && len(n2) <= 4 {
					combined += n2
				}
			}
			for _, p := range extractAllPrices(combined) {
				add(p)
			}
		}
		for _, p := range extractAllPrices(lbl) {
			add(p)
		}
	}
	return out
}

// matchNameInSingleSegment 在单个 UI 文本片段内判断名称匹配：支持完整子串、多词分词与有序紧凑中文插字容错，绝不跨商品片段凑字。
func matchNameInSingleSegment(normSeg, name string) bool {
	if normSeg == "" {
		return false
	}
	normName := normalizeMatchText(name)
	if normName == "" {
		return true
	}
	if strings.Contains(normSeg, normName) {
		return true
	}
	// 单段超过 90 字符且包含多组价格时，通常是横向换购/多商品合并容器，禁止走散字容错匹配
	if len([]rune(normSeg)) > 90 && len(extractAllPrices(normSeg)) >= 2 {
		return false
	}
	tokens := splitNameTokens(name)
	if len(tokens) > 1 {
		hit := 0
		for _, tok := range tokens {
			if strings.Contains(normSeg, tok) {
				hit++
			}
		}
		if float64(hit)/float64(len(tokens)) >= 0.75 {
			return true
		}
		// 容忍模型附带短品牌前缀（如「盒马 白菜猪肉水饺」），用核心长商品名（>=4 汉字）执行有序紧凑前缀匹配
		for _, tok := range tokens {
			if countCJKRunes(tok) >= 4 && matchCompactOrderedCJK(normSeg, tok) {
				return true
			}
		}
	}
	return matchCompactOrderedCJK(normSeg, normName)
}

func countCJKRunes(s string) int {
	n := 0
	for _, r := range []rune(s) {
		if r >= 0x4e00 && r <= 0x9fff {
			n++
		}
	}
	return n
}

// matchCompactOrderedCJK 中文插字容错：要求头部核心区分字全中，且命中字符在片段内按原顺序紧凑出现（防止长文案跨商品凑散字）。
func matchCompactOrderedCJK(normSeg, normName string) bool {
	var cjk []rune
	for _, r := range []rune(normName) {
		if r >= 0x4e00 && r <= 0x9fff {
			cjk = append(cjk, r)
		}
	}
	if len(cjk) < 3 {
		return false
	}
	segRunes := []rune(normSeg)
	// 从片段中尝试以首字（或 len>=4 时的前两字）为锚点做顺序紧凑子序列扫描
	for start := 0; start < len(segRunes); start++ {
		if segRunes[start] != cjk[0] {
			continue
		}
		pos := start + 1
		hit := 1
		secondHit := len(cjk) < 4
		lastPos := start
		for ci := 1; ci < len(cjk); ci++ {
			wantR := cjk[ci]
			foundAt := -1
			// 单字间最多跳过 6 个插入修饰字（如「鲜」「手工」「大」「有机」），绝不跨整条换购栏搜散字
			limit := pos + 7
			if limit > len(segRunes) {
				limit = len(segRunes)
			}
			for j := pos; j < limit; j++ {
				if segRunes[j] == wantR {
					foundAt = j
					break
				}
			}
			if foundAt >= 0 {
				hit++
				if ci == 1 {
					secondHit = true
				}
				lastPos = foundAt
				pos = foundAt + 1
			}
		}
		if secondHit && float64(hit)/float64(len(cjk)) >= 0.75 && (lastPos-start) <= len(cjk)*2+4 {
			return true
		}
	}
	return false
}

// nameMatchesText 按 "|" 拆分为独立节点片段逐段匹配，彻底避免多商品换购区跨段拼字产生假匹配。
func nameMatchesText(normCard, name string) bool {
	if strings.TrimSpace(name) == "" {
		return true
	}
	for _, seg := range strings.Split(normCard, "|") {
		if matchNameInSingleSegment(strings.TrimSpace(seg), name) {
			return true
		}
	}
	return false
}

// stripButtonRoleSuffix 剥离 Android TalkBack / 国内购物 App 常见的无障碍角色后缀（如「减少，按钮」「加购，按钮」）。
func stripButtonRoleSuffix(s string) string {
	t := strings.ToLower(strings.TrimSpace(s))
	for _, suf := range []string{"，按钮", ",按钮", "、按钮", " 按钮", "按钮", ", button", " button"} {
		if strings.HasSuffix(t, suf) {
			t = strings.TrimSpace(strings.TrimSuffix(t, suf))
		}
	}
	return t
}

// isPromoOrUpsellCard 判断卡片/条目是否属于换购、凑单或推荐加购区（非购物车已加购商品明细）。
func isPromoOrUpsellCard(text string) bool {
	if strings.TrimSpace(text) == "" {
		return false
	}
	// 出现 3 个及以上独立价格的条目通常是横向换购/推荐拼栏，绝非单条购物车商品
	if len(extractAllPrices(text)) >= 3 {
		return true
	}
	low := strings.ToLower(text)
	for _, kw := range []string{"换购", "猜你喜欢", "大家都在买", "加购，按钮", "加购,按钮", "加入购物车"} {
		if strings.Contains(low, kw) {
			return true
		}
	}
	for _, seg := range strings.Split(text, "|") {
		if stripButtonRoleSuffix(seg) == "加购" {
			return true
		}
	}
	return false
}

var skuContextKeywords = []string{
	"款式", "颜色分类", "颜色", "规格", "尺码", "尺寸", "套餐", "版本", "内存", "容量", "型号", "已选", "请选择", "购买数量", "库存", "数量",
}

var skuConfirmLabels = []string{
	"确定", "确认", "确定加入购物车", "确认加入购物车", "确认加购", "立即加购", "选好了",
}

// isSkuConfirmLabel 判断按钮文本是否属于 SKU 规格弹窗的确认提交按钮。
func isSkuConfirmLabel(raw string) bool {
	t := stripButtonRoleSuffix(raw)
	for _, l := range skuConfirmLabels {
		if t == l {
			return true
		}
	}
	return false
}

// hasSkuContext 判断屏幕文本是否包含商品规格选择语境关键词。
func hasSkuContext(tree string) bool {
	for _, kw := range skuContextKeywords {
		if strings.Contains(tree, kw) {
			return true
		}
	}
	return false
}

// isSendMessageButton 判断节点是否为聊天/私信页面的发送按钮（用于幂等账本防重复发送）。
func isSendMessageButton(n treeNode) bool {
	if !n.Clickable || (n.width() > 600 && n.height() > 260) {
		return false
	}
	for _, raw := range []string{n.Text, n.Desc} {
		t := strings.ToLower(stripButtonRoleSuffix(raw))
		switch t {
		case "发送", "发送消息", "确认发送", "send", "send message", "send dm":
			return true
		}
		if strings.HasPrefix(t, "send to ") || strings.HasPrefix(t, "send message to ") ||
			strings.HasPrefix(t, "发送给") || strings.HasPrefix(t, "发给") {
			return true
		}
	}
	rid := strings.ToLower(n.ResID)
	for _, kw := range []string{
		"send_btn", "btn_send", "send_button", "chat_send", "dm_send", "composer_send", "msg_send", "ib_send", "iv_send",
	} {
		if strings.Contains(rid, kw) {
			return true
		}
	}
	return false
}

// goalRequestsSendMessage 判断任务目标是否明确要求发送消息/私信，同时排除仅要求起草/存草稿/不发送的任务。
func goalRequestsSendMessage(goal string) bool {
	low := strings.ToLower(strings.TrimSpace(goal))
	if low == "" {
		return false
	}
	for _, neg := range []string{
		"不要发送", "别发送", "先不发", "先别发", "不发送", "仅起草", "只起草", "起草草稿", "写草稿", "存草稿", "保存草稿", "只输入",
		"draft only", "do not send", "don't send", "without sending", "just draft", "only draft", "save draft",
	} {
		if strings.Contains(low, neg) {
			return false
		}
	}
	for _, kw := range []string{
		"发私信", "发消息", "发送私信", "发送消息", "发一条", "发给", "回复私信", "回复消息",
		"send a message", "send message", "send dm", "send a dm", "message to ", "dm to ",
	} {
		if strings.Contains(low, kw) {
			return true
		}
	}
	return false
}

// summaryClaimsMessageSent 判断模型在 done 摘要中是否声称已发送消息。
func summaryClaimsMessageSent(summary string) bool {
	low := strings.ToLower(strings.TrimSpace(summary))
	if low == "" {
		return false
	}
	for _, neg := range []string{"未发送", "尚未发送", "没有发送", "仅起草", "草稿", "not sent", "unsent", "draft"} {
		if strings.Contains(low, neg) {
			return false
		}
	}
	for _, kw := range []string{"已发送", "发送成功", "已发私信", "已发消息", "sent the message", "message sent", "dm sent", "has been sent"} {
		if strings.Contains(low, kw) {
			return true
		}
	}
	return false
}

// extractEditableDraftText 读取当前屏幕输入框内的非空草稿文本（排除占位符 hint）。
func extractEditableDraftText(tree string) string {
	for _, n := range parseTreeNodes(tree) {
		if !n.Editable {
			continue
		}
		txt := strings.TrimSpace(n.Text)
		if txt != "" && txt != strings.TrimSpace(n.Hint) {
			return txt
		}
	}
	return ""
}

// extractChatContextKey 提取当前会话的稳定标识（包名 + 顶部会话标题），用于跨页面/跨联系人隔离发送幂等账本。
func extractChatContextKey(pkg, tree string) string {
	normPkg := strings.ToLower(strings.TrimSpace(pkg))
	header := ""
	for _, n := range parseTreeNodes(tree) {
		if n.Editable || (n.HasBounds && (n.Bounds[1] < 0 || n.Bounds[1] >= 420)) {
			continue
		}
		raw := strings.TrimSpace(firstNonEmpty(n.Text, n.Desc))
		if raw == "" || raw == strings.TrimSpace(n.Hint) {
			continue
		}
		low := strings.ToLower(stripButtonRoleSuffix(raw))
		switch low {
		case "", "返回", "back", "搜索", "search", "更多", "more", "菜单", "menu", "通话", "call", "视频", "语音", "发送", "send", "详情", "info", "设置":
			continue
		}
		runes := []rune(raw)
		if len(runes) < 1 || len(runes) > 30 {
			continue
		}
		if strings.Contains(raw, ":") && len(runes) <= 6 {
			continue
		}
		header = normalizeMatchText(raw)
		if header != "" {
			break
		}
	}
	if header == "" {
		header = "chat"
	}
	return normPkg + "|" + header
}

// sendMessageLedgerKey 生成「会话 + 规范化消息文本」的唯一幂等键。
func sendMessageLedgerKey(pkg, tree, msgText string) string {
	normMsg := normalizeMatchText(msgText)
	if normMsg == "" {
		return ""
	}
	return "send|" + extractChatContextKey(pkg, tree) + "|" + normMsg
}

// normSelectorText 与 Android 端 Selector.norm 对齐：折叠连续空白、去首尾空白并转小写。
func normSelectorText(s string) string {
	return strings.ToLower(strings.Join(strings.Fields(s), " "))
}

// selectorResIDMatches 与 Android 端 Selector.resIdMatches 对齐：支持完整 res_id 与短名。
func selectorResIDMatches(nodeResID, wantRes string) bool {
	if wantRes == "" {
		return true
	}
	rid := strings.ToLower(strings.TrimSpace(nodeResID))
	if rid == "" {
		return false
	}
	w := strings.ToLower(strings.TrimSpace(wantRes))
	if rid == w {
		return true
	}
	if idx := strings.LastIndex(rid, "/"); idx >= 0 && rid[idx+1:] == w {
		return true
	}
	if idx := strings.LastIndex(rid, ":id/"); idx >= 0 && rid[idx+4:] == w {
		return true
	}
	return false
}

// matchClickSelectorQuality 与 Android Selector.match 对齐：
// - text 同时匹配 node.Text 与 node.Desc（EXACT=2 优先于子串 PARTIAL=1）；
// - desc 匹配 node.Desc（EXACT=2 优先于子串 PARTIAL=1）；
// - res_id 匹配完整或短资源 ID。
func matchClickSelectorQuality(n treeNode, wantText, wantDesc, wantRes string) int {
	if wantRes != "" && !selectorResIDMatches(n.ResID, wantRes) {
		return 0
	}
	nt := normSelectorText(n.Text)
	nd := normSelectorText(n.Desc)
	quality := 2
	if wantText != "" {
		wt := normSelectorText(wantText)
		if nt == wt || nd == wt {
			// exact
		} else if strings.Contains(nt, wt) || strings.Contains(nd, wt) {
			quality = 1
		} else {
			return 0
		}
	}
	if wantDesc != "" {
		wd := normSelectorText(wantDesc)
		if nd == wd {
			// exact
		} else if strings.Contains(nd, wd) {
			quality = 1
		} else {
			return 0
		}
	}
	return quality
}

// resolveClickSelectorNode 在当前无障碍树中按与 Android Selector 一致的语义与优先级（EXACT > PARTIAL）匹配点击目标。
// 返回 (唯一命中的节点, 是否唯一命中, 是否匹配到多个候选存在歧义)。
func resolveClickSelectorNode(nodes []treeNode, text, desc, resID string) (treeNode, bool, bool) {
	wantText := strings.TrimSpace(text)
	wantDesc := strings.TrimSpace(desc)
	wantRes := strings.TrimSpace(resID)
	if wantText == "" && wantDesc == "" && wantRes == "" {
		return treeNode{}, false, false
	}
	var exactMatches, partialMatches []treeNode
	for _, n := range nodes {
		q := matchClickSelectorQuality(n, wantText, wantDesc, wantRes)
		if q == 2 {
			exactMatches = append(exactMatches, n)
		} else if q == 1 {
			partialMatches = append(partialMatches, n)
		}
	}
	matches := exactMatches
	if len(matches) == 0 {
		matches = partialMatches
	}
	if len(matches) == 1 {
		return matches[0], true, false
	}
	if len(matches) > 1 {
		var clickable []treeNode
		for _, m := range matches {
			if m.Clickable {
				clickable = append(clickable, m)
			}
		}
		if len(clickable) == 1 {
			return clickable[0], true, false
		}
		return treeNode{}, false, true
	}
	return treeNode{}, false, false
}

// isComposerTextCleared 严格判断聊天输入框当前值是否已清空（空白或等于占位符 hint），
// 绝不把换稿、残留草稿或无关正文误判为已清空。
func isComposerTextCleared(n treeNode) bool {
	cur := strings.TrimSpace(strings.Trim(n.Text, "\u200b\u200c\u200d\ufeff"))
	if cur == "" {
		return true
	}
	hint := strings.TrimSpace(n.Hint)
	if hint != "" && strings.EqualFold(cur, hint) {
		return true
	}
	return false
}

// matchSameComposerNode 按身份特征（ResID、ID、Class 与 Bounds）在操作后树中定位原聊天输入框，避免将节点丢失或无关输入框误认为原输入框。
func matchSameComposerNode(beforeComposer treeNode, afterNodes []treeNode) (treeNode, bool) {
	var cands []treeNode
	for _, n := range afterNodes {
		if n.Editable && !isSearchInputNode(n) {
			cands = append(cands, n)
		}
	}
	if len(cands) == 0 {
		return treeNode{}, false
	}
	// 1. 优先按非空 ResID 匹配
	if beforeComposer.ResID != "" {
		var byRes []treeNode
		for _, n := range cands {
			if strings.EqualFold(strings.TrimSpace(n.ResID), strings.TrimSpace(beforeComposer.ResID)) {
				byRes = append(byRes, n)
			}
		}
		if len(byRes) == 1 {
			return byRes[0], true
		}
		if len(byRes) > 1 {
			cands = byRes
		} else {
			return treeNode{}, false
		}
	}
	// 2. 按相同 node ID + 兼容 Class 匹配
	if beforeComposer.ID > 0 {
		for _, n := range cands {
			if n.ID == beforeComposer.ID && (beforeComposer.Class == "" || n.Class == "" || strings.EqualFold(n.Class, beforeComposer.Class)) {
				return n, true
			}
		}
	}
	// 3. 按相同 Class 且位置接近匹配（例如节点重编号但仍是同一底部输入框）
	bestIdx := -1
	bestDist := 1 << 30
	for i, n := range cands {
		if beforeComposer.Class != "" && n.Class != "" && !strings.EqualFold(beforeComposer.Class, n.Class) {
			continue
		}
		if beforeComposer.HasBounds && n.HasBounds {
			dy := beforeComposer.centerY() - n.centerY()
			if dy < 0 {
				dy = -dy
			}
			dx := beforeComposer.centerX() - n.centerX()
			if dx < 0 {
				dx = -dx
			}
			// 位置偏移过大视为不同控件（如顶部新弹出的输入框）
			if dy > 260 || dx > 260 {
				continue
			}
			dist := dx + dy
			if dist < bestDist {
				bestDist = dist
				bestIdx = i
			}
		} else if len(cands) == 1 {
			return n, true
		}
	}
	if bestIdx >= 0 {
		return cands[bestIdx], true
	}
	return treeNode{}, false
}

// isMessageTreeTruncatedOrLoading 判断树文本是否处于截断或加载中状态，避免将缺失节点误判为输入框已清空。
func isMessageTreeTruncatedOrLoading(tree string, nodes []treeNode) bool {
	if len(nodes) == 0 {
		return true
	}
	low := strings.ToLower(tree)
	if strings.Contains(low, "truncated") || strings.Contains(low, "omitted") {
		return true
	}
	hasMeaningful := false
	for _, n := range nodes {
		if n.Editable {
			hasMeaningful = true
			break
		}
		txt := strings.ToLower(strings.TrimSpace(firstNonEmpty(n.Text, n.Desc)))
		if txt == "" {
			continue
		}
		switch txt {
		case "loading", "loading...", "加载中", "加载中...", "正在加载", "正在加载...", "请稍候", "请稍候...", "connecting", "connecting...":
			continue
		default:
			hasMeaningful = true
		}
	}
	return !hasMeaningful
}

// isMessageSentConfirmed 通过「同会话新增气泡」或「同会话原聊天输入框仍可见且当前值真正清空」判定消息已发送成功。
// 页面跳转、加载中、树被截断、原输入框丢失或输入框仍含其他草稿（换稿）时绝不误判为已发送。
func isMessageSentConfirmed(beforeTree, afterTree, msgText string) (confirmed bool, evidence string) {
	normMsg := normalizeMatchText(msgText)
	if normMsg == "" {
		return false, ""
	}
	beforeNodes := parseTreeNodes(beforeTree)
	afterNodes := parseTreeNodes(afterTree)
	if isMessageTreeTruncatedOrLoading(afterTree, afterNodes) {
		return false, ""
	}

	beforeCtx := extractChatContextKey("", beforeTree)
	afterCtx := extractChatContextKey("", afterTree)
	if beforeCtx != "|chat" && afterCtx != beforeCtx {
		return false, ""
	}
	if beforeCtx == "|chat" && afterCtx != "|chat" {
		return false, ""
	}

	var beforeComposer treeNode
	hasBeforeComposer := false
	beforeBubbleCnt := 0
	for _, n := range beforeNodes {
		if n.Editable {
			if !isSearchInputNode(n) && strings.Contains(normalizeMatchText(n.Text), normMsg) {
				if !hasBeforeComposer || isChatComposerNode(n) {
					beforeComposer = n
					hasBeforeComposer = true
				}
			}
			continue
		}
		if strings.Contains(normalizeMatchText(firstNonEmpty(n.Text, n.Desc)), normMsg) {
			beforeBubbleCnt++
		}
	}
	afterBubbleCnt := 0
	for _, n := range afterNodes {
		if n.Editable {
			continue
		}
		if strings.Contains(normalizeMatchText(firstNonEmpty(n.Text, n.Desc)), normMsg) {
			afterBubbleCnt++
		}
	}
	if afterBubbleCnt > beforeBubbleCnt {
		return true, "会话中已出现新发送的消息气泡"
	}
	if hasBeforeComposer {
		afterComposer, found := matchSameComposerNode(beforeComposer, afterNodes)
		if found && isComposerTextCleared(afterComposer) {
			return true, "输入框已清空，消息已提交"
		}
	}
	return false, ""
}

// isSearchInputNode 判断输入框是否为搜索/地址/筛选输入框，严禁将其误判为聊天消息输入框。
func isSearchInputNode(n treeNode) bool {
	rid := strings.ToLower(n.ResID)
	for _, kw := range []string{
		"search", "query", "keyword", "filter", "url_bar", "address_bar", "omnibox",
	} {
		if strings.Contains(rid, kw) {
			return true
		}
	}
	meta := strings.ToLower(n.Hint + " " + n.Desc)
	for _, kw := range []string{
		"搜索", "搜一搜", "搜商品", "搜美食", "搜商户", "搜店铺", "搜目的地", "找美食", "查一查", "商户名", "菜名", "search", "query", "find",
	} {
		if strings.Contains(meta, kw) {
			return true
		}
	}
	return false
}

// isChatComposerNode 判断节点是否为聊天/私信底部的消息输入栏。
func isChatComposerNode(n treeNode) bool {
	if isSearchInputNode(n) {
		return false
	}
	// 屏幕顶部区域通常是全局搜索栏，而非底部聊天输入框
	if n.HasBounds && n.Bounds[1] >= 0 && n.Bounds[1] < 450 {
		return false
	}
	rid := strings.ToLower(n.ResID)
	for _, kw := range []string{
		"chat_", "dm_", "msg_", "message_", "composer", "reply", "comment_input",
	} {
		if strings.Contains(rid, kw) {
			return true
		}
	}
	meta := strings.ToLower(n.Hint + " " + n.Desc)
	for _, kw := range []string{
		"发消息", "发私信", "输入消息", "说点什么", "回复", "start a message", "type a message", "write a message", "send a message", "message",
	} {
		if strings.Contains(meta, kw) {
			return true
		}
	}
	return false
}

// isChatMessageInputContext 严格判定当前输入动作是否处于真实聊天/私信发送语境（黑名单优先排除搜索框与搜索页）。
func isChatMessageInputContext(tree string, nodeID int, hasNodeID bool) bool {
	nodes := parseTreeNodes(tree)
	var (
		target    treeNode
		hasTarget bool
	)
	if hasNodeID {
		target, hasTarget = findTreeNodeByID(nodes, nodeID)
	}
	if !hasTarget {
		for _, n := range nodes {
			if n.Editable {
				target = n
				hasTarget = true
				break
			}
		}
	}
	if hasTarget && isSearchInputNode(target) {
		return false
	}
	hasSendBtn := false
	for _, n := range nodes {
		if isSendMessageButton(n) {
			hasSendBtn = true
			break
		}
	}
	if !hasSendBtn {
		if isSearchOrFilterScreen(tree) {
			return false
		}
		for _, kw := range []string{"历史搜索", "搜索历史", "热门搜索", "大家都在搜", "搜索发现"} {
			if strings.Contains(tree, kw) {
				return false
			}
		}
	}
	if hasSendBtn {
		return true
	}
	if hasTarget && isChatComposerNode(target) {
		return true
	}
	return false
}

// mergeCollectedItems 对多轮 read_list 采集到的条目按紧凑 JSON 去重合并，保留顺序并受上限约束。
func mergeCollectedItems(existing, incoming []any, limit int) []any {
	if limit <= 0 {
		return nil
	}
	seen := make(map[string]bool, len(existing)+len(incoming))
	out := make([]any, 0, min(limit, len(existing)+len(incoming)))
	appendUnique := func(items []any) {
		for _, item := range items {
			if len(out) >= limit {
				return
			}
			key := string(compactJSON(item))
			if seen[key] {
				continue
			}
			seen[key] = true
			out = append(out, item)
		}
	}
	appendUnique(existing)
	appendUnique(incoming)
	return out
}

// isFilterPanelScreen 判断当前屏幕是否为搜索筛选面板，严禁筛选面板内的「确定」触发加购或写入账本。
func isFilterPanelScreen(tree string) bool {
	if strings.TrimSpace(tree) == "" {
		return false
	}
	for _, kw := range []string{
		"发货地", "价格区间", "最低价", "最高价", "折扣和服务", "江浙沪", "珠三角", "发货时间", "消费者保障",
	} {
		if strings.Contains(tree, kw) {
			return true
		}
	}
	if !strings.Contains(tree, "加入购物车") && !strings.Contains(tree, "购买数量") && strings.Contains(tree, "重置") {
		for _, kw := range []string{"筛选", "价格", "排序", "区间"} {
			if strings.Contains(tree, kw) {
				return true
			}
		}
	}
	return false
}

// isSearchOrFilterScreen 判断当前屏幕是否处于搜索结果列表或筛选面板（尚未进入商品详情页或购物车）。
func isSearchOrFilterScreen(tree string) bool {
	if isFilterPanelScreen(tree) {
		return true
	}
	if strings.Contains(tree, "加入购物车") || strings.Contains(tree, "立即购买") ||
		strings.Contains(tree, "去结算") || strings.Contains(tree, "结算(") ||
		strings.Contains(tree, "合计") || strings.Contains(tree, "全选") {
		return false
	}
	hits := 0
	for _, kw := range []string{"综合", "销量", "筛选", "价格", "信用", "排序"} {
		if strings.Contains(tree, kw) {
			hits++
		}
	}
	return hits >= 2
}

// isSkuEntryTriggerButton 判断节点是否为详情页内打开 SKU 规格弹窗的入口行（如「选择规格」「已选」）。
func isSkuEntryTriggerButton(n treeNode) bool {
	if !n.Clickable {
		return false
	}
	for _, raw := range []string{n.Text, n.Desc} {
		t := stripButtonRoleSuffix(raw)
		if t == "" {
			continue
		}
		for _, kw := range []string{
			"选择规格", "选规格", "选择颜色", "选择款式", "选择分类", "颜色分类", "选择版本", "选择套餐",
		} {
			if t == kw || strings.Contains(t, kw) {
				return true
			}
		}
		if strings.HasPrefix(t, "已选") || strings.HasPrefix(t, "请选择") || strings.HasPrefix(t, "选择 ") {
			return true
		}
	}
	return false
}

// isSkuPopupAddButton 判断节点是否为 SKU 规格弹窗底部的加入购物车/确认加购按钮。
func isSkuPopupAddButton(n treeNode) bool {
	if !n.Clickable {
		return false
	}
	for _, raw := range []string{n.Text, n.Desc} {
		switch stripButtonRoleSuffix(raw) {
		case "加入购物车", "确定加入购物车", "确认加入购物车", "确认加购", "立即加购":
			return true
		}
	}
	return false
}

// isSkuPickerScreen 判断当前屏幕是否正打开着 SKU 规格选择弹窗（覆盖单确定钮与双按钮两种形态，排除筛选面板与普通详情页）。
func isSkuPickerScreen(tree string) bool {
	if strings.TrimSpace(tree) == "" || isFilterPanelScreen(tree) || !hasSkuContext(tree) {
		return false
	}
	nodes := parseTreeNodes(tree)
	hasPopupAdd := false
	hasDetailNav := false
	for _, n := range nodes {
		if n.Clickable && isSkuConfirmLabel(firstNonEmpty(n.Text, n.Desc)) {
			return true
		}
		if isSkuPopupAddButton(n) {
			hasPopupAdd = true
		}
		if isCartNavButton(n) {
			hasDetailNav = true
		}
	}
	if !hasPopupAdd {
		return false
	}
	if strings.Contains(tree, "购买数量") || strings.Contains(tree, "库存") || strings.Contains(tree, "请选择") {
		return true
	}
	// 淘宝新版半屏 SKU 弹窗：含弹窗关闭按钮 + 规格上下文 + 弹窗底栏「加入购物车」+「领券购买/立即购买」（即使背景详情页残留 店铺/客服/收藏）
	hasCloseBtn := false
	hasBuyBtn := false
	for _, n := range nodes {
		if !n.Clickable {
			continue
		}
		lbl := strings.ToLower(stripButtonRoleSuffix(firstNonEmpty(n.Text, n.Desc)))
		rid := strings.ToLower(n.ResID)
		if lbl == "关闭" || lbl == "close" || strings.Contains(rid, "close") {
			hasCloseBtn = true
		}
		if isBuyNowButton(n) {
			hasBuyBtn = true
		}
	}
	if hasCloseBtn && (hasBuyBtn || strings.Contains(tree, "已选")) {
		return true
	}
	// 无购买数量/库存/请选择/关闭按钮时，仅在不含普通详情页底栏导航特征时才视为双按钮 SKU 弹窗
	for _, kw := range []string{"客服", "店铺", "收藏", "评价"} {
		if strings.Contains(tree, kw) {
			hasDetailNav = true
			break
		}
	}
	return !hasDetailNav
}

// isBuyNowButton 判断节点是否为直接下单/领券购买按钮（在「只加购不下单」任务中严禁点击）。
func isBuyNowButton(n treeNode) bool {
	if !n.Clickable {
		return false
	}
	for _, raw := range []string{n.Text, n.Desc} {
		t := stripButtonRoleSuffix(raw)
		if t == "" {
			continue
		}
		switch t {
		case "立即购买", "领券购买", "立即抢购", "马上买", "直接购买", "提交订单", "立即下单", "去支付":
			return true
		}
		if strings.HasPrefix(t, "领券购买") || strings.HasPrefix(t, "立即购买") || strings.HasPrefix(t, "券后购买") {
			return true
		}
	}
	return false
}

// isOrderConfirmPage 判断当前屏幕是否处于确认订单/提交订单结算页（绝不能误判为加购成功）。
func isOrderConfirmPage(tree string) bool {
	if strings.TrimSpace(tree) == "" {
		return false
	}
	return strings.Contains(tree, "确认订单") || strings.Contains(tree, "提交订单") ||
		(strings.Contains(tree, "收货地址") && strings.Contains(tree, "实付款"))
}

// goalForbidsDirectCheckout 判断当前任务是否属于「仅加购不下单」目标。
func goalForbidsDirectCheckout(goal string, tasks []*agentTaskItem) bool {
	if len(tasks) == 0 {
		return false
	}
	if strings.Contains(goal, "不下单") || strings.Contains(goal, "只加购") || strings.Contains(goal, "仅加购") {
		return true
	}
	if strings.Contains(goal, "提交订单") || strings.Contains(goal, "立即购买") || strings.Contains(goal, "去下单") || strings.Contains(goal, "去付款") {
		return false
	}
	for _, t := range tasks {
		if t.VerifyMode == "cart" {
			return true
		}
	}
	return false
}

// hasAddToCartSuccessSignal 检测界面是否出现明确的加购成功提示文案。
func hasAddToCartSuccessSignal(tree string) bool {
	for _, kw := range []string{"已加入购物车", "加入购物车成功", "已添加至购物车", "添加成功", "已加购", "成功加入"} {
		if strings.Contains(tree, kw) {
			return true
		}
	}
	return false
}

// isCartPageTree 判断当前界面树是否已处于购物车页面。
func isCartPageTree(tree string) bool {
	if strings.TrimSpace(tree) == "" {
		return false
	}
	return strings.Contains(tree, "去结算") || strings.Contains(tree, "结算(") ||
		strings.Contains(tree, "icart_") || strings.Contains(tree, "cart_activity") ||
		(strings.Contains(tree, "全选") && strings.Contains(tree, "合计"))
}

// isCartNavButton 判断节点是否为进入「购物车」页面的导航按钮（排除「加入购物车」）。
func isCartNavButton(n treeNode) bool {
	if !n.Clickable {
		return false
	}
	for _, raw := range []string{n.Text, n.Desc} {
		t := stripButtonRoleSuffix(raw)
		if t == "购物车" || t == "去购物车" || t == "查看购物车" || t == "cart" {
			return true
		}
	}
	return false
}

// isDetailAddOrSkuConfirmButton 判断按钮是否为商品详情页加购按钮或 SKU 弹窗内的确认加购按钮。
func isDetailAddOrSkuConfirmButton(n treeNode, fullTree string, skuPickerOpen bool) bool {
	if isFilterPanelScreen(fullTree) {
		return false
	}
	if isAddToCartButton(n) {
		return true
	}
	if !n.Clickable || (n.width() > 900 && n.height() > 260) {
		return false
	}
	t := stripButtonRoleSuffix(firstNonEmpty(n.Text, n.Desc))
	switch t {
	case "确定加入购物车", "确认加入购物车", "确认加购", "立即加购":
		return true
	}
	if !isSkuConfirmLabel(t) {
		return false
	}
	// 通用「确定/确认/选好了」仅在确有规格弹窗开启时才视为加购提交，防止筛选/排序/提示框误记账
	return (skuPickerOpen || (strings.Contains(fullTree, "购买数量") && hasSkuContext(fullTree))) && isSkuPickerScreen(fullTree)
}

// isSkuPickerOpened 判断点击「加入购物车」后是否刚展开 SKU 规格选择弹窗（此时尚未真正入车，不应提前锁死幂等账本）。
// 同时支持前后树差分识别：即便淘宝半屏 SKU 弹窗未隐藏背景详情页的「客服/店铺/收藏」，也能凭新增规格/确认/关闭节点识别。
func isSkuPickerOpened(beforeTree, afterTree string) bool {
	if beforeTree == afterTree || strings.TrimSpace(afterTree) == "" {
		return false
	}
	if hasAddToCartSuccessSignal(afterTree) || isFilterPanelScreen(afterTree) {
		return false
	}
	if !isSkuPickerScreen(beforeTree) && isSkuPickerScreen(afterTree) {
		return true
	}
	if !hasSkuContext(afterTree) {
		return false
	}
	// 前后树差分：点击后新出现了「购买数量/库存/请选择」或可点「确定/选好了」或弹窗关闭钮 + 弹窗加购钮
	for _, marker := range []string{"购买数量", "库存", "请选择"} {
		if !strings.Contains(beforeTree, marker) && strings.Contains(afterTree, marker) {
			for _, n := range parseTreeNodes(afterTree) {
				if isSkuPopupAddButton(n) || (n.Clickable && isSkuConfirmLabel(firstNonEmpty(n.Text, n.Desc))) {
					return true
				}
			}
		}
	}
	hasClose := func(tree string) bool {
		for _, n := range parseTreeNodes(tree) {
			if !n.Clickable {
				continue
			}
			lbl := strings.ToLower(stripButtonRoleSuffix(firstNonEmpty(n.Text, n.Desc)))
			rid := strings.ToLower(n.ResID)
			if lbl == "关闭" || lbl == "close" || strings.Contains(rid, "close") {
				return true
			}
		}
		return false
	}
	if !hasClose(beforeTree) && hasClose(afterTree) {
		for _, n := range parseTreeNodes(afterTree) {
			if isSkuPopupAddButton(n) || (n.Clickable && isSkuConfirmLabel(firstNonEmpty(n.Text, n.Desc))) {
				return true
			}
		}
	}
	return false
}

// isPriceWithinTolerance 判断实测单价是否在目标单价合理容差内（百元以上收紧至 max(3元, min(5%, 20元))，防止 499 元冒充 450 元）。
func isPriceWithinTolerance(actual, want float64) bool {
	if want <= 0 {
		return true
	}
	diff := math.Abs(actual - want)
	if diff <= 3.0 {
		return true
	}
	if want >= 100 {
		return diff/want <= 0.05 && diff <= 20.0
	}
	return diff/want <= 0.15
}

// checkSkuSubmitBinding 在 SKU 弹窗点击确认提交前校验当前弹窗展示的选中价格与规格，防止错加高价或错规格商品。
func checkSkuSubmitBinding(curTree string, want targetConstraint) (bool, string) {
	if want.empty() || strings.TrimSpace(curTree) == "" {
		return true, ""
	}
	if wantPrice, hasPrice := parsePriceValue(want.Price); hasPrice {
		prices := extractTreePrices(curTree)
		if len(prices) > 0 {
			matched := false
			for _, p := range prices {
				if isPriceWithinTolerance(p, wantPrice) {
					matched = true
					break
				}
			}
			if !matched {
				return false, fmt.Sprintf("当前规格弹窗价格（如 ¥%.2f）与目标价 ¥%.2f 不符，严禁误加购；请切换匹配规格或返回重选目标价商品", prices[0], wantPrice)
			}
		}
	}
	if spec := strings.TrimSpace(want.Spec); spec != "" {
		normTree := normalizeMatchText(curTree)
		if !strings.Contains(normTree, normalizeMatchText(spec)) {
			wantSpecs := parseSpecs(spec)
			treeSpecs := parseSpecs(curTree)
			if len(wantSpecs) > 0 && len(treeSpecs) > 0 {
				w := wantSpecs[0]
				matchedSameDim := false
				sawSameDim := false
				for _, ts := range treeSpecs {
					if ts.unit != w.unit {
						continue
					}
					sawSameDim = true
					if math.Abs(ts.value-w.value)/w.value <= 0.15 {
						matchedSameDim = true
						break
					}
				}
				if sawSameDim && !matchedSameDim {
					return false, fmt.Sprintf("当前规格弹窗未匹配目标规格「%s」，请先选中正确规格再确认加购", spec)
				}
			}
		}
	}
	return true, ""
}

// matchSingleDetailPageTask 在商品详情页/SKU 弹窗中将底栏加购按钮绑定到唯一对应的未完成任务。
func matchSingleDetailPageTask(fullTree string, tasks []*agentTaskItem) *agentTaskItem {
	if len(tasks) == 0 {
		return nil
	}
	normFull := normalizeMatchText(fullTree)
	var matched []*agentTaskItem
	var unfinished []*agentTaskItem
	for _, t := range tasks {
		if t.Status != "verified" {
			unfinished = append(unfinished, t)
		}
		if t.Constraint.Name != "" && nameMatchesText(normFull, t.Constraint.Name) {
			matched = append(matched, t)
		}
	}
	if len(matched) == 1 {
		return matched[0]
	}
	if len(unfinished) == 1 {
		return unfinished[0]
	}
	return nil
}

// isAddToCartButton 判断节点是否属于加购/加号按钮，用于普通 click 路径强制走幂等账本与目标绑定。
func isAddToCartButton(n treeNode) bool {
	if !n.Clickable {
		return false
	}
	if n.width() > 420 && n.height() > 140 {
		return false
	}
	for _, s := range []string{n.Text, n.Desc} {
		t := stripButtonRoleSuffix(s)
		switch t {
		case "+", "＋", "加入购物车", "加购", "加入", "买", "增加", "增加数量", "加1", "加一", "add", "add to cart":
			return true
		}
	}
	rid := strings.ToLower(n.ResID)
	return strings.Contains(rid, "add_cart") || strings.Contains(rid, "add_to_cart") ||
		strings.Contains(rid, "btn_add") || strings.Contains(rid, "cart_plus")
}

// checkTargetBinding 校验卡片文本是否满足目标的名称、规格、价格约束（严格单价模式，供加购使用）。
func checkTargetBinding(cardText string, want targetConstraint) (ok bool, reason string) {
	return checkTargetBindingOpts(cardText, want, false)
}

// checkTargetBindingOpts 校验卡片文本是否满足目标约束；allowSubtotal=true 时兼容购物车小计价（单价×数量）与满减价。
func checkTargetBindingOpts(cardText string, want targetConstraint, allowSubtotal bool) (ok bool, reason string) {
	if want.empty() {
		return true, ""
	}
	normCard := normalizeMatchText(cardText)
	if normCard == "" {
		return false, "目标按钮附近未读取到商品卡片文案"
	}

	// 1. 名称匹配：支持完整子串、多词分词与中文插字容错（仍拦住「鲜切羊排块」错配「西鲜记羊排」）
	if name := strings.TrimSpace(want.Name); name != "" {
		if !nameMatchesText(normCard, name) {
			return false, fmt.Sprintf("名称不匹配（期望「%s」，卡片实际为「%s」）", name, clipRunes(cardText, 60))
		}
	}

	// 2. 规格冲突校验：若期望指定了规格（如 500g），卡片带同维度规格（如 1kg=1000g）但数值偏差 >15% 则判冲突
	if spec := strings.TrimSpace(want.Spec); spec != "" {
		wantSpecs := parseSpecs(spec)
		cardSpecs := parseSpecs(cardText)
		if len(wantSpecs) > 0 {
			w := wantSpecs[0]
			matchedSameDim := false
			sawSameDim := false
			for _, cs := range cardSpecs {
				if cs.unit != w.unit {
					continue
				}
				sawSameDim = true
				diff := math.Abs(cs.value-w.value) / w.value
				if diff <= 0.15 {
					matchedSameDim = true
					break
				}
			}
			if sawSameDim && !matchedSameDim {
				return false, fmt.Sprintf("规格冲突（期望「%s」，卡片实际为「%s」）", spec, clipRunes(cardText, 60))
			}
			// 购物车折叠行有时省略规格字样（仅显示标题+价格+数量），allowSubtotal 模式下仅在卡片带冲突规格时拒绝
			if !sawSameDim && !allowSubtotal && !strings.Contains(normCard, normalizeMatchText(spec)) {
				return false, fmt.Sprintf("未在卡片中确认规格「%s」（实际为「%s」）", spec, clipRunes(cardText, 60))
			}
		} else if !allowSubtotal && !strings.Contains(normCard, normalizeMatchText(spec)) {
			return false, fmt.Sprintf("规格不匹配（期望「%s」，卡片实际为「%s」）", spec, clipRunes(cardText, 60))
		}
	}

	// 3. 价格校验：严格模式仅认单价；购物车模式额外兼容单价×数量（1..5）的小计价与满减折后价
	if wantPrice, hasPrice := parsePriceValue(want.Price); hasPrice {
		prices := extractAllPrices(cardText)
		if len(prices) > 0 {
			matched := false
			for _, p := range prices {
				if isPriceWithinTolerance(p, wantPrice) {
					matched = true
					break
				}
				if allowSubtotal {
					for mult := 2; mult <= 5; mult++ {
						sub := wantPrice * float64(mult)
						sdiff := math.Abs(p - sub)
						if sdiff <= 5.0 || sdiff/sub <= 0.25 {
							matched = true
							break
						}
					}
					if matched {
						break
					}
				}
			}
			if !matched {
				return false, fmt.Sprintf("价格不匹配（期望 ¥%.2f，卡片实际为「%s」）", wantPrice, clipRunes(cardText, 60))
			}
		}
	}

	return true, ""
}

func splitNameTokens(name string) []string {
	// 先按空白/标点拆分，再剔除规格和价格片段
	cleaned := specUnitRe.ReplaceAllString(name, " ")
	cleaned = priceNumberRe.ReplaceAllString(cleaned, " ")
	raw := strings.FieldsFunc(cleaned, func(r rune) bool {
		return r == ' ' || r == '\t' || r == '/' || r == '-' || r == '_' || r == '(' || r == ')' || r == '（' || r == '）'
	})
	var out []string
	for _, t := range raw {
		n := normalizeMatchText(t)
		if len([]rune(n)) >= 2 {
			out = append(out, n)
		}
	}
	if len(out) == 0 {
		if n := normalizeMatchText(name); n != "" {
			return []string{n}
		}
	}
	return out
}

// findMatchingCardRegions 在屏幕树中找到所有满足目标约束的商品卡片区域，按从上到下排序（严格单价）。
func findMatchingCardRegions(nodes []treeNode, want targetConstraint) [][4]int {
	return findMatchingCardRegionsOpts(nodes, want, false)
}

func findMatchingCardRegionsOpts(nodes []treeNode, want targetConstraint, allowSubtotal bool) [][4]int {
	if want.empty() {
		return nil
	}
	type regionHit struct {
		region   [4]int
		y        int
		normText string
	}
	var hits []regionHit
	for _, n := range nodes {
		if !n.HasBounds {
			continue
		}
		lbl := n.label()
		if lbl == "" {
			continue
		}
		// 优先从包含目标名称的文本节点向外找所属单张商品卡片（以标题为顶部锚点，不向上吞掉上一行商品）
		if want.Name != "" && !nameMatchesText(normalizeMatchText(lbl), want.Name) {
			continue
		}
		reg := findCardRegionForTitle(nodes, n)
		cardText := collectCardText(nodes, reg)
		if ok, _ := checkTargetBindingOpts(cardText, want, allowSubtotal); !ok {
			continue
		}
		// 合并纵向高度重叠 >=50%、中心点互相落入、或卡片文案高度重复的同一商品卡片区域
		dupIdx := -1
		normText := normalizeMatchText(cardText)
		for i, prev := range hits {
			if regionsOverlapVertically(prev.region, reg) || regionCenterInside(prev.region, reg) ||
				(normText != "" && prev.normText == normText) {
				dupIdx = i
				break
			}
		}
		if dupIdx >= 0 {
			if regionArea(reg) < regionArea(hits[dupIdx].region) {
				hits[dupIdx] = regionHit{region: reg, y: reg[1], normText: normText}
			}
		} else {
			hits = append(hits, regionHit{region: reg, y: reg[1], normText: normText})
		}
	}
	sort.Slice(hits, func(i, j int) bool { return hits[i].y < hits[j].y })
	out := make([][4]int, 0, len(hits))
	for _, h := range hits {
		out = append(out, h.region)
	}
	return out
}

// filterCartCandidateRegions 在购物车场景中对多候选区域消歧：剔除换购/推荐卡片，优先保留带明确数量控件的真实购物车行。
func filterCartCandidateRegions(nodes []treeNode, regions [][4]int) [][4]int {
	if len(regions) <= 1 {
		return regions
	}
	var nonPromoWithQty, nonPromo [][4]int
	for _, r := range regions {
		txt := collectCardText(nodes, r)
		_, hasQty := extractCardQuantity(nodes, r)
		promo := isPromoOrUpsellCard(txt)
		if !promo && hasQty {
			nonPromoWithQty = append(nonPromoWithQty, r)
		}
		if !promo {
			nonPromo = append(nonPromo, r)
		}
	}
	if len(nonPromoWithQty) > 0 {
		return nonPromoWithQty
	}
	if len(nonPromo) > 0 {
		return nonPromo
	}
	return regions
}

func regionCenterInside(a, b [4]int) bool {
	acx, acy := (a[0]+a[2])/2, (a[1]+a[3])/2
	bcx, bcy := (b[0]+b[2])/2, (b[1]+b[3])/2
	aInB := acx >= b[0] && acx <= b[2] && acy >= b[1] && acy <= b[3]
	bInA := bcx >= a[0] && bcx <= a[2] && bcy >= a[1] && bcy <= a[3]
	return aInB || bInA
}

func regionArea(r [4]int) int {
	w := r[2] - r[0]
	h := r[3] - r[1]
	if w <= 0 || h <= 0 {
		return 0
	}
	return w * h
}

func regionsOverlapVertically(a, b [4]int) bool {
	top := a[1]
	if b[1] > top {
		top = b[1]
	}
	bottom := a[3]
	if b[3] < bottom {
		bottom = b[3]
	}
	overlap := bottom - top
	if overlap <= 0 {
		return false
	}
	ha := a[3] - a[1]
	hb := b[3] - b[1]
	minH := ha
	if hb < minH {
		minH = hb
	}
	return minH > 0 && overlap*2 >= minH
}

func absInt(x int) int {
	if x < 0 {
		return -x
	}
	return x
}

// findSmallestExactButton 在指定区域内查找文字精确匹配 labels 之一且面积最小的可点击按钮。
func findSmallestExactButton(nodes []treeNode, region [4]int, exactLabels []string, resIDHints []string) (treeNode, bool) {
	labelSet := map[string]bool{}
	for _, l := range exactLabels {
		labelSet[strings.ToLower(strings.TrimSpace(l))] = true
	}
	var (
		best    treeNode
		hasBest bool
	)
	for _, n := range nodes {
		if !n.HasBounds || !n.Clickable {
			continue
		}
		cy, cx := n.centerY(), n.centerX()
		if cy < region[1]-12 || cy > region[3]+12 || cx < region[0]-12 || cx > region[2]+12 {
			continue
		}
		// 绝不选中覆盖整个卡片行的大容器作为删除/加减按钮
		if n.width() > 420 && n.height() > 140 {
			continue
		}
		t := stripButtonRoleSuffix(n.Text)
		d := stripButtonRoleSuffix(n.Desc)
		hit := (t != "" && labelSet[t]) || (d != "" && labelSet[d])
		if !hit && len(resIDHints) > 0 && n.ResID != "" {
			rid := strings.ToLower(n.ResID)
			for _, h := range resIDHints {
				if strings.Contains(rid, h) {
					hit = true
					break
				}
			}
		}
		if !hit {
			continue
		}
		if !hasBest || n.area() < best.area() {
			best = n
			hasBest = true
		}
	}
	return best, hasBest
}

// extractCardQuantityNode 读取卡片区域内的商品数量数字，并尽量返回对应的独立数字节点供坐标定位无字 +/- 图标按钮。
func extractCardQuantityNode(nodes []treeNode, region [4]int) (int, treeNode, bool) {
	// 第一遍：优先读独立数量节点（最准确）
	for _, n := range nodes {
		if !n.HasBounds {
			continue
		}
		cy, cx := n.centerY(), n.centerX()
		if cy < region[1]-8 || cy > region[3]+8 || cx < region[0]-8 || cx > region[2]+8 {
			continue
		}
		for _, candidate := range []string{n.Text, n.Desc} {
			s := strings.TrimSpace(candidate)
			if s == "" || strings.ContainsAny(s, "¥￥.") {
				continue
			}
			if m := quantityTokenRe.FindStringSubmatch(s); len(m) == 2 {
				if q, err := strconv.Atoi(m[1]); err == nil && q >= 0 && q <= 99 {
					return q, n, true
				}
			}
		}
	}
	// 第二遍：兼容 ScreenTree.mergeLabels 折叠到同一行的 "- | 2 | +" / "×2" / "共2件"
	cardText := collectCardText(nodes, region)
	if m := quantityInlineRe.FindStringSubmatch(cardText); len(m) >= 4 {
		for _, g := range m[1:] {
			if g != "" {
				if q, err := strconv.Atoi(g); err == nil && q >= 0 && q <= 99 {
					return q, treeNode{}, true
				}
			}
		}
	}
	for _, seg := range strings.Split(cardText, "|") {
		s := strings.TrimSpace(seg)
		if s == "" || strings.ContainsAny(s, "¥￥.") {
			continue
		}
		if m := quantityTokenRe.FindStringSubmatch(s); len(m) == 2 {
			if q, err := strconv.Atoi(m[1]); err == nil && q >= 0 && q <= 99 {
				return q, treeNode{}, true
			}
		}
	}
	return 0, treeNode{}, false
}

// extractCardQuantity 读取卡片区域内的商品数量数字（支持独立节点 "2" 及合并行 "- | 2 | +" / "×2" / "共2件"）。
func extractCardQuantity(nodes []treeNode, region [4]int) (int, bool) {
	q, _, ok := extractCardQuantityNode(nodes, region)
	return q, ok
}

// findStepperButtonNearQuantity 在数量数字节点同一水平行定位紧邻其左侧（减号）或右侧（加号）的无文字小图标按钮。
func findStepperButtonNearQuantity(nodes []treeNode, region [4]int, qtyNode treeNode, wantPlus bool) (treeNode, bool) {
	if !qtyNode.HasBounds {
		return treeNode{}, false
	}
	qcx, qcy := qtyNode.centerX(), qtyNode.centerY()
	var (
		best     treeNode
		bestDist int
		hasBest  bool
	)
	for _, n := range nodes {
		if n.ID == qtyNode.ID || !n.HasBounds || !n.Clickable {
			continue
		}
		// 仅选步进器级别的小图标按钮（绝不误点整行卡片或大按钮）
		if n.width() > 160 || n.height() > 160 || n.width() < 16 || n.height() < 16 {
			continue
		}
		cx, cy := n.centerX(), n.centerY()
		if cy < region[1]-12 || cy > region[3]+12 || cx < region[0]-12 || cx > region[2]+12 {
			continue
		}
		if absInt(cy-qcy) > 60 {
			continue
		}
		dx := cx - qcx
		if wantPlus && dx <= 0 {
			continue
		}
		if !wantPlus && dx >= 0 {
			continue
		}
		dist := absInt(dx)
		if dist > 220 {
			continue
		}
		if !hasBest || dist < bestDist {
			best = n
			bestDist = dist
			hasBest = true
		}
	}
	return best, hasBest
}

func extractCollectedItemText(item any) string {
	switch v := item.(type) {
	case string:
		return strings.TrimSpace(v)
	case map[string]any:
		var parts []string
		for _, k := range []string{"text", "desc", "title", "label"} {
			if s, ok := v[k].(string); ok {
				s = strings.TrimSpace(s)
				if s != "" {
					parts = append(parts, s)
				}
			}
		}
		return strings.Join(parts, " | ")
	default:
		return strings.TrimSpace(fmt.Sprint(item))
	}
}

func extractQuantityFromLine(line string) (int, bool) {
	if m := quantityInlineRe.FindStringSubmatch(line); len(m) >= 4 {
		for _, g := range m[1:] {
			if g != "" {
				if q, err := strconv.Atoi(g); err == nil && q >= 0 && q <= 99 {
					return q, true
				}
			}
		}
	}
	for _, seg := range strings.Split(line, "|") {
		s := strings.TrimSpace(seg)
		if s == "" || strings.ContainsAny(s, "¥￥.") {
			continue
		}
		if m := quantityTokenRe.FindStringSubmatch(s); len(m) == 2 {
			if q, err := strconv.Atoi(m[1]); err == nil && q >= 0 && q <= 99 {
				return q, true
			}
		}
	}
	return 0, false
}

// buildFocusedEvidence 从卡片文本中优先锁定匹配目标商品名称的片段，再补充价格/规格与实测数量，确保多 task 时各自 evidence 绝不串行。
func buildFocusedEvidence(cardText string, want targetConstraint, qty int, hasQty bool) string {
	var titleSegs, detailSegs []string
	seen := map[string]bool{}
	for _, seg := range strings.Split(cardText, "|") {
		s := strings.TrimSpace(seg)
		if s == "" || seen[s] {
			continue
		}
		seen[s] = true
		if want.Name != "" && matchNameInSingleSegment(normalizeMatchText(s), want.Name) {
			if len(titleSegs) < 2 {
				titleSegs = append(titleSegs, s)
			}
			continue
		}
		if strings.ContainsAny(s, "¥￥") || specUnitRe.MatchString(s) {
			if len(detailSegs) < 2 {
				detailSegs = append(detailSegs, s)
			}
		}
	}
	kept := append(titleSegs, detailSegs...)
	if len(kept) > 3 {
		kept = kept[:3]
	}
	base := cardText
	if len(kept) > 0 {
		base = strings.Join(kept, " | ")
	}
	if hasQty {
		return clipRunes(fmt.Sprintf("%s | 实测数量=%d", base, qty), 90)
	}
	return clipRunes(base, 90)
}

// findSearchInputNode 在当前屏幕树中找到搜索输入框或首页搜索栏入口。
func findSearchInputNode(nodes []treeNode) (node treeNode, isEditable bool, ok bool) {
	// 1. 优先寻找已激活的 EditText
	for _, n := range nodes {
		if n.Editable {
			return n, true, true
		}
	}
	// 2. 退而找顶部区域含“搜索/Search/搜”文案、hint 或 res_id 的可点击搜索栏
	var (
		best    treeNode
		hasBest bool
	)
	for _, n := range nodes {
		if !n.Clickable && !n.Editable {
			continue
		}
		if n.HasBounds && n.Bounds[1] > 700 {
			continue
		}
		combined := strings.ToLower(n.label() + " " + n.ResID)
		if strings.Contains(combined, "搜索") || strings.Contains(combined, "search") || strings.Contains(combined, "搜一搜") {
			if !hasBest || n.Bounds[1] < best.Bounds[1] {
				best = n
				hasBest = true
			}
		}
	}
	if hasBest {
		return best, best.Editable, true
	}
	return treeNode{}, false, false
}

// agentTaskItem 表示结构化 checklist 的单个子目标。
type agentTaskItem struct {
	ID         string           `json:"id"`
	Constraint targetConstraint `json:"constraint"`
	VerifyMode string           `json:"verify_mode,omitempty"` // cart | screen | text
	Status     string           `json:"status"`                // pending | acted | verified | failed
	Evidence   string           `json:"evidence,omitempty"`
}

// ledgerEntry 记录单个目标的幂等写操作账本，防止重复加购或盲目重试。
type ledgerEntry struct {
	Key           string `json:"key"`
	Target        string `json:"target"`
	Action        string `json:"action"`
	TargetQty     int    `json:"target_qty"`
	ExecutedCount int    `json:"executed_count"`
	Status        string `json:"status"` // acted | verified | rolled_back | uncertain
	LastCardText  string `json:"last_card_text,omitempty"`
	LastEvidence  string `json:"last_evidence,omitempty"`
}

// verifyItemsAgainstScreen 对照当前屏幕与采集条目核验全部待校验目标，返回核验结果与不匹配告警。
func verifyItemsAgainstScreen(
	nodes []treeNode,
	collectedItems []any,
	tasks []*agentTaskItem,
	ledger map[string]*ledgerEntry,
) (verified []string, missing []string, mismatches []string) {
	var collectedLines []string
	for _, item := range collectedItems {
		s := extractCollectedItemText(item)
		if s != "" && !isPromoOrUpsellCard(s) {
			collectedLines = append(collectedLines, s)
		}
	}
	for _, t := range tasks {
		if t.Constraint.empty() {
			continue
		}
		isCartMode := t.VerifyMode == "" || t.VerifyMode == "cart"
		wantQty := t.Constraint.Quantity
		if wantQty <= 0 {
			wantQty = 1
		}
		regions := filterCartCandidateRegions(nodes, findMatchingCardRegionsOpts(nodes, t.Constraint, true))
		if len(regions) > 0 {
			matchedCartRow := false
			sawUnquantified := ""
			for _, reg := range regions {
				cardText := collectCardText(nodes, reg)
				qty, hasQty := extractCardQuantity(nodes, reg)
				if isCartMode && isPromoOrUpsellCard(cardText) && !hasQty {
					continue
				}
				if isCartMode && !hasQty {
					sawUnquantified = cardText
					continue
				}
				matchedCartRow = true
				if hasQty && qty != wantQty {
					msg := fmt.Sprintf("%s 数量不符（期望 %d，实际 %d；卡片：%s）", t.Constraint.display(), wantQty, qty, clipRunes(cardText, 50))
					mismatches = append(mismatches, msg)
					t.Status = "acted"
					t.Evidence = msg
					if le := ledger[t.Constraint.key()]; le != nil {
						le.Status = "acted"
						le.LastEvidence = msg
					}
					break
				}
				t.Status = "verified"
				t.Evidence = buildFocusedEvidence(cardText, t.Constraint, qty, hasQty)
				if le := ledger[t.Constraint.key()]; le != nil {
					le.Status = "verified"
					le.LastEvidence = t.Evidence
				}
				verified = append(verified, fmt.Sprintf("%s => %s", t.Constraint.display(), t.Evidence))
				break
			}
			if matchedCartRow {
				continue
			}
			if sawUnquantified != "" {
				msg := fmt.Sprintf("%s 虽在当前页看到商品但未读取到明确数量（可能不在购物车明细页或处于换购区：%s）", t.Constraint.display(), clipRunes(sawUnquantified, 45))
				mismatches = append(mismatches, msg)
				if t.Status == "verified" {
					t.Status = "acted"
				}
				t.Evidence = msg
				continue
			}
		}
		// 退而检查 read_list 采集到的非换购单商品条目（cart 模式同样强制要求真实读到数量且与期望一致）
		foundInCollected := false
		for _, line := range collectedLines {
			if ok, _ := checkTargetBindingOpts(line, t.Constraint, true); ok {
				qty, hasQty := extractQuantityFromLine(line)
				if isCartMode && !hasQty {
					continue
				}
				if hasQty && qty != wantQty {
					msg := fmt.Sprintf("%s 数量不符（期望 %d，实际 %d；条目：%s）", t.Constraint.display(), wantQty, qty, clipRunes(line, 50))
					mismatches = append(mismatches, msg)
					t.Status = "acted"
					t.Evidence = msg
					if le := ledger[t.Constraint.key()]; le != nil {
						le.Status = "acted"
						le.LastEvidence = msg
					}
					foundInCollected = true
					break
				}
				t.Status = "verified"
				t.Evidence = buildFocusedEvidence(line, t.Constraint, qty, hasQty)
				if le := ledger[t.Constraint.key()]; le != nil {
					le.Status = "verified"
					le.LastEvidence = t.Evidence
				}
				verified = append(verified, fmt.Sprintf("%s => %s", t.Constraint.display(), t.Evidence))
				foundInCollected = true
				break
			}
		}
		if !foundInCollected && t.Status != "verified" {
			// 检查屏幕上是否存在同名但规格/价格不符的错加项
			if t.Constraint.Name != "" {
				nameOnly := targetConstraint{Name: t.Constraint.Name}
				if wrongRegs := findMatchingCardRegions(nodes, nameOnly); len(wrongRegs) > 0 {
					wrongText := collectCardText(nodes, wrongRegs[0])
					if ok, reason := checkTargetBinding(wrongText, t.Constraint); !ok {
						mismatches = append(mismatches, fmt.Sprintf("发现疑似误加项：%s", reason))
					}
				}
			}
			missing = append(missing, t.Constraint.display())
		}
	}
	return verified, missing, mismatches
}

// agentSession 保存可断点续跑的本地代理任务状态（含上次受阻原因与页面指纹，避免 stalled 后原地打转）。
type agentSession struct {
	ID              string
	ClientID        string
	Goal            string
	OpenedPkg       string
	UpdatedAt       time.Time
	Findings        []string
	Checklist       []string
	Tasks           []*agentTaskItem
	Ledger          map[string]*ledgerEntry
	VisitedTargets  []string
	CollectedItems  []any
	LastStatus      string
	LastBlockAction     string
	LastBlockReason     string
	LastScreenFP        string
	SawUnreadableDetail string
	OnMainScreen        bool
	SkuPickerPending    bool
	AddSubmitted        bool
	AddToastSeen        bool
	LastTypedText       string
	PendingSendDraft    string
	PendingSendCtx      string
	PendingSendReason   string
	StalledCount        int
}

type agentSessionStore struct {
	mu       sync.Mutex
	sessions map[string]*agentSession
	order    []string
	now      func() time.Time
}

func newAgentSessionStore(now func() time.Time) *agentSessionStore {
	if now == nil {
		now = time.Now
	}
	return &agentSessionStore{
		sessions: make(map[string]*agentSession),
		now:      now,
	}
}

func newAgentSessionID() string {
	b := make([]byte, 6)
	_, _ = rand.Read(b)
	return "ag_" + hex.EncodeToString(b)
}

func (st *agentSessionStore) save(s *agentSession) string {
	st.mu.Lock()
	defer st.mu.Unlock()
	st.purgeLocked()
	if s.ID == "" {
		s.ID = newAgentSessionID()
	}
	s.UpdatedAt = st.now()
	if _, exists := st.sessions[s.ID]; !exists {
		st.order = append(st.order, s.ID)
	}
	st.sessions[s.ID] = s
	for len(st.order) > agentMaxSessions {
		oldest := st.order[0]
		st.order = st.order[1:]
		delete(st.sessions, oldest)
	}
	return s.ID
}

func (st *agentSessionStore) load(clientID, id string) (*agentSession, bool) {
	st.mu.Lock()
	defer st.mu.Unlock()
	st.purgeLocked()
	s, ok := st.sessions[id]
	if !ok {
		return nil, false
	}
	if s.ClientID != "" && clientID != "" && s.ClientID != clientID {
		return nil, false
	}
	return s, true
}

func (st *agentSessionStore) delete(id string) {
	st.mu.Lock()
	defer st.mu.Unlock()
	delete(st.sessions, id)
}

func (st *agentSessionStore) purgeLocked() {
	cutoff := st.now().Add(-agentSessionTTL)
	kept := st.order[:0]
	for _, id := range st.order {
		s, ok := st.sessions[id]
		if !ok || s.UpdatedAt.Before(cutoff) {
			delete(st.sessions, id)
			continue
		}
		kept = append(kept, id)
	}
	st.order = kept
}
