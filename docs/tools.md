[DroidPod](../README.md) / [Documentation](../README.md#documentation)

# MCP tools

17 tools. Results are compact text: a one-line JSON verdict, then (for anything that shows the screen) one
line per node.

| Tool | What it does |
| --- | --- |
| `phone_status` | Screen / lock / keyboard state, `screen_size`, `foreground_package`, top windows, service health (`battery_optimization_ignored`, `post_notifications_granted`, `issues[]` when setup needs attention), `network_mode`, `sensitive_app_active`, `last_actions` (the 5 most recent inputs with their outcome) and `scripts` (`policy`, `effective_policy`, `temp_policy_until`, `saved_count`) |
| `phone_get_tree` | The current screen as a compact tree (`format: "json"` for one object per node). `only_interactive`, `max_nodes` |
| `phone_screenshot` | Visual fallback for canvases, WebViews and images: a JPEG with optional `grid`, `grid_step`, `zoom` and `crop`. See [image coordinates](#image-coordinates). Android 11+ |
| `phone_wait` | Wait up to 10 s for `text`, `text_gone` (optional `exact: true`), `package` and/or a node matching [selector](#selectors) keys (`desc`, `hint`, `text_regex`, `res_id`, `class`, `within`), then return the screen. Use instead of polling |
| `phone_click` | Click by `node_id`, a [selector](#selectors), or `x`/`y` (`coord_space: "screenshot"` for image pixels); `long_click` and `return_screenshot`. Never delivered twice |
| `phone_type` | Set the text of the focused field, of `node_id`, or of the field a `target` [selector](#selectors) names (any Unicode); `append`, `submit` (the field's IME action) |
| `phone_scroll` | Scroll by `direction`, keep going `until_text` is visible (optional `exact: true`), or swipe between screen or [image coordinates](#image-coordinates) |
| `phone_global_action` | `back`, `home`, `recents`, `notifications`, `wake` |
| `phone_list_apps` | Installed launchable apps, optionally filtered by `query` |
| `phone_open_app` | Launch by package or display name; `launched` reports whether it reached the foreground |
| `phone_open_url` | Open an `http(s)` URL (app schemes need `allow_deep_link: true`; `intent:`, `file:`, `content:` are refused) |
| `phone_notifications` | Notifications captured in real time, screen on or off; replyable ones carry a `reply_key` |
| `phone_reply_notification` | Answer through a notification's inline reply without opening the app; `operation_id`, `allow_duplicate` |
| `phone_read_list` | Collect the rows of a scrolling list in one call: read, scroll, merge, repeat. See [Reading a list](#reading-a-list) |
| `phone_script` | Run a short synchronous JavaScript on the phone in one call. See [Scripts](#scripts) |
| `phone_run_script` | Run a saved script by `name`, with `args` |
| `phone_scripts` | `list`, `get`, `save` or `delete` saved scripts |
| `phone_agent` | Run an open-ended multi-step task locally on the phone using a fast OpenAI-compatible model (DeepSeek, MiniCPM, Ollama, etc.), with structured `tasks`, target binding, idempotency ledger, post-write verification gate, runtime macros (`search`, `add_to_cart`, `set_quantity`, `delete_item`, `verify_items`), `resume_id` continuation, and Dynamic Island progress |

## The outcome contract

Every tool that changes something on the phone returns one of three outcomes:

| `outcome` | Meaning | What the agent should do |
| --- | --- | --- |
| `sent` | Delivered exactly once | Continue; the settled screen is attached |
| `not_sent` | Rejected before anything reached the phone; comes with `error_code` and `hint` | Fix the cause, then retry safely |
| `unknown` | May have been delivered (cancelled gesture, slow app, lost connection) | Inspect the screen or `phone_status.last_actions` first. Never resend blindly |

Only one input runs at a time; a concurrent one gets `not_sent` / `busy` at once instead of queueing behind it.

## The screen tree

```
screen: package=com.android.settings screen_on=true is_locked=false ime_visible=false truncated=false nodes=12
windows: system com.android.systemui [0,0,1080,91] | app com.android.settings "Settings" [0,0,1080,2400] active
[7001] LinearLayout "Search settings" #search_action_bar click [41,112,1039,297]
[7002] ScrollView #main_content_scrollable_container scroll [0,318,1080,2318]
[7004] LinearLayout "Network & internet | Mobile, Wi-Fi, hotspot" click [0,568,1080,766]
```

- One line per node: `[node_id] Class "text" desc="…" hint="…" #res_id flags [left,top,right,bottom]`.
  Labels inside a clickable row are folded into the row (`a | b`).
- `phone_click`, `phone_type`, `phone_scroll`, `phone_open_app`, `phone_open_url` and `phone_global_action`
  wait for the screen to settle and return the new tree with `window_changed` / `app_changed`
  (`return_tree:false` skips both unless a click requests a screenshot, which still waits), so there is no need to call `phone_get_tree` after them.
- A `node_id` embeds the generation of the tree it came from and is valid only for the latest tree. An older
  id, a node that left the active window, or a recycled list row fails with `not_sent` / `stale_node` plus a
  fresh tree. A script's read-only `find()` on an unchanged screen (same window, no input since) adds to the
  latest tree instead of replacing it, so ids from an earlier `read()` or `find()` stay valid.
- `format: "json"` gives one object per node: `{id, class, text, desc, hint, res_id, flags…, bounds}`; `class`
  is the same short class name `find()` and `phone_read_list` report. The tree's (and `read()`'s) `text` of a
  row is its folded labels (`a | b`); `find()` reports each node's own `text` and `desc`, unfolded, so compare
  a `find()` match against a single label, not the whole row.
- Hint text is reported as `hint`, never as content.
- If an allowed input lands in a protected app (a tap on its launcher icon, a link), the input is still
  `sent`, but the screen comes back empty with `error=blocked_app`.

## Image coordinates

For a target missing from the tree, call `phone_screenshot` with `{"grid":true}`. The lines are drawn
only on the returned JPEG. Read X along the top and Y along the left, starting at zero. The response
includes `grid_step` in image pixels. For example, a target at (150, 400) in the JPEG takes
`phone_click` with `{"x":150,"y":400,"coord_space":"screenshot"}`. Use the labels even if your viewer
resizes the image. A plain screenshot (the default) also accepts image coordinates.

Each image has a new `screenshot_id`. Pass it alongside `coord_space:"screenshot"` in `phone_click`,
in `phone_scroll` for both swipe endpoints, at the top level for a centered zoom, or inside the next `crop`. This rejects an older image
with `stale_screenshot` even if the new image has the same dimensions. Omitting the ID uses the
latest mapping. Omitting both fields uses physical screen pixels.

### Zoom around a point

For a small target near (150, 400) in the latest image, call `phone_screenshot` with
`{"center_x":150,"center_y":400,"zoom":3,"coord_space":"screenshot","screenshot_id":"source-id","grid":true}`.
Replace `source-id` with the ID of the image you inspected. The three fields `center_x`, `center_y`
and `zoom` go together. The factor (1–16, including fractions) divides the source region's width
and height. The default source is the full screen in physical pixels. With `coord_space:"screenshot"`
the source is the last JPEG, even if it was already zoomed. Near edges the region shifts to fit.
Check the actual target position in the new JPEG before clicking. Its `crop` reports screen pixels.

### Capture after a click

On Android 11+, add `return_screenshot:true` to `phone_click` to get a fresh, unmarked full-screen
JPEG at the default width after a delivered click. By default the tree also returns. For visual-only
navigation use, for example,
`{"x":150,"y":400,"coord_space":"screenshot","screenshot_id":"source-id","return_screenshot":true,"return_tree":false}`.
The click waits for settling, but a game may still be animating. The response includes the image
and a `screenshot` object with dimensions and a fresh `screenshot_id`. Use that new ID for the next
image action. Send actions sequentially. Scripts cannot request images.

The optional capture uses the same screen lease and protections as `phone_screenshot`. With
`not_sent` or `unknown` no follow-up capture runs. If a delivered click is followed by a blocked
or failed capture, the click retains `outcome:"sent"` and returns `screenshot_error` without an
image. An unsupported Android version also follows this rule. Never repeat the click to recover
a missing image.

### Zoom into a rectangle

Use `crop` without the center or zoom fields. In this example, replace `full-id` with the ID of a
540 × 1200 screenshot and `zoom-id` with the ID returned by step 1.

1. Call `phone_screenshot` with
   `{"crop":{"x":300,"y":520,"width":80,"height":80,"coord_space":"screenshot","screenshot_id":"full-id"},"max_width":600,"grid_step":10}`.
   On a 1080 × 2400 phone this captures a fresh 160 × 160 region starting at screen (600, 1040).
2. Inspect the new 600 × 600 image. If the target is at its center, call
   `phone_click` with `{"x":300,"y":300,"coord_space":"screenshot","screenshot_id":"zoom-id"}`. The phone taps (680, 1120).
   Do not add the crop offset yourself.

`grid_step` accepts integers from 10 to 200 in returned image pixels and enables the grid.
Combining it with `grid:false` is invalid. With `grid:true` alone the spacing is automatic.
Dense grids label only major lines.

`crop` takes a top-left corner and positive dimensions inside the screen. Its `coord_space` defaults
to `screen`. Use `screenshot` to select part of the previous JPEG, including a previous crop.
The response always describes the actual crop in screen pixels. Each crop scales proportionally to
`max_width` (default 540, clamped to 240–1080), with a height limit of 2400 pixels. Omit `crop`
to return to the full screen.

Only the last successful screenshot sets the scale, and only its client can reuse it. Retake it
after a screen change. A different screen size causes `stale_screenshot`, but the phone cannot
detect every change of content at the same size.

## Editors missing from the tree

On Android 13+, tap the intended field and check the visible keyboard and app. If the tree exposes
no editable field, try `phone_type` with `{"text":"你好","ime_fallback":true}`. This also works as
`type("你好", {ime_fallback:true})` in scripts. Explicit targets never fall through. A visible editable
candidate, an ambiguous window or a missing session keeps the usual `no_focused_field` result.

- `method: "ime_direct"` requires one active, input-focused app window matching the keyboard's editor.
  It accepts ordinary text editors only. It rejects passwords and requires a text argument.
  To submit an existing draft without editing, inspect the draft and tap the app's action button.
- The editor must report its text and confirm the selection. The original and resulting text must
  each be shorter than 4096 UTF-16 code units. `append:true` moves to the verified end. The result
  reports `value_matches` and omits `value` and `value_before`. Successful edits return the tree
  unless `return_tree:false`. An unverified edit can return without a tree.
- `submit:true` requires an exact match and an enabled single-line Search, Go, Send or Done action.
  `submit_sent` reports dispatch only. Even with `submit_effect:"none_observed"`, a dispatched
  action may have succeeded. On `unknown`, inspect the field with `phone_screenshot` before any
  retry. Repeating an append can duplicate text.
- Scripts support `ime_fallback` on `type` and image coordinates on `click` and `scroll`.
  Take screenshots outside the script. An unverified direct edit stops the script and preserves
  `value_matches` and `submit_sent` when supplied by the editor bridge.

## Selectors

`phone_click`, the `target` of `phone_type`, `phone_wait`, `within` and `group_selector` of `phone_read_list`,
and `find()` / `click()` / `wait()` in scripts name a node by what it shows. Every key given must match:

| Key | Matches |
| --- | --- |
| `text` | Text or description, case-insensitive; an exact match ranks above a substring match |
| `desc` | Description only, exact or substring |
| `hint` | An input field's hint, exact or substring |
| `text_regex` | A Java regular expression searched in the text, then the description. A bad pattern is `not_sent` / `invalid_regex`; a pattern that runs too long is cut off the same way |
| `res_id` | The resource id, short (`send`) or full (`com.app:id/send`) |
| `class` | The class name, full, short as the tree shows it (`EditText`, `Outer$Inner`), or the inner class alone (`Inner`) |
| `within` | Only inside a container: a string matched against the container's text or description (`"#id"` for a resource id), or an object with the keys above. When the node it names holds no match (a list row's label is usually a sibling of the row's buttons), the row or card around that node is searched instead, never a neighbouring row of the same section; when no single row is clear, the result is `no_match` |
| `index` | 0-based position among the matches in reading order (top to bottom, then left to right) |

`text`, `desc` and `hint` compare Unicode spaces (no-break, thin, hair, narrow, ideographic) as one plain
space, so `"7:45 AM"` matches a clock that writes a narrow no-break space; `text_regex` sees the text as it is.
A key that shows nothing (only spaces or zero-width characters) is left out; with no other key, the call is
`invalid_args`. The same goes for `phone_wait`'s `text` / `text_gone`, `phone_scroll`'s `until_text`,
`phone_read_list`'s `stop_on_text`, and a string `within`.
Several distinct targets and no `index` give `not_sent` / `ambiguous_selector` with `candidates[]`; nothing
is clicked. A label inside a clickable row resolves to the row; for `phone_type` only input fields count.
In `phone_wait`, plain `text` never matches inside an input field; with `hint`, `res_id` or `class` given,
fields count too.
Text of a protected app's notification never matches.

## Reading a list

`phone_read_list` reads the visible rows of the list (the largest scrollable container, the one `within`
names, or every node with `item_res_id`), scrolls, and merges the new screen with the previous one. The
rows come from the list itself: when the container holds a vertical scrolling list that covers most of it
(an app bar and a frame around a `RecyclerView`), its rows are read, and wrappers on the way down are
opened (an only child holding the rest, such as a WebView document or a `ScrollView`'s `LinearLayout`, or a
child much taller than the visible list). The
rows still visible after a scroll are lined up by position, so a row is returned once while a short text
that repeats further down (`OK`, a date, an amount) is kept. A row's `text` is its labels joined with
` | `.

- Parameters: `direction` (`down` / `up`), `max_scrolls` (default 10, 0–30), `max_items` (default 100,
  1–500), `within`, `item_res_id`, `stop_on_text` + `exact`, `stop_regex`, `group_selector`, `return_tree`
  (default `false`).
- It stops when the list ends (`reached_end: true`), at `max_scrolls` or `max_items` (`truncated: true`),
  after the screen where a row matches `stop_on_text` / `stop_regex`, when its 45 s budget runs low
  (`stopped_by: "budget"`), or when the foreground app changes (`stopped_by: "app_changed"`): it never
  reads or scrolls another app.
- The end of the list (`stopped_by: "end"`, `reached_end: true`) is either a list that refuses to scroll
  further, or one that shows nothing new after a scroll, after a short wait and a second look (a chat still
  loading older messages), and after one more scroll when `max_scrolls` and the budget leave room for it.
  Rows that arrive meanwhile are kept and the list goes on. A list that shows no readable rows after the
  second look stops with `stopped_by: "no_progress"`; neither that nor `budget` sets `reached_end`.
- Before every scroll it checks again that DroidPod is not paused, the same app is in front, and no
  protected app or DroidPod's own screen is showing; whatever it finds stops the list there.
- Rows matching `group_selector` are section headers such as dates: they are not returned, and the rows
  after one carry its text as `group`. This works with `item_res_id` too: headers between the items are
  collected along with them.
- Result: `{outcome, items: [{text, desc, res_id, class, bounds, group?}], count, scrolls, reached_end,
  stopped_by, truncated, package, screen?, screen_skipped?}`. `outcome` is `sent` once it scrolled,
  `not_sent` if one screen was enough. Pausing DroidPod mid-list returns no items and `error_code: "paused"`.
  A stop by a protection (`blocked_app`, `protected_ui`, `device_locked`) is also the call's `error_code`,
  with the rows read before it. With `return_tree`, no tree is captured after `app_changed` or such a stop
  (`screen_skipped` says why).
- `phone_scroll` with `until_text` works the same way: a later scroll stopped by a protection reports it
  as `stopped_by` and `error_code`, and a scroll whose delivery is unknown makes the whole call `unknown`
  (with the number of scrolls before it), never `sent`.

## Scripts

`phone_script` runs synchronous JavaScript (ES5.1 and most of ES6, no `async`) in a sandbox inside
DroidPod: no network, files, timers or modules, only the phone functions below. A script turns a dozen
round trips into one call, and `return` gives its result.

```js
openApp("Shop");
wait({text: "Cart"});
click({text: "Cart"});
var total = readField({res_id: "total"}, {regex: "([0-9,]+) won"});
var items = readList({item_res_id: "row", max_scrolls: 5}).items;
return {total: total, count: items.length};
```

| Function | Does |
| --- | --- |
| `status()`, `read(opts)` | `phone_status`; the screen as JSON (`phone_get_tree` with `format: "json"`) |
| `find(selector)` | Read-only: `{package, count, matches: [{node_id, text, desc, hint, res_id, class, bounds, clickable, editable, enabled}]}`; on an unchanged screen earlier ids stay valid |
| `readField(selector, {take, regex, index})` | One match's text (or the `take` field: `text`, `desc`, `hint`, `res_id` or `class`; anything else throws `invalid_args`); with `regex`, its first group |
| `click(target, opts)`, `type(text, opts)`, `scroll(direction or opts, opts)` | The input tools; a string target is a `text`, a number a `node_id`. Each waits for and returns the settled tree; pass `{return_tree: false}` only for a tap that changes no screen |
| `wait(text or selector, opts)` | `phone_wait`; `wait("Done")` is `wait({text: "Done"})`, an object may hold selector keys, and `opts` adds `timeout_ms`. Throws `wait_timeout` when the condition did not hold |
| `globalAction(name)`, `openApp(app)`, `closeApp(app)`, `openUrl(url, opts)`, `apps(query)` | As the tools of the same name |
| `notifications(opts)`, `replyNotification(opts)`, `readList(opts)` | As the tools of the same name |
| `sleep(ms)` | At most 5000 ms at a time |
| `log(...)`, `console.log(...)`, `output(key, value)` | Collected into `logs` (200 lines) and `outputs` (100 keys) |
| `args` | The call's `args`, frozen |

- **Errors.** A step that fails without touching anything (`no_match`, `ambiguous_selector`, `wait_timeout`,
  `not_editable`…) throws an `Error` with `code`, `outcome`, `hint` and `result`; `try` / `catch` handles
  optional dialogs. The script stops for good, whatever it catches, on its timeout (default 30 s, max 60 s),
  on pause, at the input cap (30 inputs; an input answered `not_sent` reached nothing and does not count,
  but at most 120 inputs may be tried in all), on an `unknown` outcome, and on `blocked_app`, `protected_ui`,
  `paused`, `server_paused`, `device_locked` or `insufficient_scope`.
- **Result.** `{ok, outcome, result, outputs, logs, calls, mutating_calls, duration_ms, error_code?, error?,
  failed_call?, screen_summary?}`. `outcome` keeps the three values of the [outcome contract](#the-outcome-contract)
  and speaks of inputs only: `sent` if any input went out, `unknown` if one may have, `not_sent` otherwise,
  which is also what a successful read-only script answers (read `ok` for success). After `unknown`, inspect
  the screen before running anything again. `outputs` written before a failure are kept. A script that ends
  on a failing step or its own error carries `screen_summary`, the screen it ended on as compact text (the
  failing step's own screen, or one read taken right after); a stop by pause, revoke, a protection or the
  time limit has none.
- **Scope and the screen.** With `phone:read` only, input functions fail with `insufficient_scope` and
  nothing reaches the phone. A running script holds the screen lease, so no other client's input lands in
  the middle of it.
- **Saved scripts.** `phone_scripts` saves a script under a name (`^[a-z0-9][a-z0-9_-]{0,63}$`, up to
  32 KiB of code, 100 scripts) and `phone_run_script` runs it with `args`. A saved script runs only while it
  is enabled, and only once the owner approved it (unless the policy is `full`).
- **The owner's policy.** The phone's owner decides what runs without asking in the DroidPod app
  (Settings → Scripts), or from an approval page when a request is reviewed:

  | Policy | One-off `phone_script` | Saved scripts | Save / delete |
  | --- | --- | --- | --- |
  | `off` | Refused, no approval possible | Refused, no approval possible | Refused, no approval possible |
  | `saved_only` | Needs approval each time | Approved and enabled ones run | Needs approval |
  | `run_approve_save` (default) | Runs | Approved and enabled ones run | Needs approval |
  | `full` | Runs | Enabled ones run | Allowed |

  When approval is needed the answer is `not_sent` / `script_policy_blocked` (or `script_not_approved`)
  with `approval_url` and `approval_id`. Give the link to the user; once they approve on that page, call
  again with the same code or name, the same `args` and `approval_id`. The page offers *allow once*,
  *approve and save*, *full access for 15 or 60 minutes*, a policy change, or *deny*. A request expires
  after 5 minutes, and an *allow once* approval covers that exact code with those exact `args` from that
  client, once; a `busy` answer does not use it up. Every owner decision applies to the version of the
  script the owner read: if it was saved again meanwhile, the decision fails with `script_changed`.

  `off` is strict: every run, save and delete answers `script_policy_blocked` with no `approval_url`,
  an earlier *allow once* approval does not apply, and no temporary full access lifts it
  (switching to `off` ends one that is running). Only `phone_scripts` `list` and `get` still work, so an
  agent can see what is saved. Only the user can change the policy in the DroidPod app.
- **Revoke.** Revoke All, or Revoke on one client in the app, stops that client's running scripts and the
  rest of its JSON-RPC batch at once: the script ends with `revoked` and the remaining batch items answer
  JSON-RPC error `-32001`.

## Safety behaviors

- **Click:** several distinct targets for one `text` → `ambiguous_selector` with `candidates[]` instead of
  a guess. A coordinate tap under a heads-up notification, the status bar or another overlay → `obscured`.
  Locked phone → `device_locked`.
- **Type:** by default, use a focused field, `node_id` or `target`. Otherwise expect `no_focused_field`
  with candidates. See [editors missing from the tree](#editors-missing-from-the-tree) for the optional
  fallback. Node edits replace text and report previous nonblank text as `value_before` except for passwords.
  Password nodes omit both values. Their `value_matches` checks only the displayed character count.
  A matching count permits an explicitly requested `submit` but cannot verify the password.
  `submit` runs only a real IME action. A
  multiline chat box answers `submit_sent: false`, `submit_reason: "no_ime_action"` rather than inserting a
  newline, so the agent clicks the app's send button instead.
- **Notification reply:** the `reply_key` is bound to the conversation and re-checked against the live
  notification before sending (`notification_changed` / `notification_gone`). The same message to the same
  conversation within 60 s is refused (`duplicate_suspected`) unless `allow_duplicate`; `operation_id`
  makes retries idempotent, belongs to the client that chose it and stands for one message (another
  message under the same id is refused with `operation_id_conflict`); `app_acknowledged` says whether the app updated its notification within 2 s.
- **Protections:** `blocked_app` and `blocked_notification` (Sensitive App Guard), `protected_ui` (DroidPod's own screen) and, over
  HTTP, `503 server_paused` are refusals by design. `phone_open_url` (and a script's `openUrl`) to
  DroidPod's own address is `protected_ui` too: an agent cannot open the owner pages on the phone. Each `hint` says how to move on; none of them can be
  switched off through MCP.
