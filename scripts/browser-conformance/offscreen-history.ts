// Run as the body of an MCP browser script against server.py on an idle phone.
const first = args.base
const second = first + "next"
const page = browser.open(first)
page.goto(second)

function historyState() {
  const h = page.cdp("Page.getNavigationHistory") as {
    currentIndex: number
    entries: { url: string }[]
  }
  return { index: h.currentIndex, urls: h.entries.map(entry => entry.url) }
}

const before = historyState()
if (before.urls[before.index] !== second || before.urls[before.index - 1] !== first) {
  throw new Error("Fixture did not create two consecutive history entries")
}

// A live tab would keep this marker. Verify that the test actually evicted it.
page.evaluate("window.__fixtureLive = true")
const others = [browser.open(first), browser.open(first), browser.open(first), browser.open(first)]
if (page.snapshot().url !== second || page.evaluate("window.__fixtureLive === true")) {
  throw new Error("Expected a new renderer at the second URL")
}
const restored = historyState()
if (restored.index !== before.index || JSON.stringify(restored.urls) !== JSON.stringify(before.urls)) {
  throw new Error("Restore shifted the selected entry or changed the history")
}
page.back()
if (page.snapshot().url !== first) throw new Error("Back did not return to the first URL")

// Restore again with a forward entry. A fallback load would discard it.
for (const other of others) other.snapshot()
if (page.snapshot().url !== first) throw new Error("Second restore lost the current URL")
const again = historyState()
if (again.index !== before.index - 1 || JSON.stringify(again.urls) !== JSON.stringify(before.urls)) {
  throw new Error("Second restore lost forward history or added a bootstrap entry")
}
return true
