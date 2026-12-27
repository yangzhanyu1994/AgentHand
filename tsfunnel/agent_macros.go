package main

import (
	"context"
	"encoding/json"
	"fmt"
	"strings"
	"time"
)

// agentRunState 封装单次 phone_agent 执行期的共享状态，供主循环与通用宏共用。
type agentRunState struct {
	timings        *agentTimings
	app            *App
	ctx            context.Context
	caller         rpcCaller
	ttl            int64
	lastScreen     map[string]any
	collectedItems []any
	collectedJSON  string
	tasks          []*agentTaskItem
	ledger         map[string]*ledgerEntry
	onMainScreen   bool
	anySent        bool
	anyUnknown     bool
	rpcCalls       int
	refetchFn      func(map[string]any) map[string]any
	recordFinding  func(string)
	skillObs       *skillObserver
}

func (st *agentRunState) rpcCall(action string, params map[string]any) (map[string]any, error) {
	st.rpcCalls++
	callParams := params
	if st.onMainScreen {
		callParams = make(map[string]any, len(params)+1)
		for k, v := range params {
			callParams[k] = v
		}
		callParams["on_main_screen"] = true
	}
	if st.timings != nil {
		defer st.timings.record(action, time.Now())
	}
	if action == "click" {
		callParams["_require_original_node"] = true
	}
	raw, err := st.app.callPhoneRPCBudget(st.ctx, action, callParams, st.caller, st.ttl, phoneBudgetFor(action))
	if action == "click" || action == "type" {
		m, e := agentReceipt(raw, err)
		if e != nil {
			st.anyUnknown = e.(*phoneError).Outcome == outcomeUnknown
			return nil, e
		}
		if m["outcome"] == outcomeNotSent {
			if fresh := extractScreenFromRPC(m); fresh != nil {
				st.lastScreen = fresh
			}
			return nil, &phoneError{outcomeNotSent, optString(m, "error_code"), "Action refused. Recheck the current screen."}
		}
		st.anySent = true
		return m, nil
	}
	if err != nil {
		return nil, err
	}
	var m map[string]any
	if json.Unmarshal(raw, &m) != nil || m == nil {
		return nil, &phoneError{Outcome: outcomeUnknown, Code: "bridge_bad_response", Msg: "phone bridge sent an unreadable answer"}
	}
	if out, _ := m["outcome"].(string); out == outcomeSent {
		st.anySent = true
	} else if out == outcomeUnknown {
		st.anyUnknown = true
	}
	return m, nil
}

func (st *agentRunState) ensureTask(want targetConstraint, verifyMode string) *agentTaskItem {
	key := want.key()
	for _, t := range st.tasks {
		if t.Constraint.key() == key {
			if want.Quantity > 0 {
				t.Constraint.Quantity = want.Quantity
			}
			if want.Spec != "" && t.Constraint.Spec == "" {
				t.Constraint.Spec = want.Spec
			}
			if want.Price != "" && t.Constraint.Price == "" {
				t.Constraint.Price = want.Price
			}
			return t
		}
	}
	if want.Quantity <= 0 {
		want.Quantity = 1
	}
	if verifyMode == "" {
		verifyMode = "cart"
	}
	item := &agentTaskItem{
		ID:         fmt.Sprintf("t%d", len(st.tasks)+1),
		Constraint: want,
		VerifyMode: verifyMode,
		Status:     "pending",
	}
	st.tasks = append(st.tasks, item)
	return item
}

type macroOutcome struct {
	blocked       bool
	blockReason   string
	highRisk      bool
	riskCategory  string
	riskKeyword   string
	riskNodeID    int
	summary       string
	traceExtra    map[string]any
	err           error
}

// execSearchMacro 通用搜索宏：自动定位搜索栏 -> 展开输入框 -> 清空输入并提交 -> 兜底点「搜索」按钮。
func (st *agentRunState) execSearchMacro(query, islandStep string) macroOutcome {
	query = strings.TrimSpace(query)
	if query == "" {
		return macroOutcome{blocked: true, blockReason: "search 动作缺少 query 参数"}
	}
	nodes := parseTreeNodes(screenTreeText(st.lastScreen))
	target, isEdit, ok := findSearchInputNode(nodes)
	if !ok {
		return macroOutcome{
			blocked:     true,
			blockReason: "当前页面未找到搜索框或搜索入口，请先点击搜索图标或返回首页后再调用 search",
		}
	}
	// 非 EditText（例如首页伪搜索栏）：先点击展开真实搜索输入页
	if !isEdit {
		beforeNodes := nodes
		beforeSc := st.lastScreen
		m, err := st.rpcCall("click", map[string]any{
			"node_id":        target.ID,
			"prefer_gesture": true,
			"return_tree":    true,
			"max_nodes":      agentActionMaxNodes,
			"_agent_step":    islandStep,
		})
		if err != nil {
			return macroOutcome{err: err}
		}
		if sc := extractScreenFromRPC(m); sc != nil {
			st.lastScreen = st.refetchFn(sc)
		}
		if st.skillObs != nil {
			st.skillObs.observeClick(beforeSc, target, beforeNodes, screenPackage(st.lastScreen))
		}
		nodes = parseTreeNodes(screenTreeText(st.lastScreen))
		if next, nextEdit, found := findSearchInputNode(nodes); found {
			target = next
			isEdit = nextEdit
		}
	}

	typeParams := map[string]any{
		"text":        query,
		"append":      false,
		"submit":      true,
		"return_tree": true,
		"max_nodes":   agentActionMaxNodes,
		"_agent_step": islandStep,
	}
	if isEdit {
		typeParams["node_id"] = target.ID
	}
	beforeTypeNodes := nodes
	m, err := st.rpcCall("type", typeParams)
	if err != nil {
		return macroOutcome{err: err}
	}
	if sc := extractScreenFromRPC(m); sc != nil {
		st.lastScreen = st.refetchFn(sc)
	}
	winChanged, _ := m["window_changed"].(bool)
	submitSent, hasSubmit := m["submit_sent"].(bool)
	if st.skillObs != nil {
		st.skillObs.observeSearchInput(target, beforeTypeNodes, query, hasSubmit && submitSent)
	}
	// 若输入法提交未触发跳转，自动查找屏幕中文字为「搜索/Search」的最小按钮点击一次
	if !winChanged || (hasSubmit && !submitSent) {
		afterNodes := parseTreeNodes(screenTreeText(st.lastScreen))
		fullRegion := [4]int{0, 0, 10000, 10000}
		if btn, found := findSmallestExactButton(afterNodes, fullRegion, []string{"搜索", "search", "找一找"}, []string{"search_btn", "btn_search"}); found {
			beforeBtnSc := st.lastScreen
			cm, cerr := st.rpcCall("click", map[string]any{
				"node_id":        btn.ID,
				"prefer_gesture": true,
				"return_tree":    true,
				"max_nodes":      agentActionMaxNodes,
				"_agent_step":    islandStep,
			})
			if cerr != nil {
				return macroOutcome{err: cerr}
			}
			if sc := extractScreenFromRPC(cm); sc != nil {
				st.lastScreen = st.refetchFn(sc)
			}
			if st.skillObs != nil {
				st.skillObs.observeClick(beforeBtnSc, btn, afterNodes, screenPackage(st.lastScreen))
			}
		}
	}
	return macroOutcome{
		summary:    fmt.Sprintf("search「%s」完成", clipRunes(query, 20)),
		traceExtra: map[string]any{"query": clipRunes(query, 30)},
	}
}

// execAddToCartMacro 通用加购宏：幂等账本拦截 -> 卡片目标绑定校验 -> 点击加购 -> 记入待核验账本。
func (st *agentRunState) execAddToCartMacro(act agentAction, islandStep string) macroOutcome {
	want := targetConstraint{
		Name:     firstNonEmpty(act.Target, act.Expect.Name, act.Text),
		Spec:     firstNonEmpty(act.Spec, act.Expect.Spec),
		Price:    firstNonEmpty(act.Price, act.Expect.Price),
		Quantity: act.Quantity,
	}
	if want.Quantity <= 0 {
		want.Quantity = 1
	}
	if want.empty() && !act.HasNodeID {
		return macroOutcome{blocked: true, blockReason: "add_to_cart 必须提供目标名称（target/spec/price）或 node_id"}
	}

	// 1. 幂等账本硬拦截：目标已达到期望数量或结果不确定时绝不盲目重复点击
	key := want.key()
	if key != "" {
		if le := st.ledger[key]; le != nil {
			if le.Status == "uncertain" {
				return macroOutcome{
					blocked:     true,
					blockReason: fmt.Sprintf("「%s」上次加购结果不确定，禁止盲目重试；请先进入购物车调用 verify_items 确认实际数量", want.display()),
				}
			}
			if (le.Status == "acted" || le.Status == "verified") && le.ExecutedCount >= want.Quantity {
				return macroOutcome{
					blocked:     true,
					blockReason: fmt.Sprintf("幂等拦截：「%s」已执行加购 %d 次（已达目标 %d 份），禁止重复加购；请继续下一件或进购物车 verify_items 核验", want.display(), le.ExecutedCount, want.Quantity),
				}
			}
		}
	}

	if isFilterPanelScreen(screenTreeText(st.lastScreen)) {
		return macroOutcome{
			blocked:     true,
			blockReason: "当前正处于筛选面板，禁止执行 add_to_cart；请先完成筛选并进入目标商品详情页",
		}
	}

	nodes := parseTreeNodes(screenTreeText(st.lastScreen))
	var (
		btn        treeNode
		cardRegion [4]int
		cardText   string
	)

	// 2. 目标绑定校验：无论是否传 node_id，都必须校验按钮所属卡片文案与名称/规格/价格一致
	if act.HasNodeID {
		found, ok := findTreeNodeByID(nodes, act.NodeID)
		if !ok {
			return macroOutcome{blocked: true, blockReason: fmt.Sprintf("当前屏幕未找到 node_id=%d，请重新检查屏幕树", act.NodeID)}
		}
		cardRegion = findCardRegionForNode(nodes, found)
		cardText = collectCardText(nodes, cardRegion)
		if !want.empty() {
			if okBind, reason := checkTargetBinding(cardText, want); !okBind {
				return macroOutcome{
					blocked:     true,
					blockReason: fmt.Sprintf("目标绑定失败（已阻止误加）：node %d 所在卡片校验未通过 — %s", act.NodeID, reason),
				}
			}
		}
		btn = found
	} else {
		regions := findMatchingCardRegions(nodes, want)
		if len(regions) == 0 {
			return macroOutcome{
				blocked:     true,
				blockReason: fmt.Sprintf("当前屏幕未找到满足「%s」的卡片（可能需滚动或核对规格/价格），绝不猜测点击", want.display()),
			}
		}
		if len(regions) > 1 {
			var cands []string
			for i, r := range regions {
				if i >= 3 {
					break
				}
				cands = append(cands, clipRunes(collectCardText(nodes, r), 40))
			}
			return macroOutcome{
				blocked:     true,
				blockReason: fmt.Sprintf("匹配到 %d 个候选卡片（%s），请指定更精确的 spec/price 或明确 node_id，绝不猜测点击", len(regions), strings.Join(cands, " / ")),
			}
		}
		cardRegion = regions[0]
		cardText = collectCardText(nodes, cardRegion)
		foundBtn, ok := findSmallestExactButton(
			nodes, cardRegion,
			[]string{"+", "＋", "加入购物车", "加购", "加入", "买", "选规格"},
			[]string{"add", "cart", "plus"},
		)
		if !ok {
			return macroOutcome{
				blocked:     true,
				blockReason: fmt.Sprintf("已定位卡片「%s」，但未找到明确的加购按钮，请指定该卡片内加购按钮的 node_id", clipRunes(cardText, 40)),
			}
		}
		btn = foundBtn
	}

	// 跨轮防重：若目标商品卡片本身已显示在购数量（如搜索页已显示 "- 1 +" 或数量角标）且已达目标，跳过重复点击
	if curQty, hasQty := extractCardQuantity(nodes, cardRegion); hasQty && curQty >= want.Quantity {
		task := st.ensureTask(want, "cart")
		task.Status = "acted"
		task.Evidence = fmt.Sprintf("卡片已显示在购数量=%d（已达目标 %d，跳过重复加购，待购物车核验）", curQty, want.Quantity)
		if key != "" {
			st.ledger[key] = &ledgerEntry{
				Key: key, Target: want.display(), Action: "add_to_cart",
				TargetQty: want.Quantity, ExecutedCount: curQty,
				Status: "acted", LastCardText: clipRunes(cardText, 80), LastEvidence: task.Evidence,
			}
		}
		return macroOutcome{
			summary:    fmt.Sprintf("add_to_cart「%s」卡片已有 %d 份（已达目标 %d，跳过重复加购），请进购物车 verify_items 核验", want.display(), curQty, want.Quantity),
			traceExtra: map[string]any{"target": want.display(), "skipped_duplicate": true, "existing_qty": curQty},
		}
	}

	// 高风险安全红线校验（防止误点立即购买/去结算/付款）
	if cat, kw, risky := matchRiskKeywords(btn.RawLine); risky {
		return macroOutcome{highRisk: true, riskCategory: cat, riskKeyword: kw, riskNodeID: btn.ID}
	}

	// 3. 计算本次还需要点击的次数（幂等补齐）
	already := 0
	if key != "" && st.ledger[key] != nil && (st.ledger[key].Status == "acted" || st.ledger[key].Status == "verified") {
		already = st.ledger[key].ExecutedCount
	}
	clicksNeeded := want.Quantity - already
	if clicksNeeded < 1 {
		clicksNeeded = 1
	}
	if clicksNeeded > 5 {
		clicksNeeded = 5
	}

	clicked := 0
	toastSeen := false
	curBtnID := btn.ID
	beforeAddTree := screenTreeText(st.lastScreen)
	for i := 0; i < clicksNeeded; i++ {
		m, err := st.rpcCall("click", map[string]any{
			"node_id":        curBtnID,
			"prefer_gesture": true,
			"return_tree":    true,
			"max_nodes":      agentActionMaxNodes,
			"_agent_step":    islandStep,
		})
		if err != nil {
			if st.anyUnknown && key != "" {
				st.ledger[key] = &ledgerEntry{
					Key: key, Target: want.display(), Action: "add_to_cart",
					TargetQty: want.Quantity, ExecutedCount: already + clicked,
					Status: "uncertain", LastCardText: clipRunes(cardText, 80),
				}
			}
			return macroOutcome{err: err}
		}
		if ec, _ := m["error_code"].(string); ec != "" {
			return macroOutcome{
				blocked:     true,
				blockReason: fmt.Sprintf("加购点击失败(%s)，已执行 %d 次，请检查屏幕后再决定", ec, clicked),
			}
		}
		clicked++
		if sc := extractScreenFromRPC(m); sc != nil {
			st.lastScreen = st.refetchFn(sc)
		}
		afterAddTree := screenTreeText(st.lastScreen)
		if hasAddToCartSuccessSignal(afterAddTree) {
			toastSeen = true
		}
		// 若点击加购后弹出了 SKU 规格选择窗（或弹窗仍未关闭），绝不能假报「已加购」或提前写入账本！
		if isSkuPickerOpened(beforeAddTree, afterAddTree) || isSkuPickerScreen(afterAddTree) {
			if !hasAddToCartSuccessSignal(afterAddTree) {
				return macroOutcome{
					summary: fmt.Sprintf("add_to_cart「%s」已打开规格选择弹窗（尚未提交加购），请选定规格并点击「确定/确认加入购物车」", want.display()),
					traceExtra: map[string]any{
						"target":          want.display(),
						"card":            clipRunes(cardText, 60),
						"sku_picker_open": true,
						"add_submitted":   false,
						"verified":        false,
					},
				}
			}
		}
		beforeAddTree = afterAddTree
		// 若需连点多次，下一轮在最新树重新绑定同一卡片上的 + 按钮
		if i+1 < clicksNeeded {
			nextNodes := parseTreeNodes(afterAddTree)
			nextRegs := findMatchingCardRegions(nextNodes, want)
			if len(nextRegs) != 1 {
				break
			}
			nb, ok := findSmallestExactButton(nextNodes, nextRegs[0], []string{"+", "＋", "增加"}, []string{"add", "plus"})
			if !ok {
				break
			}
			curBtnID = nb.ID
		}
	}

	// 4. 写入幂等账本与待核验任务状态（注意：点击 sent 仅标记为 acted，仍需在购物车明细页核验才可 verified）
	task := st.ensureTask(want, "cart")
	task.Status = "acted"
	task.Evidence = fmt.Sprintf("已加购 %d 次（待购物车明细核验）；卡片：%s", already+clicked, clipRunes(cardText, 60))
	if key != "" {
		st.ledger[key] = &ledgerEntry{
			Key:           key,
			Target:        want.display(),
			Action:        "add_to_cart",
			TargetQty:     want.Quantity,
			ExecutedCount: already + clicked,
			Status:        "acted",
			LastCardText:  clipRunes(cardText, 80),
			LastEvidence:  task.Evidence,
		}
	}
	st.recordFinding(fmt.Sprintf("已加购(待核验)：%s（卡片：%s）", want.display(), clipRunes(cardText, 50)))

	extra := map[string]any{
		"target":        want.display(),
		"card":          clipRunes(cardText, 60),
		"add_submitted": true,
		"verified":      false,
	}
	if toastSeen {
		extra["add_toast_seen"] = true
	}
	return macroOutcome{
		summary:    fmt.Sprintf("add_to_cart「%s」x%d（已绑定卡片，待进购物车核验）", want.display(), already+clicked),
		traceExtra: extra,
	}
}

// execSetQuantityMacro 通用改数量宏：读取目标卡片当前数量，按差值点击卡片内最小面积 +/- 按钮并验证新数量。
func (st *agentRunState) execSetQuantityMacro(act agentAction, islandStep string) macroOutcome {
	want := targetConstraint{
		Name:     firstNonEmpty(act.Target, act.Expect.Name, act.Text),
		Spec:     firstNonEmpty(act.Spec, act.Expect.Spec),
		Price:    firstNonEmpty(act.Price, act.Expect.Price),
		Quantity: act.Quantity,
	}
	if want.Quantity == 0 {
		return st.execDeleteItemMacro(act, islandStep)
	}
	if want.Quantity < 0 {
		return macroOutcome{blocked: true, blockReason: "set_quantity 需要 >= 0 的 quantity"}
	}
	nodes := parseTreeNodes(screenTreeText(st.lastScreen))
	regions := filterCartCandidateRegions(nodes, findMatchingCardRegionsOpts(nodes, want, true))
	if len(regions) == 0 {
		return macroOutcome{blocked: true, blockReason: fmt.Sprintf("当前页未找到「%s」，无法调整数量", want.display())}
	}
	if len(regions) > 1 {
		return macroOutcome{blocked: true, blockReason: fmt.Sprintf("当前页匹配到 %d 个「%s」候选，请提供更精确 spec/price", len(regions), want.display())}
	}
	curQty, qtyNode, hasQty := extractCardQuantityNode(nodes, regions[0])
	if hasQty && curQty == want.Quantity {
		task := st.ensureTask(want, "cart")
		task.Status = "verified"
		task.Evidence = fmt.Sprintf("当前数量已为 %d", curQty)
		if key := want.key(); key != "" {
			st.ledger[key] = &ledgerEntry{
				Key: key, Target: want.display(), Action: "set_quantity",
				TargetQty: want.Quantity, ExecutedCount: curQty,
				Status: "verified", LastEvidence: task.Evidence,
			}
		}
		return macroOutcome{summary: fmt.Sprintf("set_quantity「%s」已为 %d（无需操作）", want.display(), curQty)}
	}
	if !hasQty {
		// 兜底：若模型显式传了卡片内 +/- 按钮的 node_id，允许点击一次再重新读数，避免因折叠树读不到数字而卡死
		if act.HasNodeID {
			if b, ok := findTreeNodeByID(nodes, act.NodeID); ok {
				m, err := st.rpcCall("click", map[string]any{
					"node_id":        b.ID,
					"prefer_gesture": true,
					"return_tree":    true,
					"max_nodes":      agentActionMaxNodes,
					"_agent_step":    islandStep,
				})
				if err != nil {
					return macroOutcome{err: err}
				}
				if sc := extractScreenFromRPC(m); sc != nil {
					st.lastScreen = st.refetchFn(sc)
				}
				return macroOutcome{summary: fmt.Sprintf("set_quantity「%s」已点 node %d 调整数量，请 verify_items 复核", want.display(), b.ID)}
			}
		}
		return macroOutcome{blocked: true, blockReason: fmt.Sprintf("未在「%s」卡片中读取到当前数量，请先进入购物车明细页或指定卡片内 -/+ 按钮的 node_id", want.display())}
	}

	diff := want.Quantity - curQty
	maxClicks := absInt(diff) + 1
	if maxClicks > 6 {
		maxClicks = 6
	}
	for i := 0; i < maxClicks; i++ {
		if curQty == want.Quantity {
			break
		}
		var labels, hints []string
		wantPlus := want.Quantity > curQty
		if wantPlus {
			labels = []string{"+", "＋", "增加", "增加数量", "数量加", "加", "加1", "加一", "增加1件"}
			hints = []string{"plus", "add", "inc"}
		} else {
			labels = []string{"-", "－", "−", "减少", "减少数量", "数量减", "减", "减1", "减一", "减少1件"}
			hints = []string{"minus", "sub", "dec"}
		}
		btn, ok := findSmallestExactButton(nodes, regions[0], labels, hints)
		if !ok {
			// 兜底：无文字纯图标步进器（与数量数字同一水平行、紧邻左侧减号/右侧加号）
			btn, ok = findStepperButtonNearQuantity(nodes, regions[0], qtyNode, wantPlus)
		}
		if !ok {
			return macroOutcome{blocked: true, blockReason: fmt.Sprintf("未在「%s」卡片内找到明确的数量加/减按钮", want.display())}
		}
		m, err := st.rpcCall("click", map[string]any{
			"node_id":        btn.ID,
			"prefer_gesture": true,
			"return_tree":    true,
			"max_nodes":      agentActionMaxNodes,
			"_agent_step":    islandStep,
		})
		if err != nil {
			return macroOutcome{err: err}
		}
		if sc := extractScreenFromRPC(m); sc != nil {
			st.lastScreen = st.refetchFn(sc)
		}
		nodes = parseTreeNodes(screenTreeText(st.lastScreen))
		regions = filterCartCandidateRegions(nodes, findMatchingCardRegionsOpts(nodes, want, true))
		if len(regions) == 0 {
			break
		}
		if nextQty, nextNode, okQty := extractCardQuantityNode(nodes, regions[0]); okQty {
			curQty = nextQty
			qtyNode = nextNode
		}
	}

	verified := curQty == want.Quantity
	status := "acted"
	if verified {
		status = "verified"
	}
	ev := fmt.Sprintf("调整数量后实际=%d（期望=%d）", curQty, want.Quantity)
	task := st.ensureTask(want, "cart")
	task.Status = status
	task.Evidence = ev
	if key := want.key(); key != "" {
		st.ledger[key] = &ledgerEntry{
			Key: key, Target: want.display(), Action: "set_quantity",
			TargetQty: want.Quantity, ExecutedCount: curQty,
			Status: status, LastEvidence: ev,
		}
	}
	st.recordFinding(fmt.Sprintf("数量调整「%s」：%s", want.display(), ev))
	return macroOutcome{
		summary:    fmt.Sprintf("set_quantity「%s」%s", want.display(), ev),
		traceExtra: map[string]any{"target": want.display(), "actual_qty": curQty, "verified": verified},
	}
}

// execDeleteItemMacro 通用删除宏：在目标卡片内仅点击面积最小、文字精确为「删除/移除」的按钮，并核验操作后目标消失。
func (st *agentRunState) execDeleteItemMacro(act agentAction, islandStep string) macroOutcome {
	want := targetConstraint{
		Name:  firstNonEmpty(act.Target, act.Expect.Name, act.Text),
		Spec:  firstNonEmpty(act.Spec, act.Expect.Spec),
		Price: firstNonEmpty(act.Price, act.Expect.Price),
	}
	if want.empty() {
		return macroOutcome{blocked: true, blockReason: "delete_item 必须指定要删除的目标名称（target/spec/price）"}
	}
	nodes := parseTreeNodes(screenTreeText(st.lastScreen))
	regions := findMatchingCardRegionsOpts(nodes, want, true)
	if len(regions) == 0 {
		return macroOutcome{
			blocked:     true,
			blockReason: fmt.Sprintf("当前页未找到要删除的目标「%s」（可能已删除或不在当前屏）", want.display()),
		}
	}
	if len(regions) > 1 {
		return macroOutcome{
			blocked:     true,
			blockReason: fmt.Sprintf("匹配到 %d 个「%s」候选卡片，请补充 spec/price 以唯一锁定要删除的项", len(regions), want.display()),
		}
	}

	cardText := collectCardText(nodes, regions[0])
	btn, ok := findSmallestExactButton(
		nodes, regions[0],
		[]string{"删除", "移除", "移出", "delete", "remove"},
		[]string{"delete", "remove", "del"},
	)
	if !ok {
		return macroOutcome{
			blocked:     true,
			blockReason: fmt.Sprintf("在「%s」卡片内未找到精确文字为「删除/移除」的小按钮（绝不盲点整行卡片）；请先点击页面「编辑/管理」或左滑露出删除按钮", clipRunes(cardText, 40)),
		}
	}
	if cat, kw, risky := matchRiskKeywords(btn.RawLine); risky {
		return macroOutcome{highRisk: true, riskCategory: cat, riskKeyword: kw, riskNodeID: btn.ID}
	}

	m, err := st.rpcCall("click", map[string]any{
		"node_id":        btn.ID,
		"prefer_gesture": true,
		"return_tree":    true,
		"max_nodes":      agentActionMaxNodes,
		"_agent_step":    islandStep,
	})
	if err != nil {
		return macroOutcome{err: err}
	}
	if sc := extractScreenFromRPC(m); sc != nil {
		st.lastScreen = st.refetchFn(sc)
	}

	// 操作后快照验证：目标是否已从列表真正消失（而不是误点进了详情页）
	afterNodes := parseTreeNodes(screenTreeText(st.lastScreen))
	stillThere := len(findMatchingCardRegionsOpts(afterNodes, want, true)) > 0
	if stillThere {
		// 若弹出了确认框中的单个“删除/确定”按钮（非“确认删除/清空购物车”等高风险词），提示模型处理
		return macroOutcome{
			summary: fmt.Sprintf("已点「删除」但「%s」仍在页面中（可能有二次确认弹窗或未生效），请检查最新屏幕", want.display()),
			traceExtra: map[string]any{
				"target":   want.display(),
				"verified": false,
			},
		}
	}

	if key := want.key(); key != "" {
		st.ledger[key] = &ledgerEntry{
			Key:           key,
			Target:        want.display(),
			Action:        "delete_item",
			TargetQty:     0,
			ExecutedCount: 0,
			Status:        "rolled_back",
			LastCardText:  clipRunes(cardText, 80),
			LastEvidence:  "已删除并在操作后快照确认目标消失",
		}
	}
	st.recordFinding(fmt.Sprintf("已验证删除：%s（目标已从列表消失）", want.display()))
	return macroOutcome{
		summary: fmt.Sprintf("delete_item「%s」已验证消失", want.display()),
		traceExtra: map[string]any{
			"target":   want.display(),
			"verified": true,
		},
	}
}

// execVerifyItemsMacro 通用结果核验宏：优先在当前屏幕直接核验（避免盲目 read_list 把购物车滚飞到底部换购区），仅存在缺失项时才滚动补查。
func (st *agentRunState) execVerifyItemsMacro(islandStep string) (macroOutcome, string) {
	if unreadable, detail := detectUnreadableEmptyScreen(st.lastScreen); unreadable {
		return macroOutcome{
			blocked: true,
			blockReason: fmt.Sprintf(
				"当前页面不可读（%s），无法通过无障碍树核验购物车明细；请直接输出 need_user（系统将自动附带当前页截图供云端视觉核验），或若尚未加购请先 back 返回上一页",
				detail,
			),
		}, ""
	}
	nodes := parseTreeNodes(screenTreeText(st.lastScreen))
	verified, missing, mismatches := verifyItemsAgainstScreen(nodes, nil, st.tasks, st.ledger)

	// 只有当前屏仍有未找到的目标、且页面可滚动时，才用 read_list 向下覆盖跨屏长购物车
	if len(missing) > 0 {
		hasScroll := false
		for _, n := range nodes {
			if n.Scrollable {
				hasScroll = true
				break
			}
		}
		if hasScroll {
			if m, err := st.rpcCall("read_list", map[string]any{"max_scrolls": 2, "_agent_step": islandStep}); err == nil {
				if rawItems, ok := m["items"].([]any); ok {
					if len(rawItems) > agentMaxCollected {
						rawItems = rawItems[:agentMaxCollected]
					}
					st.collectedItems = rawItems
					st.collectedJSON = clipRunes(string(compactJSON(rawItems)), agentMaxItemsChars)
				}
				if sc := extractScreenFromRPC(m); sc != nil {
					st.lastScreen = st.refetchFn(sc)
					nodes = parseTreeNodes(screenTreeText(st.lastScreen))
				}
			}
			verified2, missing2, mismatches2 := verifyItemsAgainstScreen(nodes, st.collectedItems, st.tasks, st.ledger)
			seenV := map[string]bool{}
			for _, v := range verified {
				seenV[v] = true
			}
			for _, v := range verified2 {
				if !seenV[v] {
					seenV[v] = true
					verified = append(verified, v)
				}
			}
			missing = missing2
			mismatches = mismatches2
		}
	}

	for _, v := range verified {
		st.recordFinding("核验通过：" + v)
	}
	feedback := ""
	if len(mismatches) > 0 {
		feedback = "核验发现异常项（必须回滚修正）：" + strings.Join(mismatches, "；") + "。请用 delete_item 删除误加项或用 set_quantity 改回目标数量，然后再 verify_items。"
	} else if len(missing) > 0 {
		feedback = "核验尚未在当前页看到以下目标：" + strings.Join(missing, "、") + "。请确认是否在购物车明细页（可向上滚动回到商品区），或继续补齐缺失项。"
	} else if len(st.tasks) > 0 {
		feedback = "全部结构化任务已通过真实名称、价格与数量核验！请立即在下一步输出 {\"action\":\"done\",\"summary\":\"...\"} 结束任务，严禁再次调用 verify_items。"
	}
	return macroOutcome{
		summary: fmt.Sprintf("verify_items：通过 %d，缺失 %d，异常 %d", len(verified), len(missing), len(mismatches)),
		traceExtra: map[string]any{
			"verified_count": len(verified),
			"missing_count":  len(missing),
			"mismatch_count": len(mismatches),
		},
	}, feedback
}

func firstNonEmpty(vals ...string) string {
	for _, v := range vals {
		if s := strings.TrimSpace(v); s != "" {
			return s
		}
	}
	return ""
}

// parseInitialTasks 将 MCP 入参 tasks 数组解析为结构化 checklist。
func parseInitialTasks(raw any) ([]*agentTaskItem, error) {
	if raw == nil {
		return nil, nil
	}
	list, ok := raw.([]any)
	if !ok {
		return nil, fmt.Errorf("tasks must be an array")
	}
	var out []*agentTaskItem
	for i, item := range list {
		m, ok := item.(map[string]any)
		if !ok || m == nil {
			return nil, fmt.Errorf("tasks[%d] must be an object", i)
		}
		name := strings.TrimSpace(firstNonEmpty(fmtString(m["name"]), fmtString(m["target"])))
		if name == "" {
			return nil, fmt.Errorf("tasks[%d] requires name", i)
		}
		qty := 1
		if q, okQ := asInt64(m["quantity"]); okQ && q > 0 {
			qty = int(q)
		}
		mode := strings.TrimSpace(fmtString(m["verify_mode"]))
		if mode == "" {
			mode = "cart"
		}
		out = append(out, &agentTaskItem{
			ID: fmt.Sprintf("t%d", i+1),
			Constraint: targetConstraint{
				Name:     name,
				Spec:     strings.TrimSpace(fmtString(m["spec"])),
				Price:    strings.TrimSpace(fmtString(m["price"])),
				Quantity: qty,
			},
			VerifyMode: mode,
			Status:     "pending",
		})
	}
	return out, nil
}
