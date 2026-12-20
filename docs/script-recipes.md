# 高频流程脚本化手册（`phone_batch` 与 `phone_scripts`）

把稳定跑通的固定流程从“大模型逐步点击”固化为脚本或批量动作，可明显降低网络往返耗时、减少 Token 消耗并提升息屏长任务稳定性。

## 选型建议

| 场景 | 推荐方式 | 原因 |
| :--- | :--- | :--- |
| 一次性 3–10 步线性操作（无条件分支） | `phone_batch` | 无需保存审批，一次请求顺序执行 |
| 每天重复执行的例行流程（需等待、异常兜底、列表采集） | `phone_scripts` 保存 + `phone_run_script` 调用 | 本地 JS 沙盒执行，支持 `try/catch`、`readList`、`closeApp` 收尾 |

> 提示：脚本默认受手机端「设置 → 脚本」策略约束（默认 `run_approve_save`，保存脚本需机主在审批页确认一次；改为 `full` 后可免审运行/保存）。

## 模板 1：晨间例行（读关键卡片并自动收尾）

```js
var pkg = args.pkg || "com.example.news";
openApp(pkg);
wait({text: args.ready_text || "首页"}, {timeout_ms: 8000});
var items = readList({max_scrolls: 2}).items || [];
closeApp(pkg);
return {count: items.length, top: items.slice(0, 5)};
```

## 模板 2：订单巡检（切 Tab + 去重采集列表）

```js
var pkg = args.pkg || "com.example.shop";
openApp(pkg);
try {
  wait({text: "我的"}, {timeout_ms: 8000});
  click({text: "我的"});
  wait({text: "全部订单"}, {timeout_ms: 6000});
  click({text: "全部订单"});
} catch (e) {
  log("nav_warn", e.code);
}
var orders = readList({max_scrolls: args.max_scrolls || 3}).items || [];
closeApp(pkg);
return {total: orders.length, orders: orders.slice(0, 10)};
```

## 模板 3：固定流程签到/学习（含异常保护与关闭虚拟屏收尾）

```js
var pkg = args.pkg || "com.example.study";
openApp(pkg);
wait({text: args.home_tab || "学习"}, {timeout_ms: 10000});
var done = [];
var steps = args.steps || ["每日签到", "任务中心"];
for (var i = 0; i < steps.length; i++) {
  try {
    click({text: steps[i]});
    sleep(1200);
    done.push(steps[i]);
  } catch (e) {
    log("skip_step", steps[i], e.code);
  }
}
closeApp(pkg);
return {completed: done};
```

## 给小美（Muse）的沉淀指令

你可以直接把这句话发给小美：

> 把刚才稳定跑通的「晨间例行 / 订单巡检 / 奥智联学习」步骤整理成通用 JS 脚本（支持 `args` 传包名和关键文案，末尾调用 `closeApp` 收尾），用 `phone_scripts(action="save", name="...")` 保存；以后执行同类任务直接调用 `phone_run_script(name="...", args={...})`，不要再一步步单独点击。
