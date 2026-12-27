// DroidPod 1.0 design fixture. Illustrates the checked script examples.
// The host injects phone and/or browser according to the authorized target.
// The shipping declarations and help must come from the operation definitions.
declare namespace DroidPod {
  type PageLabel = `p${number}`
  type WebRef = `@${number}`
  type WebTarget =
    | WebRef
    | { role: string, name: string, css?: never }
    | { css: string, role?: never, name?: never }

  interface Tab {
    readonly label: PageLabel
    readonly openedBy: "agent" | "owner" | "site"
    readonly opener?: PageLabel
  }

  interface Snapshot {
    readonly page: PageLabel
    readonly nodes: readonly {
      readonly role: string
      readonly name: string
      readonly ref?: WebRef
    }[]
    readonly truncated: boolean
  }

  type BrowserReceipt = ActionReceipt

  interface ActionReceipt {
    readonly popups: readonly Tab[]
  }

  interface Browser {
    open(url: string, options?: { mode?: "desktop" | "mobile" }): Page
    tabs(): readonly Tab[]
    /** Resolve an existing page of the bound task. Never opens a new tab. */
    page(label: PageLabel): Page
  }

  interface Page {
    readonly label: PageLabel
    goto(url: string): void
    back(): void
    reload(): void
    close(): void
    snapshot(): Snapshot
    find(target: WebTarget): Snapshot["nodes"]
    readField(target: WebTarget): string
    click(target: WebTarget): ActionReceipt
    paste(target?: WebTarget): BrowserReceipt
    type(text: string, options: { target: WebTarget }): ActionReceipt
    scroll(direction: "up" | "down"): void
    wait(target: WebTarget, options?: {
      state?: "visible" | "hidden"
      timeout_ms?: number
    }): void
    /** Run JavaScript in the page: an expression, or a function called with arg. */
    evaluate<T = unknown>(script: string, arg?: unknown): T
    /** Call one Chromium DevTools method on this page. */
    cdp(method: string, params?: Record<string, unknown>): unknown
  }

  // Only the phone methods and selectors used in these examples are shown.
  type PhoneTarget = { text: string } | { hint: string }

  interface Phone {
    openApp(name: string): void
    wait(target: PhoneTarget): void
    click(target: PhoneTarget): void
    type(text: string, options: { target: PhoneTarget }): { value_matches: boolean }
  }
}
