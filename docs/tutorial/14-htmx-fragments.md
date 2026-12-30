# Lesson 14 — Live fragments: htmx from the graph

**Goal**: by the end of this lesson your page has a button that
fetches a server-rendered fragment and swaps it into the page —
no custom JS, no page reload — with the data, the markup and the
wiring all visible in the graph.

**Concepts introduced**: `web.htmx` (`:hx-get-attrs`,
`:hx-post-attrs`, `:hx-button`, `:hx-swap-mode`,
`:sse-connect-attrs`), `:fragment-route` /
`:html-fragment-handler` / `:sse-fragment-handler` (app.page),
`:wake-on-writes`, `:with-htmx` / `:with-htmx-sse`,
`/assets/htmx.min.js` (vendored — no CDN).

## The idea

The editor's own popovers work this way (see
`docs/PARTIALS.md`): an element carries `hx-get="/partials/…"`,
htmx fetches the URL, and the returned HTML swaps into a target.
`web.htmx` gives your pages the same vocabulary. A *fragment* is
just a fn returning hiccup, served by `:fragment-route` as
`text/html` with no page shell — htmx drops it into the DOM.

Each request executes the fragment's graph afresh, so whatever
the graph computes — a query, a counter, a clock — is live.

## Try it in an isolated HTML preview

This exercise needs an account browser session, **manage-apps**
access, a deployment with an isolated apps domain and an editable HTML
handler. The handler should respond with HTML for the preview page
and its relative `fragment` request. The installed
`web.response/html-ok-response` shows the response shape.

Choose **Extend** on `web.response/html-ok-response` and save the child
as `tutorial-fragment-handler`. Open the child's input panel. Choose
**Bind** beside `body` and enter the following HTML as text. Use
**Edit** under **Structured inputs** to replace an existing value.

```html
<!doctype html><html><head><meta name="htmx-config" content='{"selfRequestsOnly":false,"withCredentials":false,"allowEval":false}'><script src="assets/htmx.min.js"></script></head><body><button hx-get="fragment" hx-select="#fragment" hx-target="#out">Refresh</button><div id="out"><p id="fragment">First fragment</p></div></body></html>
```

Open **⋯ → Apps**, choose a unique subdomain label and click **+ Add app**.
Close Apps and choose **⋯ → HTTP → Preview HTML handler → Open HTML
preview**. The preview captures the current branch and starts no
background service. The interactive lesson records the exact app route
for cleanup. If you're working independently, remove the route you
created when you finish.

Keep the preview tab open. Edit only `First fragment` to `Second fragment`
in the graph's saved body. In the preview tab click **Refresh**: htmx makes
an HTTPS request to `fragment`, selects `#fragment` from the response and
replaces `#out`, without a page reload. The full page remains in the response
so opening a fresh preview still gives you the same working button. A handler
can instead branch on `request.uri` and return just the requested fragment;
the demo below uses a separate URL for live updates.

The preview link expires after **two minutes**. If it is denied, return to
the same graph's **HTTP** popover, click **Preview HTML handler** again and
open the new link. Close the expired tab and continue with the new one;
you do not need to recreate the graph. Treat the URL as a temporary
capability: do not share or log it. Deleting its captured branch denies
requests; it never falls back to main.

The sandbox has an opaque origin and cannot read editor or app cookies.
Only the relative vendored `assets/htmx.min.js` script is available. The
explicit htmx configuration permits its cross-origin sandbox request without
credentials or evaluated expressions. Requests stay inside that capsule;
external scripts, redirects, response cookies and streaming responses are
not allowed. Existing app routes below support the wider page/stream
examples on a configured app origin. On a self-hosted installation without
an isolated apps domain, use such an independently configured origin; the
temporary text/JSON host never serves HTML on the editor origin.

## Try it: a server clock

Open `/demo/contact` on an installation with the contact demo. Find the
clock and open your browser's Network panel. Look for a single request to
`/demo/contact/clock` that stays open. It carries a stream of fragments.

Trace that URL back through the installed `app.contact-demo` package.

1. `demo-contact-clock` associates the path with a GET handler.
2. `_contact-demo-clock-handler` tells the stream what to render.
3. `_contact-demo-clock-fragment` produces a paragraph containing the
   server time in milliseconds.
4. `_contact-demo-clock-panel` receives the updates on the page.

This is the route's `:bind` map. The path and handler live at different
depths, even though the route needs both.

```edn
{:path [:value "/demo/contact/clock"]
 [:items :item-1 :value :handler]
 [:ref :app.contact-demo/_contact-demo-clock-handler]
 [:items :item-1 :value :handler :max-lifetime-ms :value :max-lifetime-ms]
 [:value nil]}
```

Read the last binding carefully. It supplies `nil` to an input of the
referenced handler's lifetime calculation. That calculation provides a
default. The reference itself remains intact.

## Auto-refresh — `:trigger`

For a page that polls an ordinary HTML endpoint instead, set the
`:trigger` field of `web.htmx/hx-get-attrs` to `"load, every 5s"`.
The corresponding HTML on a page that already loads htmx would look
like this.

```html
<div hx-get="/fragments/clock" hx-trigger="load, every 5s">Waiting…</div>
```

Here `/fragments/clock` stands for a GET route you supply with
`app.page/fragment-route`. Each request must finish with an HTML
fragment. The demo's stream stays open, so it needs a different client.

For a concrete check, open `web.tests/hx-get-attrs-carries-url-and-nil-options`.
Compare the URL with the expected map. An absent target lets htmx update
the triggering element itself. The `:swap` field controls how to insert
the fragment.

## Forms — POST fragments

Put `hx-post` on a form to send its fields. For example, the following
markup sends the same keys that the contact demo reads. It needs a page
with htmx loaded and the demo's POST handler on the same origin.

```html
<form hx-post="/demo/contact" hx-target="#reply">
  <input type="email" name="email" required>
  <textarea name="message" required></textarea>
  <button type="submit">Send</button>
</form>
<div id="reply"></div>
```

To see how a graph produces these attributes, open
`web.tests/hx-post-attrs-carries-target-swap-and-trigger`. The child of
`hx-post-attrs` in this test has the following `:bind` map.

```edn
{:url [:value "/x"] :target [:value "#t"]
 :swap [:value "outerHTML"] :trigger [:value "load"]}
```

Compare its expected attributes with the form. A form should normally
wait for submission, so omit the test's `load` trigger. The demo itself
uses the `submit-form` dispatcher from Lesson 10. Either client can use
the HTML returned by `_contact-demo-post-handler`. Follow the response
back to `_contact-demo-email-from-form` to find the submitted field
name.

## Push, not poll — SSE streams

The stream handler in the contact demo inherits
`app.page/sse-fragment-handler`. Its three bindings select a renderer,
a five-second interval and a wake-up policy.

```edn
{[:render :hiccup :fragment]
 [:ref :app.contact-demo/_contact-demo-clock-fragment]
 [:interval-ms :value :interval-ms] [:value 5000]
 [:wake-on-writes :value :wake-on-writes] [:value true]}
```

The fragment is a function reference. Both settings are literals.
The interval field occurs inside the defaulting calculation. A top-level
interval would replace that calculation.

On the client, `web.htmx/sse-connect-attrs` builds the subscription
attributes. Use `:with-htmx-sse` when the page needs both htmx and its SSE
extension. An isolated HTML preview does not permit streaming. Inspect
the running demo to see the events.

### Event-driven, not just interval-driven

With `:wake-on-writes` enabled, a write on the event bus can schedule an
extra render before the next timer tick. Several writes close together
can share one render. The five-second timer still runs when no one
edits the graph.

Spurious wakes are cheap — a wake is one server-side render plus a
hash compare, and only a **changed** fragment is pushed.

Streams are bounded by design: each closes itself after
`:max-lifetime-ms` (default 5 min, capped at 30) and the
browser's EventSource transparently reconnects, so a page left
open keeps updating through stream generations. A
deployment-wide cap (`GRAPHDEN_SSE_MAX_STREAMS`, default 200)
turns overload into a clean 503 + retry instead of resource
exhaustion.

Live demo: the contact-form demo page (`/demo/contact`, lesson
10) carries exactly this panel — a server clock streaming over
`/demo/contact/clock`; save a change to a function you own and
check the event timestamps against the five-second timer.

## When to use which layer

| Need | Take |
|---|---|
| Click → run a registered JS handler | `:dispatch-action` (lesson 10) |
| Click/submit → fetch a **server** fragment | `web.htmx` + `:fragment-route` (this lesson) |
| Server-pushed live panel (no polling) | `:sse-connect-attrs` + `:sse-fragment-handler` on a `:get-route` (this lesson) |
| One-off DOM behaviour no vocabulary covers | `:custom-script` (lesson 11) |

htmx fragments keep the behaviour server-side: the fragment is a
graph fn you can inspect, type-check, branch and reuse — the same
property the editor relies on for its own UI.

## Next

[Lesson 15 — Executing a fn: free-arg form, history, cancel](15-executing-a-fn.md)
