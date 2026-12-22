package main

import (
	"crypto/rand"
	"encoding/hex"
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
	priceNumberRe    = regexp.MustCompile(`(?:¥|￥|\b)(\d+(?:\.\d{1,2})?)(?:\s*元)?`)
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
	if !target.HasBounds {
		return [4]int{0, 0, 10000, 10000}
	}
	if target.width() >= 400 && target.height() >= 120 && target.height() <= 720 {
		for _, n := range nodes {
			if n.ID != target.ID && n.HasBounds && target.contains(n) && n.area() < target.area() {
				return target.Bounds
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
		// 卡片容器高度通常在 [60, 720] 像素之间，宽度应大于目标按钮自身
		h := n.height()
		w := n.width()
		if h < 60 || h > 720 || w < target.width()+40 {
			continue
		}
		if !n.contains(target) {
			continue
		}
		if !hasBest || n.area() < best.area() {
			best = n
			hasBest = true
		}
	}
	if hasBest {
		return best.Bounds
	}
	// 无显式包裹容器时，回退到以 target 纵向中心为基准的常规商品卡片高度带（上 180px、下 100px）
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
	for _, m := range priceNumberRe.FindAllStringSubmatch(text, -1) {
		if len(m) < 2 {
			continue
		}
		// 跳过紧挨着单位（如 500g / 1kg / 25日）的纯数字，优先识别带 ¥/￥/元 或小数点价格
		full := m[0]
		if !strings.ContainsAny(full, "¥￥元.") {
			continue
		}
		if v, err := strconv.ParseFloat(m[1], 64); err == nil && v > 0 {
			out = append(out, v)
		}
	}
	return out
}

// nameMatchesText 判断卡片文本是否匹配目标名称：支持完整子串、多词分词以及中文插字容错（汉字覆盖率 >= 75%）。
func nameMatchesText(normCard, name string) bool {
	normName := normalizeMatchText(name)
	if normName == "" {
		return true
	}
	if strings.Contains(normCard, normName) {
		return true
	}
	tokens := splitNameTokens(name)
	if len(tokens) > 1 {
		hit := 0
		for _, tok := range tokens {
			if strings.Contains(normCard, tok) {
				hit++
			}
		}
		if float64(hit)/float64(len(tokens)) >= 0.75 {
			return true
		}
	}
	// 中文商品标题常在词间插入「鲜/大/手工/盒马」等修饰字（如「白菜猪肉水饺」vs「白菜鲜猪肉大水饺」），
	// 但同类商品的口味/品种区分词多位于头部（如「荠菜猪肉水饺」vs「白菜鲜猪肉水饺」），必须锁定前缀核心字防串品。
	var cjk []rune
	seen := map[rune]bool{}
	for _, r := range []rune(normName) {
		if r >= 0x4e00 && r <= 0x9fff && !seen[r] {
			seen[r] = true
			cjk = append(cjk, r)
		}
	}
	if len(cjk) >= 3 {
		prefixOK := strings.ContainsRune(normCard, cjk[0])
		if len(cjk) >= 4 {
			prefixOK = prefixOK && strings.ContainsRune(normCard, cjk[1])
		}
		if prefixOK {
			hit := 0
			for _, r := range cjk {
				if strings.ContainsRune(normCard, r) {
					hit++
				}
			}
			if float64(hit)/float64(len(cjk)) >= 0.75 {
				return true
			}
		}
	}
	return false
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
		t := strings.ToLower(strings.TrimSpace(s))
		switch t {
		case "+", "＋", "加入购物车", "加购", "加入", "买", "增加", "加1", "add", "add to cart":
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
				diff := math.Abs(p - wantPrice)
				if diff <= 3.0 || diff/wantPrice <= 0.20 {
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
		region [4]int
		y      int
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
		// 优先从包含目标名称的文本节点向外找所属卡片（兼容中文插字）
		if want.Name != "" && !nameMatchesText(normalizeMatchText(lbl), want.Name) {
			continue
		}
		reg := findCardRegionForNode(nodes, n)
		cardText := collectCardText(nodes, reg)
		if ok, _ := checkTargetBindingOpts(cardText, want, allowSubtotal); !ok {
			continue
		}
		// 合并纵向高度重叠 >=50% 的同一卡片区域，优先保留更紧凑的真实卡片边界
		dupIdx := -1
		for i, prev := range hits {
			if regionsOverlapVertically(prev.region, reg) {
				dupIdx = i
				break
			}
		}
		if dupIdx >= 0 {
			if regionArea(reg) < regionArea(hits[dupIdx].region) {
				hits[dupIdx] = regionHit{region: reg, y: reg[1]}
			}
		} else {
			hits = append(hits, regionHit{region: reg, y: reg[1]})
		}
	}
	sort.Slice(hits, func(i, j int) bool { return hits[i].y < hits[j].y })
	out := make([][4]int, 0, len(hits))
	for _, h := range hits {
		out = append(out, h.region)
	}
	return out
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
		t := strings.ToLower(strings.TrimSpace(n.Text))
		d := strings.ToLower(strings.TrimSpace(n.Desc))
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

// extractCardQuantity 读取卡片区域内的商品数量数字（支持独立节点 "2" 及合并行 "- | 2 | +" / "×2" / "共2件"）。
func extractCardQuantity(nodes []treeNode, region [4]int) (int, bool) {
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
					return q, true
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
					return q, true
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
				return q, true
			}
		}
	}
	return 0, false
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
		s := strings.TrimSpace(fmt.Sprint(item))
		if s != "" {
			collectedLines = append(collectedLines, s)
		}
	}
	for _, t := range tasks {
		if t.Constraint.empty() {
			continue
		}
		regions := findMatchingCardRegionsOpts(nodes, t.Constraint, true)
		if len(regions) > 0 {
			cardText := collectCardText(nodes, regions[0])
			qty, hasQty := extractCardQuantity(nodes, regions[0])
			wantQty := t.Constraint.Quantity
			if wantQty <= 0 {
				wantQty = 1
			}
			if hasQty && qty != wantQty {
				msg := fmt.Sprintf("%s 数量不符（期望 %d，实际 %d；卡片：%s）", t.Constraint.display(), wantQty, qty, clipRunes(cardText, 50))
				mismatches = append(mismatches, msg)
				t.Status = "acted"
				t.Evidence = msg
				if le := ledger[t.Constraint.key()]; le != nil {
					le.Status = "acted"
					le.LastEvidence = msg
				}
				continue
			}
			t.Status = "verified"
			t.Evidence = clipRunes(cardText, 80)
			if le := ledger[t.Constraint.key()]; le != nil {
				le.Status = "verified"
				le.LastEvidence = t.Evidence
			}
			verified = append(verified, fmt.Sprintf("%s => %s", t.Constraint.display(), t.Evidence))
			continue
		}
		// 退而检查 read_list 采集到的条目（支持跨屏长购物车，同样兼容小计价与数量解析）
		foundInCollected := false
		for _, line := range collectedLines {
			if ok, _ := checkTargetBindingOpts(line, t.Constraint, true); ok {
				wantQty := t.Constraint.Quantity
				if wantQty <= 0 {
					wantQty = 1
				}
				if m := quantityInlineRe.FindStringSubmatch(line); len(m) >= 4 {
					for _, g := range m[1:] {
						if g != "" {
							if q, err := strconv.Atoi(g); err == nil && q != wantQty {
								msg := fmt.Sprintf("%s 数量不符（期望 %d，实际 %d；条目：%s）", t.Constraint.display(), wantQty, q, clipRunes(line, 50))
								mismatches = append(mismatches, msg)
								t.Status = "acted"
								t.Evidence = msg
								foundInCollected = true
								break
							}
						}
					}
					if foundInCollected {
						break
					}
				}
				t.Status = "verified"
				t.Evidence = clipRunes(line, 80)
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

// agentSession 保存可断点续跑的本地代理任务状态。
type agentSession struct {
	ID             string
	ClientID       string
	Goal           string
	OpenedPkg      string
	UpdatedAt      time.Time
	Findings       []string
	Checklist      []string
	Tasks          []*agentTaskItem
	Ledger         map[string]*ledgerEntry
	VisitedTargets []string
	CollectedItems []any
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
