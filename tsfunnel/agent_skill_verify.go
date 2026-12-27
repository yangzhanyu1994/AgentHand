package main

import (
	"encoding/json"
	"regexp"
	"strings"
)

// stripNavBadgeLabel 剥离常见导航入口文本上的角标数字/括号计数（如 "我买到的 12"、"待收货(2)"、"我的 3"）。
func stripNavBadgeLabel(raw string) string {
	s := strings.ToLower(strings.TrimSpace(raw))
	if s == "" {
		return ""
	}
	// 去除括号内纯数字角标（中/英文括号）
	var out strings.Builder
	inParen := false
	parenBuf := strings.Builder{}
	flushParen := func() {
		if parenBuf.Len() == 0 {
			return
		}
		inner := strings.TrimSpace(parenBuf.String())
		allDigits := inner != ""
		for _, r := range inner {
			if r < '0' || r > '9' {
				if r != '+' {
					allDigits = false
					break
				}
			}
		}
		if !allDigits {
			out.WriteString("(")
			out.WriteString(inner)
			out.WriteString(")")
		}
		parenBuf.Reset()
	}
	for _, r := range s {
		switch r {
		case '(', '（', '[', '【':
			if inParen {
				flushParen()
			}
			inParen = true
		case ')', '）', ']', '】':
			if inParen {
				flushParen()
				inParen = false
			}
		default:
			if inParen {
				parenBuf.WriteRune(r)
			} else {
				out.WriteRune(r)
			}
		}
	}
	if inParen {
		flushParen()
	}
	cleaned := strings.TrimSpace(out.String())
	// 按常见分隔符取非纯数字字段拼接，剥离尾部角标数字
	parts := strings.FieldsFunc(cleaned, func(r rune) bool {
		return r == ' ' || r == '\t' || r == '\n' || r == '|' || r == '·' || r == '•'
	})
	var kept []string
	for _, p := range parts {
		p = strings.TrimSpace(p)
		if p == "" {
			continue
		}
		isBadge := true
		for _, r := range p {
			if (r < '0' || r > '9') && r != '+' && r != '条' && r != '个' && r != '件' && r != '单' {
				isBadge = false
				break
			}
		}
		if !isBadge {
			kept = append(kept, p)
		}
	}
	return strings.Join(kept, " ")
}

// classifySkillNavSlot 将控件映射为脱敏封闭导航槽位枚举（零动态文本/零隐私），
// 用于解决底栏 Tab 与个人中心订单状态入口共用 res_id 时的唯一定位歧义。
func classifySkillNavSlot(n treeNode) string {
	lbl := stripNavBadgeLabel(n.label())
	if lbl == "" {
		return ""
	}
	switch lbl {
	case "我的", "个人中心", "我的淘宝", "我的京东", "我的闲鱼", "账号", "我", "me", "mine", "profile", "account":
		return "mine"
	case "首页", "主页", "home":
		return "home"
	case "我的订单", "全部订单", "订单", "订单中心", "订单列表", "我买到的", "已买到", "已买到的", "查看全部订单", "查看全部", "my orders", "orders":
		return "orders"
	case "待收货", "待收货/使用", "配送中", "运输中", "to receive", "receiving":
		return "orders_receiving"
	case "待发货", "to ship":
		return "orders_unshipped"
	case "待付款", "待支付", "to pay", "unpaid":
		return "orders_unpaid"
	case "待评价", "评价", "to review":
		return "orders_review"
	case "退换/售后", "退款/售后", "退换售后", "售后", "after sale", "refund":
		return "orders_after_sale"
	case "收件箱", "邮箱", "全部邮件", "邮件", "inbox", "mail":
		return "inbox"
	case "消息", "消息中心", "通知", "messages":
		return "messages"
	case "购物车", "cart":
		return "cart"
	case "搜索", "search", "找一找":
		return "search"
	case "全部", "all":
		return "all"
	}
	// 兼容带轻微前缀/后缀的订单导航标签（如 "我买到的订单"、"待收货/待使用"、"我的 订单"）
	if strings.Contains(lbl, "待收货") && len([]rune(lbl)) <= 8 {
		return "orders_receiving"
	}
	if (strings.Contains(lbl, "我的订单") || strings.Contains(lbl, "全部订单") || strings.Contains(lbl, "我买到的")) && len([]rune(lbl)) <= 10 {
		return "orders"
	}
	if (strings.Contains(lbl, "退换") || strings.Contains(lbl, "退款")) && strings.Contains(lbl, "售后") && len([]rune(lbl)) <= 8 {
		return "orders_after_sale"
	}
	return ""
}

// classifySkillNodeRole 将无障碍树节点归类为封闭枚举角色，绝不保存具体动态文本。
func classifySkillNodeRole(n treeNode) string {
	cls := strings.ToLower(n.Class)
	res := strings.ToLower(sanitizeSkillResID(n.ResID))
	label := strings.ToLower(strings.TrimSpace(n.label()))
	slot := classifySkillNavSlot(n)

	if n.Editable || strings.Contains(cls, "edittext") || strings.Contains(cls, "autocompletetextview") {
		if strings.Contains(res, "search") || strings.Contains(res, "query") ||
			strings.Contains(label, "搜索") || strings.Contains(label, "search") ||
			strings.Contains(strings.ToLower(n.Hint), "搜索") || strings.Contains(strings.ToLower(n.Hint), "search") {
			return "search_editor"
		}
		return "search_editor"
	}
	if strings.Contains(res, "search") && !n.Editable {
		if strings.Contains(res, "btn") || strings.Contains(res, "submit") || strings.Contains(res, "go") ||
			label == "搜索" || label == "search" || label == "找一找" {
			return "button"
		}
		return "search_entry"
	}
	if strings.Contains(cls, "recyclerview") || strings.Contains(cls, "listview") ||
		strings.Contains(cls, "scrollview") || strings.Contains(res, "list") {
		return "list"
	}
	if strings.Contains(res, "tab") || strings.Contains(cls, "tab") {
		return "tab"
	}
	if strings.Contains(res, "nav") || strings.Contains(res, "menu") || strings.Contains(res, "mine") ||
		strings.Contains(res, "order") || strings.Contains(res, "inbox") {
		if n.Clickable {
			return "nav_item"
		}
		return "header"
	}
	if strings.Contains(res, "title") || strings.Contains(res, "header") || strings.Contains(res, "toolbar") {
		return "header"
	}
	if slot != "" && slot != "search" && (n.Clickable || strings.Contains(cls, "button") || strings.Contains(cls, "textview") || strings.Contains(cls, "view")) {
		return "nav_item"
	}
	if n.Clickable || strings.Contains(cls, "button") || strings.Contains(cls, "imagebutton") {
		if strings.Contains(label, "搜索") || strings.Contains(label, "search") {
			if strings.HasPrefix(label, "搜索") && len([]rune(label)) > 3 {
				return "search_entry"
			}
			return "button"
		}
		return "button"
	}
	return "container"
}

// buildSkillTargetFromNode 从无障碍节点提取完全脱敏的结构目标（不含坐标、node_id、动态文本）。
func buildSkillTargetFromNode(n treeNode, all []treeNode) skillTarget {
	role := classifySkillNodeRole(n)
	t := skillTarget{
		ResID:    sanitizeSkillResID(n.ResID),
		Role:     role,
		Editable: n.Editable,
		NavSlot:  classifySkillNavSlot(n),
	}
	// 推断最小包含父容器角色与稳定资源 ID
	var parent *treeNode
	bestArea := int(^uint(0) >> 1)
	for i := range all {
		cand := &all[i]
		if cand.ID == n.ID || cand.area() <= n.area() {
			continue
		}
		if cand.contains(n) && cand.area() < bestArea {
			bestArea = cand.area()
			parent = cand
		}
	}
	if parent != nil {
		t.ParentRole = classifySkillNodeRole(*parent)
		t.ParentResID = sanitizeSkillResID(parent.ResID)
		sibSeen := map[string]bool{}
		for _, other := range all {
			if other.ID == n.ID || other.ID == parent.ID || !parent.contains(other) {
				continue
			}
			r := classifySkillNodeRole(other)
			if r != "" && !sibSeen[r] && len(t.SiblingRoles) < 4 {
				sibSeen[r] = true
				t.SiblingRoles = append(t.SiblingRoles, r)
			}
		}
	}
	return t
}

// locateSkillTarget 在最新无障碍树中按稳定结构特征唯一定位目标节点。
// 硬规则：必须可见、角色相符、且存在唯一明确胜者；任何歧义（多候选同分或无稳定区分）都返回 ambiguous=true。
func locateSkillTarget(nodes []treeNode, target skillTarget) (matched treeNode, found bool, ambiguous bool) {
	if len(nodes) == 0 || target.Role == "" {
		return treeNode{}, false, false
	}
	wantRes := strings.ToLower(sanitizeSkillResID(target.ResID))
	wantParentRes := strings.ToLower(sanitizeSkillResID(target.ParentResID))

	type scored struct {
		node  treeNode
		score int
	}
	var cands []scored
	for _, n := range nodes {
		if n.width() <= 0 || n.height() <= 0 {
			continue
		}
		role := classifySkillNodeRole(n)
		roleOK := role == target.Role ||
			(target.Role == "search_entry" && (role == "button" || role == "search_editor")) ||
			(target.Role == "nav_item" && (role == "button" || role == "tab")) ||
			(target.Role == "tab" && (role == "nav_item" || role == "button")) ||
			(target.Role == "button" && (role == "nav_item" || role == "tab"))
		if !roleOK {
			continue
		}
		if target.Editable && !n.Editable {
			continue
		}
		nodeRes := strings.ToLower(sanitizeSkillResID(n.ResID))
		nodeSlot := classifySkillNavSlot(n)
		score := 0
		if target.NavSlot != "" {
			// 有明确脱敏导航槽位时：槽位冲突的兄弟按钮（如要找 mine 却遇到 home/cart）直接排除
			if nodeSlot != "" && nodeSlot != target.NavSlot {
				continue
			}
			if nodeSlot == target.NavSlot {
				score += 120
			} else if wantRes == "" {
				// 无稳定 res_id 且要求明确导航槽位时，必须槽位精确命中，绝不盲点无槽位控件
				continue
			}
		}
		if wantRes != "" {
			if nodeRes == "" || nodeRes != wantRes {
				// 当有稳定 nav_slot 精确命中且当前页 res_id 因热更新缺失/变化时，不因 res_id 丢失误杀唯一导航入口
				if target.NavSlot == "" || nodeSlot != target.NavSlot {
					continue
				}
			} else {
				score += 100
			}
		} else if target.NavSlot == "" {
			// 无稳定资源 ID 且无导航槽位时要求角色完全一致，且仅在整屏同角色唯一或父容器锚定唯一时允许匹配
			if role != target.Role {
				continue
			}
			score += 20
		}
		if n.Clickable {
			score += 5
		}
		if target.Role == role {
			score += 15
		}
		if target.ParentRole != "" || wantParentRes != "" {
			parentMatched := false
			for _, p := range nodes {
				if p.ID == n.ID || p.area() <= n.area() || !p.contains(n) {
					continue
				}
				pRole := classifySkillNodeRole(p)
				pRes := strings.ToLower(sanitizeSkillResID(p.ResID))
				if wantParentRes != "" && pRes == wantParentRes {
					score += 40
					parentMatched = true
					break
				}
				if target.ParentRole != "" && pRole == target.ParentRole {
					score += 15
					parentMatched = true
				}
			}
			if wantParentRes != "" && !parentMatched {
				continue
			}
		}
		cands = append(cands, scored{node: n, score: score})
	}
	if len(cands) == 0 {
		return treeNode{}, false, false
	}
	if len(cands) == 1 {
		return cands[0].node, true, false
	}
	// 找最高分，必须有唯一胜者（最高分严格高于次高分）
	bestIdx := 0
	secondBest := -1
	for i := 1; i < len(cands); i++ {
		if cands[i].score > cands[bestIdx].score {
			secondBest = cands[bestIdx].score
			bestIdx = i
		} else if cands[i].score > secondBest {
			secondBest = cands[i].score
		}
	}
	if cands[bestIdx].score == secondBest {
		return treeNode{}, false, true
	}
	return cands[bestIdx].node, true, false
}

// detectCaptureObstruction 检测目标页是否被调查弹窗、广告、权限框、登录/身份验证或受保护窗口遮挡。
// 返回 (captureState, detail)；captureState 为空表示无阻断遮挡。
func detectCaptureObstruction(screen map[string]any, expectedPkg string) (string, string) {
	if screen == nil {
		return "target_unverified", "missing_screen"
	}
	if errCode, _ := screen["error_code"].(string); errCode != "" {
		switch errCode {
		case "protected_app", "protected_ui", "blocked_app":
			return "protected", errCode
		case "display_mismatch", "virtual_display_not_active", "virtual_display_unavailable":
			return "display_mismatch", errCode
		case "paused", "revoked":
			return "revoked", errCode
		case "permission", "insufficient_scope":
			return "denied", errCode
		}
	}
	curPkg := screenPackage(screen)
	if curPkg != "" && isForbiddenSkillPackage(curPkg) {
		return "protected", "forbidden_package"
	}
	if expectedPkg != "" && curPkg != "" && !strings.EqualFold(curPkg, expectedPkg) {
		// 切到权限弹窗/系统认证/其他应用
		if strings.Contains(strings.ToLower(curPkg), "permission") ||
			strings.Contains(strings.ToLower(curPkg), "biometric") ||
			strings.Contains(strings.ToLower(curPkg), "auth") {
			return "obstructed", "system_auth_or_permission_overlay"
		}
		return "obstructed", "window_switched_away"
	}
	tree := screenTreeText(screen)
	nodes := parseTreeNodes(tree)
	for _, n := range nodes {
		if isPasswordLikeNode(n) {
			return "protected", "password_or_auth_field"
		}
	}
	lowerTree := strings.ToLower(tree)
	// 调查问卷/满意度弹窗/广告弹窗/登录认证页遮挡特征
	obstructMarkers := []string{
		"满意度调查", "问卷调查", "用户体验调研", "参与调研", "评价我们的服务", "邀请您参与",
		"survey", "questionnaire", "feedback dialog", "rate our app",
		"请先登录", "短信验证码登录", "密码登录", "一键登录", "安全验证", "人机验证", "滑动验证",
		"sign in", "verify your identity", "two-factor", "captcha",
	}
	for _, m := range obstructMarkers {
		if strings.Contains(lowerTree, m) {
			return "obstructed", "dialog_or_auth_obstruction"
		}
	}
	// 检查是否明显是半屏/全屏弹窗（带“跳过/暂不/关闭问卷”且同时含弹窗特征）
	for _, n := range nodes {
		res := strings.ToLower(n.ResID)
		if strings.Contains(res, "survey") || strings.Contains(res, "questionnaire") ||
			strings.Contains(res, "popup_ad") || strings.Contains(res, "dialog_auth") {
			return "obstructed", "overlay_dialog_detected"
		}
	}
	return "", ""
}

func isPasswordLikeNode(n treeNode) bool {
	res := strings.ToLower(n.ResID)
	lbl := strings.ToLower(n.label() + " " + n.Hint)
	if n.Editable && (strings.Contains(res, "password") || strings.Contains(res, "passwd") ||
		strings.Contains(res, "otp") || strings.Contains(res, "verify_code") ||
		strings.Contains(lbl, "密码") || strings.Contains(lbl, "验证码") ||
		strings.Contains(lbl, "password") || strings.Contains(lbl, "passcode")) {
		return true
	}
	return false
}

func isScreenStillLoading(screen map[string]any) bool { return loadingMarker(screen) != "" }
func loadingMarker(screen map[string]any) string {
	tree := screenTreeText(screen)
	for _, m := range []string{"正在加载", "努力加载", "加载中", "loading...", "please wait"} {
		if strings.Contains(tree, m) {
			return m
		}
	}
	// Preserve the original case when asking Android to wait for text disappearance.
	return englishLoadingMarker.FindString(tree)
}

var englishLoadingMarker = regexp.MustCompile(`(?i)loading\.\.\.|please wait`)

// verifyTargetPageReached 核实当前屏幕是否确为目标只读/截图页。
// 硬底线：空树、仅任意滚动容器、仅包名相同均绝不能单独证明到达目标！
func verifyTargetPageReached(screen map[string]any, expectedPkg, pageKey string, anchors []skillTarget, navigatedFromVerifiedEntry bool) (bool, string) {
	if screen == nil {
		return false, "missing_screen"
	}
	if state, detail := detectCaptureObstruction(screen, expectedPkg); state != "" {
		return false, state + ":" + detail
	}
	curPkg := screenPackage(screen)
	if expectedPkg != "" && (curPkg == "" || !strings.EqualFold(curPkg, expectedPkg)) {
		return false, "package_mismatch"
	}
	tree := strings.TrimSpace(screenTreeText(screen))
	nodes := parseTreeNodes(tree)
	if len(nodes) == 0 {
		return false, "empty_tree_unverified"
	}
	// 1. 优先用模板提供的结构化页面锚点核对（必须全部唯一命中）
	if len(anchors) > 0 {
		allMatched := true
		for _, a := range anchors {
			_, ok, amb := locateSkillTarget(nodes, a)
			if !ok || amb {
				allMatched = false
				break
			}
		}
		if allMatched {
			return true, "anchors_verified"
		}
	}
	// 2. 语义页标题/稳定容器锚点与组合结构证据核对
	//    硬底线：空树、仅任意滚动容器、首页/个人中心底栏均绝不放行。
	hasSpecificPageAnchor := false
	hasTargetContainer := false
	hasBottomHomeTab := false
	hasBottomCartTab := false
	hasProductBuyBtn := false
	orderSignals := map[string]bool{}
	inboxSignals := map[string]bool{}
	for _, n := range nodes {
		res := strings.ToLower(sanitizeSkillResID(n.ResID))
		lbl := strings.ToLower(strings.TrimSpace(n.label()))
		cleanLbl := stripNavBadgeLabel(lbl)
		role := classifySkillNodeRole(n)
		if role == "list" || strings.Contains(strings.ToLower(n.Class), "webview") ||
			strings.Contains(res, "order") || strings.Contains(res, "inbox") || strings.Contains(res, "mail") {
			hasTargetContainer = true
		}
		// 识别电商主底栏与商品详情页，避免把首页/个人中心/商详误判为订单列表页
		if cleanLbl == "首页" || cleanLbl == "home" {
			hasBottomHomeTab = true
		}
		if cleanLbl == "购物车" || cleanLbl == "cart" {
			hasBottomCartTab = true
		}
		if cleanLbl == "加入购物车" || cleanLbl == "立即购买" || cleanLbl == "领券购买" || cleanLbl == "add to cart" || cleanLbl == "buy now" {
			hasProductBuyBtn = true
		}
		switch pageKey {
		case "orders_list":
			if strings.Contains(res, "order_list") || strings.Contains(res, "my_orders") ||
				strings.Contains(res, "orders_container") || strings.Contains(res, "order_tab") ||
				strings.Contains(res, "order_search") || strings.Contains(res, "order_page") ||
				cleanLbl == "我的订单" || cleanLbl == "全部订单" || cleanLbl == "订单列表" || cleanLbl == "订单" ||
				cleanLbl == "my orders" || cleanLbl == "orders" || cleanLbl == "订单中心" ||
				cleanLbl == "我买到的" || cleanLbl == "已买到" ||
				strings.Contains(lbl, "搜索我的订单") || strings.Contains(lbl, "搜索订单") || strings.Contains(lbl, "搜订单") ||
				strings.Contains(lbl, "搜索全部订单") {
				hasSpecificPageAnchor = true
			}
			// 订单列表页组合语义信号（剥离数字角标，适配京东/淘宝/闲鱼/小象等顶部状态栏与订单动作按钮）
			switch {
			case cleanLbl == "待付款" || cleanLbl == "待支付":
				orderSignals["unpaid"] = true
			case cleanLbl == "待发货":
				orderSignals["unshipped"] = true
			case cleanLbl == "待收货" || cleanLbl == "待收货/使用" || cleanLbl == "待收货/待使用":
				orderSignals["receiving"] = true
			case cleanLbl == "待使用":
				orderSignals["to_use"] = true
			case cleanLbl == "待评价" || cleanLbl == "评价":
				orderSignals["to_review"] = true
			case cleanLbl == "退换/售后" || cleanLbl == "退款/售后" || cleanLbl == "退换售后" || cleanLbl == "售后":
				orderSignals["after_sale"] = true
			case cleanLbl == "已完成" || cleanLbl == "已取消":
				orderSignals["order_state:"+cleanLbl] = true
			case strings.Contains(lbl, "查看物流") || strings.Contains(lbl, "确认收货") ||
				strings.Contains(lbl, "再次购买") || strings.Contains(lbl, "催发货") ||
				strings.Contains(lbl, "提醒发货") || strings.Contains(lbl, "延长收货") ||
				strings.Contains(lbl, "申请售后") || strings.Contains(lbl, "删除订单") ||
				strings.Contains(lbl, "订单编号") || strings.Contains(lbl, "实付款") ||
				strings.Contains(lbl, "需付款") || strings.Contains(lbl, "应付款"):
				orderSignals["order_action:"+lbl] = true
			}
		case "inbox_list":
			if strings.Contains(res, "inbox") || strings.Contains(res, "mail_list") || strings.Contains(res, "message_list") ||
				cleanLbl == "收件箱" || cleanLbl == "inbox" || cleanLbl == "重点" || cleanLbl == "focused" ||
				cleanLbl == "全部邮件" || cleanLbl == "未读邮件" || strings.Contains(lbl, "搜索邮件") {
				hasSpecificPageAnchor = true
			}
			switch {
			case cleanLbl == "未读" || cleanLbl == "unread":
				inboxSignals["unread"] = true
			case cleanLbl == "其他" || cleanLbl == "other":
				inboxSignals["other"] = true
			case cleanLbl == "已发送" || cleanLbl == "sent":
				inboxSignals["sent"] = true
			case cleanLbl == "草稿" || cleanLbl == "drafts":
				inboxSignals["drafts"] = true
			case cleanLbl == "已标记" || cleanLbl == "flagged":
				inboxSignals["flagged"] = true
			}
		case "search_results":
			if strings.Contains(res, "search_result") || strings.Contains(res, "result_list") {
				hasSpecificPageAnchor = true
			}
		default:
			if strings.Contains(res, pageKey) && pageKey != "" {
				hasSpecificPageAnchor = true
			}
		}
	}
	isMainHomeOrProfile := hasBottomHomeTab && hasBottomCartTab
	if hasSpecificPageAnchor && !(pageKey == "orders_list" && isMainHomeOrProfile) {
		return true, "page_anchor_verified"
	}
	// 组合证据核验：排除主底栏（首页/个人中心）后，命中 >=2 个独立订单/收件箱语义信号即确认到达
	// （订单页底部常带「猜你喜欢/加入购物车」推荐卡片，故存在 >=2 个独立订单信号时不因推荐区加入购物车误拒）
	if pageKey == "orders_list" && !isMainHomeOrProfile && len(orderSignals) >= 2 {
		return true, "orders_signals_verified"
	}
	if pageKey == "inbox_list" && len(inboxSignals) >= 2 {
		return true, "inbox_signals_verified"
	}
	// 目标页特有容器结构核验（不能只是裸 ScrollView/RecyclerView；非导航直达也要求多节点且非主底栏/非商详页）
	if hasTargetContainer && !isMainHomeOrProfile && (navigatedFromVerifiedEntry || (!hasProductBuyBtn && len(nodes) >= 3)) {
		for _, n := range nodes {
			res := strings.ToLower(sanitizeSkillResID(n.ResID))
			if (pageKey == "orders_list" && strings.Contains(res, "order")) ||
				(pageKey == "inbox_list" && (strings.Contains(res, "inbox") || strings.Contains(res, "mail"))) {
				return true, "navigated_container_verified"
			}
		}
	}
	return false, "no_target_anchor"
}

// verifyCapturedFrame 校验截图 RPC 返回是否为合法、非空白、非过期的单张当前帧。
// 返回 (imageBlock, meta, captureState, errMsg)。
func verifyCapturedFrame(raw json.RawMessage, minFrameNanos int64, navigated bool) (map[string]any, map[string]any, string, string) {
	var shot map[string]any
	if err := json.Unmarshal(raw, &shot); err != nil || shot == nil {
		return nil, nil, "capture_failed", "unreadable screenshot response"
	}
	if ec, _ := shot["error_code"].(string); ec != "" {
		msg, _ := shot["error"].(string)
		switch ec {
		case "protected_ui", "protected_app", "blocked_app", "secure_flag", "enterprise_blocked":
			return nil, nil, "protected", firstNonEmpty(msg, ec)
		case "paused", "revoked":
			return nil, nil, "revoked", firstNonEmpty(msg, ec)
		case "permission", "denied", "insufficient_scope":
			return nil, nil, "denied", firstNonEmpty(msg, ec)
		case "display_mismatch", "virtual_display_not_active", "virtual_display_unavailable":
			return nil, nil, "display_mismatch", firstNonEmpty(msg, ec)
		case "screenshot_timeout", "timeout", "action_timeout":
			return nil, nil, "timeout", firstNonEmpty(msg, ec)
		case "stale_screenshot":
			return nil, nil, "capture_failed", firstNonEmpty(msg, "stale frame rejected")
		default:
			return nil, nil, "capture_failed", firstNonEmpty(msg, ec)
		}
	}
	if blank, _ := shot["blank_frame"].(bool); blank {
		return nil, nil, "blank", "captured frame is blank"
	}
	// 导航后强制核对帧时间戳，防止把上一页缓存帧误传给调用端
	frameNanos, hasFrameNanos := asInt64(shot["frame_nanos"])
	if navigated && minFrameNanos > 0 && hasFrameNanos && frameNanos > 0 && frameNanos <= minFrameNanos {
		return nil, nil, "capture_failed", "frame predates last navigation"
	}
	if stale, _ := shot["stale_frame"].(bool); stale {
		return nil, nil, "capture_failed", "frame marked stale"
	}
	img, meta := screenshotContent(raw)
	if img == nil {
		return nil, nil, "capture_failed", "missing decodable image payload"
	}
	return img, meta, "captured", ""
}

// isExplicitEmptySearchResults 检验页面是否明确提示无搜索结果（与加载中、截断、空树严格区分）。
func isExplicitEmptySearchResults(screen map[string]any) bool {
	if screen == nil || isScreenStillLoading(screen) {
		return false
	}
	if truncated, _ := screen["truncated"].(bool); truncated {
		return false
	}
	lower := strings.ToLower(screenTreeText(screen))
	emptyPhrases := []string{
		"没有找到", "未找到相关", "暂无相关", "无搜索结果", "没有相关结果", "换个关键词试试",
		"no results found", "no matching results", "nothing found", "0 results",
	}
	for _, p := range emptyPhrases {
		if strings.Contains(lower, p) {
			return true
		}
	}
	return false
}

// verifySearchFieldValueMatches 校验当前输入框文本是否与本次 keyword 一致，且不覆盖无关草稿。
func verifySearchFieldValueMatches(screen map[string]any, keyword string) bool {
	kw := strings.ToLower(strings.TrimSpace(keyword))
	if kw == "" || screen == nil {
		return false
	}
	nodes := parseTreeNodes(screenTreeText(screen))
	for _, n := range nodes {
		if !n.Editable {
			continue
		}
		if strings.ToLower(strings.TrimSpace(n.Text)) == kw {
			return true
		}
	}
	return false
}

// hasUnrelatedNonEmptyDraft 检查目标搜索框是否正被用户填写其他非空内容，防止擅自覆盖。
func hasUnrelatedNonEmptyDraft(target treeNode, wantKeyword string) bool {
	cur := strings.TrimSpace(target.Text)
	if cur == "" {
		return false
	}
	if strings.EqualFold(cur, strings.TrimSpace(target.Hint)) {
		return false
	}
	if strings.EqualFold(cur, strings.TrimSpace(wantKeyword)) {
		return false
	}
	// 非空且非占位符且非本次关键词：视为已有非空草稿
	return target.Editable
}

// resultsAppearStaleOrUnrelated 校验搜索结果树是否仍停留在上一查询词的旧列表。
func resultsAppearStaleOrUnrelated(beforeTree, afterTree, keyword string) bool {
	if strings.TrimSpace(afterTree) == "" {
		return true
	}
	if beforeTree != "" && beforeTree == afterTree && !strings.Contains(strings.ToLower(afterTree), strings.ToLower(strings.TrimSpace(keyword))) {
		return true
	}
	return false
}
