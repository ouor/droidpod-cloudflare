package main

import (
	"fmt"
	"maps"
	"slices"
	"strconv"
	"strings"
)

const scriptAPIVersion = "1.0"

// Registry order is also the order used for help and declarations. Each
// Android action references its closed RPC schema for options and validation.
// key is a permitted first-argument shorthand (empty means an object).
type operation struct {
	receiver, name, action         string
	control                        bool
	key, signature, notes, example string
}

var operations = []operation{
	{"phone", "read", "get_tree", false, "", "(options?: $): Screen", "JSON by default, up to 120 interactive nodes. Compact format returns a text tree. New trees invalidate node_id.", "return phone.read()"},
	{"phone", "wait", "wait", false, "text", "(condition: string | $, options?: $): { matched: true, screen?: CompactScreen }", "Wait 5000 ms by default, 0 checks once. Throws wait_timeout. No tree by default.", `phone.wait({hint:"Note"})`},
	{"phone", "readList", "read_list", true, "", "(options?: $): Action & {items: readonly ListRow[], count: number, scrolls: number, reached_end: boolean, truncated: boolean, stopped_by?: string}", "Scroll down up to 10 times by default. Check stopped_by and truncated.", "return phone.readList({max_scrolls:2})"},
	{"phone", "find", "find", false, "text", "(selector: string | $, options?: $): {matches: readonly FoundNode[], count: number, truncated?: boolean, package: string}", "Up to 50 matching nodes by default. Use index to choose by reading order.", `return phone.find("Send")`},
	{"phone", "readText", "read_text", false, "text", "(target: number | string | $, options?: $): {text: string, truncated: boolean}", "Read one current node ID or the first best selector match (index is zero-based). A tree ID includes folded labels. Select a child directly for its own text. take selects text, desc or hint. max_text_len counts Unicode code points.", `return phone.readText({res_id:"body"}, {max_text_len:4000})`},
	{"phone", "readField", "", false, "", "(selector: string | FindOptions, options?: {take?: 'text'|'desc'|'hint'|'res_id'|'class', regex?:string, flags?:string, index?:number}): string | null", "First match, text then desc. Throws no_match for missing node. Regex returns first group or null on mismatch.", `return phone.readField("Total")`},
	{"phone", "click", "click", true, "text", "(selector: string | number | $, options?: $): Action", "Choose one selector, node_id or x/y pair. Use screenshot_id with coord_space 'screenshot' for image pixels. For a single x/y tap, raw:true skips the covering window check and may tap another app. Never retry automatically with raw:true.", `return phone.click({text:"Send"})`},
	{"phone", "type", "type", true, "text", "(text: string | $, options?: $): Action & {value_matches?: boolean | null}", "Replace the focused field by default. Nest selectors under target. Verify before repeating append or submit.", `return phone.type("Hello",{target:{hint:"Note"}})`},
	{"phone", "scroll", "scroll", true, "direction", "(direction?: $['direction'] | $, options?: $): Action & {found?: boolean, match?: PhoneNode}", "Down by default. Use until_text or a coordinate swipe, separately. Catch reached_end to stop scrolling.", `return phone.scroll("down",{until_text:"Network"})`},
	{"phone", "drag", "drag", true, "", "(options: $): Action", "Supply from/to selectors, node IDs or coordinates. Default hold 500 ms.", `return phone.drag({from:"Item",to:"Folder"})`},
	{"phone", "pinch", "pinch", true, "scale", "(scale: number | $, options?: Partial<$>): Action", "Scale above one zooms in. Defaults to screen center.", "return phone.pinch(2)"},
	{"phone", "key", "key", true, "key", "(key: $['key'] | $, options?: Partial<$>): Action", "Android 9–10 supports backspace and paste. Android 11–12 adds one enter if the field offers ACTION_IME_ENTER. Android 13+ supports all listed keys. One key by default. paste uses Android Paste once in the focused editable field. Clipboard checks may briefly take focus. Sensitive App Guard blocks marked clips and password fields. Only paste can use a password field with the guard off. Paste omits the screen.", `return phone.key("enter")`},
	{"phone", "back", "global_action", true, "", "(): Action", "Go back once, like phone.globalAction(\"back\").", "phone.back()"},
	{"phone", "globalAction", "global_action", true, "action", "(action: $['action'] | $, options?: Partial<$>): Action", "System action. Wake never enters credentials.", `phone.globalAction("back")`},
	{"phone", "openApp", "open_app", true, "app", "(app: string | $, options?: Partial<$>): Action & {launched?: boolean}", "Name or package. With Accessibility, launched reports foreground before settling (default wait 8000 ms). Check the final screen.", `return phone.openApp("Notes")`},
	{"phone", "openUrl", "open_url", true, "url", "(url: string | $, options?: Partial<$>): Action & {launched?: boolean}", "Installed Android handler. HTTP(S) by default. With Accessibility, wait_package adds launched after settling. Own host refused.", `phone.openUrl("https://example.org")`},
	{"phone", "apps", "list_apps", false, "query", "(query?: string | $): {count:number, apps: readonly {package:string, name:string}[]}", "List installed apps, optionally filter by name or package.", `return phone.apps("Notes")`},
	{"phone", "notifications", "get_notifications", false, "", "(options?: $): {count:number, notifications: readonly {package:string, title?:string, text:string, room?:string, posted_at:number, active:boolean, replyable:boolean, reply_key?:string, actions?: readonly {title:string, index:number, action_key:string}[]}[]}", "Default 30. Protected apps are withheld. Active notifications may offer single-use buttons in actions.", "return phone.notifications({only_replyable:true})"},
	{"phone", "notificationAction", "notification_action", true, "", "(options: $): Action & {duplicate_operation?: boolean}", "Verify the app, message and button before sending its single-use action_key. Requires an unlocked screen and Accessibility. Sent confirms dispatch only. After unknown, verify before any new action. A missing key does not establish failure.", `return phone.notificationAction({action_key:"button-key"})`},
	{"phone", "replyNotification", "reply_notification", true, "", "(options: $): Action", "Reuse a unique operation_id only for the same reply. Refresh reply_key on notification_changed.", `return phone.replyNotification({reply_key:"key",message:"OK",operation_id:"reply-1"})`},
	{"phone", "clipboard", "clipboard", true, "action", "(action: 'read' | 'write' | $, options?: Partial<$>): Action & {text?:string}", "Only on request. Read briefly takes focus and refuses sensitive clips. Write replaces text without taking focus. Only write is allowed on DroidPod's main screen. Both are blocked over a protected app or the private browser.", `return phone.clipboard("write", {text:"Hello"})`},
	{"phone", "sleep", "", false, "", "(ms: number): void", "0–5000 ms. Prefer wait.", "phone.sleep(100)"},
	{"phone", "log", "", false, "", "(...values: unknown[]): void", "Up to 200 lines or 16 KiB in the result.", `phone.log("step")`},
	{"phone", "output", "", false, "", "(key: string, value: unknown): void", "Up to 100 named outputs. Values survive ordinary failures.", `phone.output("count",1)`},
	{"browser", "open", "browser_open", true, "url", "(url: string, options?: {mode?: 'desktop' | 'mobile'}): Page", "First operation for a new task. Mobile 390×844 by default or desktop 1440×900 with mode: \"desktop\". Up to 10,000 tabs. Inactive tabs may sleep and reload on use. Take a fresh snapshot after a reload. Own host refused.", `return browser.open("https://example.org").snapshot()`},
	{"browser", "tabs", "browser_tabs", false, "", "(): readonly Tab[]", "List all task labels and popup openers, including sleeping tabs. Summaries show up to 50.", "return browser.tabs()"},
	{"browser", "page", "browser_tabs", false, "page", "(label: PageLabel): Page", "Resolve a live task label. Never opens a tab.", `return browser.page("p1").snapshot()`},
	{"page", "goto", "browser_goto", true, "url", "(url: string): {url:string, title:string}", "Return the final URL and title after redirects. Catch navigation_failed. HTTP(S), own host refused.", `try { return page.goto("https://example.org") } catch (e: any) { if (e?.code === "navigation_failed") return e.message; throw e }`},
	{"page", "back", "browser_back", true, "", "(): void", "Navigate this tab back once.", "page.back()"},
	{"page", "reload", "browser_reload", true, "", "(): void", "Reload this tab. Snapshot again.", "page.reload()"},
	{"page", "resize", "browser_resize", true, "mode", "(mode: 'desktop' | 'mobile'): void", "Switch viewport and invalidate refs.", `page.resize("mobile")`},
	{"page", "close", "browser_close", true, "", "(): void", "Close one tab. Owner-opened tabs are protected.", "page.close()"},
	{"page", "snapshot", "browser_snapshot", false, "", "(): Snapshot", "Read URL, title and visible nodes with optional checked, disabled, href and non-sensitive value. Check truncated. Replaces earlier refs.", "return page.snapshot()"},
	{"page", "find", "browser_find", false, "target", "(target: WebTarget): Snapshot['nodes']", "All matches on this page.", `return page.find({css:"button"})`},
	{"page", "readField", "browser_read_field", false, "target", "(target: WebTarget): string", "Read one unique field.", `return page.readField({css:"#total"})`},
	{"page", "click", "browser_click", true, "target", "(target: WebTarget): ActionReceipt", "Click once. Receipt.popups lists new tabs. The original handle stays bound.", `return page.click("@21")`},
	{"page", "paste", "browser_paste", true, "target", "(target?: WebTarget): BrowserReceipt", "Insert one Android text clip (up to 64 KiB) at the selection. Focus the target first or omit it for the focused editor. May briefly take phone focus. Sensitive App Guard refuses marked clips and sensitive fields. Returns popup metadata only. On clipboard_empty or invalid_state copy one text item. Never retry an uncertain paste blindly.", `return page.paste({css:"#note"})`},
	{"page", "press", "browser_press", true, "key", "(key: WebKey): ActionReceipt", "Press a key in the focused page. WebKey: Enter, Tab, Escape, Backspace, Delete, ArrowUp, ArrowDown, ArrowLeft, ArrowRight, Home, End, PageUp, PageDown, Space.", `page.press("Enter")`},
	{"page", "type", "browser_type", true, "text", "(text: string, options: {target: WebTarget, submit?: boolean}): ActionReceipt", "Type into one field. submit defaults to false. Set true to press Enter afterwards. Sensitive fields reject submit before typing. Check popups in the receipt.", `return page.type("Hello",{target:{css:"#note"}})`},
	{"page", "scroll", "browser_scroll", true, "direction", "(direction: 'up' | 'down', options?: {target?: WebTarget}): void", "Scroll this viewport once.", `page.scroll("down")`},
	{"page", "wait", "browser_wait", false, "target", "(target: WebTarget, options?: {state?: 'visible' | 'hidden', timeout_ms?: number}): void", "Visible, 10000 ms by default, 0–30000. Throws wait_timeout.", `page.wait({role:"button",name:"Send"})`},
	{"page", "evaluate", "browser_evaluate", true, "script", "<T = unknown>(script: string, arg?: unknown): T", "Run JavaScript in this page: an expression, or a function called with arg. Awaits a Promise. Returns JSON data or undefined. Script, arg and result are up to 64 KiB each. 3.5 s for synchronous execution, 4 s including Promise resolution. A hung tab may close. Throws evaluate_failed with the page's error. Counts as an input.", `return page.evaluate<string | null>("sel => document.querySelector(sel)?.textContent", "h1")`},
	{"page", "cdp", "browser_cdp", true, "method", "(method: string, params?: Record<string, unknown>): unknown", "Call one Chromium DevTools method on this page (4 s). Nested JSON arrays allowed in params. Use screenshot and page.resize for captures and viewport changes. Debugger and profilers are blocked. No events. Params are up to 64 KiB, the result up to 256 KiB. Throws cdp_failed with Chromium's error. Page.navigate takes the URLs of goto. Methods that reach past the page are unsupported: Browser, Target, Fetch, Security, Tracing, local files and downloads. Counts as an input.", `return page.cdp("Page.getLayoutMetrics")`},
}

const phoneTypes = `
interface PhoneNode {
 node_id:number; class:string; text?:string; desc?:string; hint?:string; res_id?:string; bounds:readonly number[]
 editable?:boolean; clickable?:boolean; enabled:boolean; checked?:boolean; scrollable?:boolean
 long_clickable?:boolean; focused?:boolean; selected?:boolean; password?:boolean
}
interface FoundNode extends Omit<PhoneNode, "node_id"> {
 node_id?:number; text:string; desc:string; hint:string; res_id:string; editable:boolean; clickable:boolean
}
interface ListRow { text:string; desc?:string; res_id?:string; class:string; bounds:readonly number[]; group?:string }
interface Screen {
 nodes:readonly PhoneNode[]; package:string; tree_package?:string; screen_on:boolean; is_locked:boolean
 ime_visible:boolean; truncated:boolean; node_count:number; omitted?:number; hidden_protected?:number
 windows:readonly {type:string; package?:string; title?:string; bounds:readonly number[]; active?:boolean}[]
}
interface CompactScreen extends Omit<Screen,"nodes"> { format:"compact"; tree:string }
interface Action { outcome:"sent"|"not_sent"|"unknown"; screen?: CompactScreen; window_changed?:boolean; app_changed?:boolean; [key:string]:unknown }
`
const browserTypes = `  type PageLabel = ` + "`" + `p${number}` + "`" + `
  type WebRef = ` + "`" + `@${number}` + "`" + `
  type WebKey = "Enter" | "Tab" | "Escape" | "Backspace" | "Delete" | "ArrowUp" | "ArrowDown" | "ArrowLeft" | "ArrowRight" | "Home" | "End" | "PageUp" | "PageDown" | "Space"
  type WebTarget =
    | WebRef
    | { ref: WebRef, role?: never, name?: never, css?: never }
    | { role: string, name: string, ref?: never, css?: never }
    | { css: string, ref?: never, role?: never, name?: never }

  interface Tab {
    readonly label: PageLabel
    readonly openedBy: "agent" | "owner" | "site"
    readonly opener?: PageLabel
  }

  interface Snapshot {
    readonly url: string
    readonly title: string
    readonly page: PageLabel
    readonly nodes: readonly {
      readonly role: string
      readonly name: string
      readonly ref?: WebRef
      readonly checked?: boolean
      readonly disabled?: boolean
      readonly href?: string
      readonly value?: string
    }[]
    readonly truncated: boolean
  }

  type BrowserReceipt = ActionReceipt

  interface ActionReceipt {
    readonly popups: readonly Tab[]
    readonly blockedPopups?: number
  }

`

func typeTitle(s string) string         { return strings.ToUpper(s[:1]) + s[1:] }
func (o operation) optionsName() string { return typeTitle(o.name) + "Options" }
func (o operation) method() string {
	return o.name + strings.ReplaceAll(o.signature, "$", o.optionsName())
}

// Type declarations and focused options come from the actual validator.
func optionType(p map[string]any) string {
	if v, ok := p["const"]; ok {
		return fmt.Sprint(v)
	}
	if values, ok := p["enum"].([]string); ok {
		return `"` + strings.Join(values, `" | "`) + `"`
	}
	if props, ok := p["properties"].(map[string]any); ok {
		required, _ := p["required"].([]string)
		var fields []string
		for _, k := range slices.Sorted(maps.Keys(props)) {
			if k == "return_screenshot" {
				continue
			}
			sep := "?: "
			if slices.Contains(required, k) {
				sep = ": "
			}
			fields = append(fields, k+sep+optionType(props[k].(map[string]any)))
		}
		prefix := ""
		if _, ok := p["type"].([]string); ok {
			prefix = "string | "
		}
		return prefix + "{ " + strings.Join(fields, ", ") + " }"
	}
	if p["type"] == "integer" {
		return "number"
	}
	return p["type"].(string)
}
func apiDeclarations(target string) string {
	var b strings.Builder
	b.WriteString("declare namespace DroidPod {\n")
	if target != "browser" {
		b.WriteString(phoneTypes)
		fmt.Fprintf(&b, "type PhoneTarget = %s\n", optionType(selectorProp("", true)))
		for _, o := range operations {
			if o.receiver == "phone" && o.action != "" && o.name != "back" {
				fmt.Fprintf(&b, "type %s = %s\n", o.optionsName(), optionType(inputContracts[o.action].schema))
			}
		}
	}
	if target != "phone" {
		b.WriteString(browserTypes)
	}
	for _, ns := range []string{"phone", "browser", "page"} {
		if (ns == "phone" && target == "browser") || (ns != "phone" && target == "phone") {
			continue
		}
		fmt.Fprintf(&b, "interface %s {\n", typeTitle(ns))
		if ns == "page" {
			b.WriteString("readonly label: PageLabel\n")
		}
		for _, o := range operations {
			if o.receiver == ns {
				if ns == "phone" && o.name == "read" {
					b.WriteString("read(options: ReadOptions & {format:'compact'}): CompactScreen\n")
				}
				b.WriteString(o.method() + "\n")
			}
		}
		b.WriteString("}\n")
	}
	return b.String() + "}\n"
}

const phoneGuide = "Phone selectors match all supplied keys. Use text, desc, hint, text_regex, res_id, class, editable, clickable, within or index where supported. Inputs normally return a settled tree. On stale_node or ambiguous_selector read again and choose one match. Stop on protected_ui or blocked_app."
const webTargetGuide = `WebTarget accepts a current snapshot ref as "@5" or {ref:"@5"}, an exact {role,name} or a {css} selector. Use one form at a time.`
const pageGuide = "Use task_id on continuation. Resolve a Page with browser.page(label). Its readonly label stays bound across navigation and popups. " + webTargetGuide + " On stale_ref or ambiguous_selector take a fresh snapshot and choose one match. After unknown inspect tabs and snapshot before deciding what remains. Prefer snapshot, find and click. Use evaluate or cdp for what they cannot do."

func scriptGuide(topic string) string {
	var b strings.Builder
	if topic == "page.label" || topic == "page" || topic == "browser" || topic == "" {
		b.WriteString("\n### page.label\nreadonly label: PageLabel\nTask-local tab identity. A closed label gives page_closed.\nExample: return browser.page(\"p1\").label\n")
	}
	for _, o := range operations {
		key := o.receiver + "." + o.name
		if topic != "" && topic != key && topic != o.receiver && !(topic == "browser" && o.receiver == "page") {
			continue
		}
		fmt.Fprintf(&b, "\n### %s.%s\n%s\n", o.receiver, o.method(), o.notes)
		if o.receiver == "phone" && o.name == "readField" && topic == key {
			fmt.Fprintf(&b, "FindOptions = %s\n", optionType(inputContracts["find"].schema))
		}
		if o.receiver == "phone" && o.action != "" && o.name != "back" {
			schema := inputContracts[o.action].schema
			fmt.Fprintf(&b, "%s = %s\n", o.optionsName(), optionType(schema))
			props := schema["properties"].(map[string]any)
			for _, k := range slices.Sorted(maps.Keys(props)) {
				p := props[k].(map[string]any)
				if v, ok := p["default"]; ok && k != "return_screenshot" && !(o.name == "wait" && k == "return_tree") && !(o.name == "read" && k == "format") {
					fmt.Fprintf(&b, "%s=%v ", k, v)
				}
				if lo, ok := p["minimum"]; ok {
					fmt.Fprintf(&b, "%s %v–%v ", k, lo, p["maximum"])
				}
			}
		}
		example := o.example
		if o.receiver == "page" {
			example = `const page = browser.page("p1"); ` + example
		}
		fmt.Fprintf(&b, "\nExample: %s\n", example)
	}
	if b.Len() == 0 {
		return ""
	}
	if topic == "" || topic == "phone" || strings.HasPrefix(topic, "phone.") {
		b.WriteString("\n" + phoneGuide + "\n")
	}
	if topic == "" || strings.HasPrefix(topic, "browser") || strings.HasPrefix(topic, "page") {
		b.WriteString("\n" + pageGuide + "\n")
	}
	b.WriteString("\nA catch variable is unknown. Use catch (e) { if (e instanceof Error) return e.message; throw e } or catch (e: any) to inspect e?.code.\n")
	if topic == "" {
		b.WriteString("\n```ts\n" + apiDeclarations("both") + "```\n")
	}
	return b.String()
}

func helpResult(id any, topic string) map[string]any {
	if topic == "" {
		guides := make([]string, 0, len(workflowGuides))
		for _, g := range workflowGuides {
			guides = append(guides, g.Name)
		}
		return scriptToolResult(id, map[string]any{
			"namespaces": []string{"phone", "browser", "page"}, "guides": guides,
			"api_version": scriptAPIVersion, "resource": "droidpod://script-api",
			"hint": "Ask for a namespace, namespace.method or guide topic.",
		})
	}
	for _, g := range workflowGuides {
		if topic == g.Name {
			return textResult(id, g.Text, false)
		}
	}
	if guide := scriptGuide(strings.ToLower(topic[:1]) + topic[1:]); guide != "" {
		return textResult(id, guide, false)
	}
	return scriptArgError(id, "Unavailable topic "+strconv.Quote(clipRunes(topic, 60))+". Call help with no arguments.")
}
