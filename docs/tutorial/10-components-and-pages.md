# Lesson 10 — Composing pages from components

**Goal** — Follow a component from its input fields to a rendered page.
Use the working contact form to see how a button, a handler and a route
fit together, then design a fourth form control.

The EDN excerpts in this lesson show **binding maps** from package
source. A key names a field, or a path through a particular reference.
`[:value x]` supplies data and `[:ref :namespace/name]` uses another
function. These excerpts belong inside a package declaration. For
standalone declarations that you can send to MCP, see
[Create a function](../AI_CONTEXT.md#create-a-function).

**Concepts introduced**: `web.components`, `:button`, `:input`,
`:textarea`, `:select`, `:option`, `:checkbox`, `:form`,
`:link`, `:image`, `:card`, the text/layout set (`:heading`,
`:paragraph`, `:stack`, `:row`, `:nav-bar`, `:unordered-list`,
`:list-item`, `:table`, `:table-row`, `:table-cell`,
`:table-header-cell`, `:field-label`), convenience templates
(`:submit-button`, `:click-button`, `:navigate-button`,
`:custom-button`), `:dispatch-action`, `data-action`,
`/assets/graphden-runtime.js`, `submit-form` handler,
`navigate` handler, `:html-page-route`, `:html-page-handler`,
`:html-page-rendered`, `:stylesheet-route`,
`:custom-stylesheet`, `:graphden-runtime-scripts`,
`:graphden-page-head`, `/assets/graphden-components.css`.

## The starter component library

`web.components` builds on `:hiccup`. Each component exposes fields
such as label, content or children.
The optional `:attrs` map carries HTML attributes. The ten
form primitives are `:button`, `:input`, `:textarea`, `:select`,
`:option`, `:checkbox`, `:form`, `:link`, `:image` and `:card`;
a text/layout set (`:heading`, `:paragraph`, `:stack`, `:row`,
`:nav-bar`, lists, tables, `:field-label`) covers the rest of a
page. Browse the namespace in the Explorer — each row's
description says what it renders and which slots it takes.

Open `app.contact-demo/_contact-demo-form`. Its `:children` input builds a
list of three components. Here is that part of its `:bind` map.

```edn
{:children
 [:list-builder
  {:tail :append-only
   :items [[:ref :app.contact-demo/_contact-demo-email-input]
           [:ref :app.contact-demo/_contact-demo-message-textarea]
           [:ref :app.contact-demo/_contact-demo-submit-button]]}]}
```

Read the items in order. Each reference contributes one rendered child.
A literal list would supply the same data every time. The builder lets
each component compute its own result. Its tail policy permits adding
items at the end and protects the existing prefix.

`:attrs` comes from `:hiccup`. A map can supply `:class`, `:id` or
`:placeholder`.
Components with a platform shape pre-merge it, in two directions:
`:link` and `:image` put their required `:href` / `:src` + `:alt`
on top of your `:attrs`, so you can't lose the shape; `:card` and
`:checkbox` put their default `{:class "card"}` /
`{:type "checkbox"}` underneath, so your `:attrs` win on conflict
(open `:_card-attrs` and `:_link-attrs` in the Explorer to see the
two `:merge` orders).

## Try it: the smallest example

In the editor, extend `web.components/button` as `tutorial-button`.
Bind `Run` to `label` and `{"class":"primary"}` to `attrs`. Run the
child to see its preview. Then extend `web.html/wrap-element` as
`tutorial-section` and bind `section` to `tag`. For `content`, use
**Bind → Choose function** and select `tutorial-button`. Confirm
with **Bind** and run the section to see the nested button.

Open `/demo/contact` on an installation with the contact demo. Find
**Send**, inspect the button in your browser and look for
`data-action="submit-form"` and `data-target="#contact-result"`.

Now find `_contact-demo-submit-button` under `app.contact-demo` in the
Explorer. It inherits `web.components/submit-button`. Its entire `:bind`
map fits on two lines.

```edn
{:label [:value "Send"]
 [:attrs :extras] [:value {:data-target "#contact-result"}]}
```

`:label` supplies the visible text. The vector key reaches the `:extras`
field of the function that builds `:attrs`. It leaves the submit action
and button type in place. A single literal binding on `:attrs` would
occupy that whole field. A parent binding and a binding beneath it
cannot both supply the same part of a record.

Compare the button with `_contact-demo-email-input`. That component
supplies its whole attribute map in one binding.

```edn
{:attrs [:value {:name "email" :type "email" :required true
                 :placeholder "you@example.com"}]}
```

The input's `name` is the key the server will read on submission. Try
submitting an invalid email address and then a valid example such as
`reader@example.org` with a short message. Watch when the browser
actually sends a request.

## Data and its view

A value and the UI that displays it have different contracts. For example,
form state may contain a text value while `view(state)` returns
`web.html/UiView`: a checked Hiccup value carrying the `:ui-view`
representation marker. `web.html/as-ui-view` constructs that boundary; it
does not install event handlers or convert DOM input back into a saved value.

A precise text or color input rejects a view even if its underlying data
looks compatible. `web.html/encode-view` explicitly projects a view back into
data, preserving `:secret` and other markers. It neither changes future
callable signatures nor grants execute permission or browser support. Use
it when the representation itself is the data you intend to pass, not to
extract a form's input value. See
[TYPES.md — Values and UI Views](../TYPES.md#values-and-ui-views) and
[where a callable runs](09-higher-order-functions.md#where-a-callable-runs).

## Wiring a click handler

Click behaviour rides on `data-action="X"` attributes that a
small JS dispatcher routes to a registered handler. The platform
provides these handlers.

| `data-action` | Behaviour |
|---|---|
| `navigate` | Reads `data-href`, sets `window.location.href`. |
| `submit-form` | Finds the nearest `<form>` ancestor, POSTs its fields, swaps the response into `data-target` (CSS selector) or back into the form. |

The third handler, `custom`, evaluates an inline JS body. See
[Lesson 11](11-custom-script-escape-hatch.md).

Four convenience templates cover the common cases — each pre-
wires the matching `data-action` so you only think about the
visible bits:

| Template | Values used | Renders |
|---|---|---|
| `:submit-button` | `:label`, `:extras` | `<button data-action="submit-form" type="submit">label</button>` |
| `:navigate-button` | `:label`, `:href`, `:extras` | `<button data-action="navigate" data-href="...">label</button>` |
| `:click-button` | `:label`, `:action`, `:extras` | `<button data-action="<your-action>">label</button>` |
| `:custom-button` | `:label`, `:body`, `:extras` | `<button data-action="custom" data-custom-handler="...">label</button>` |

For a navigation button the browser needs the destination in
`data-href`. The rendered Hiccup value for an About link looks like this.

```edn
[:button {:data-action "navigate" :data-href "/about"} "About"]
```

When reading a template, follow its `:attrs` reference to see where
`:href` and `:extras` enter the composition. The table describes the
values a template uses. The exact paths depend on the references in
the selected function.

### The raw form

Open `web.runtime/dispatch-action`. Its `:bind` map starts with an empty
map and writes the caller's action under `:data-action`.

```edn
{:map [:value {}]
 :key [:value :data-action]
 :value [:project [:action]]}
```

`[:project [:action]]` reads the caller's field. Follow the merge inside
`:submit-button` to see how the component combines the action, its
button type and the caller's extra attributes.

## Adding a page route

A page route combines a path with a handler. In `app.page/html-page-route`
look for the following binding.

```edn
{[:items :item-1 :value :handler] [:ref :app.page/html-page-handler]}
```

The vector follows the route's list and method entry to the handler.
`html-page-handler` uses `html-page-rendered` to produce the response
body. Follow that reference to see the title, head, body and scripts
going into the page.

In `app.contact-demo/_contact-demo-page-handler`, two of those bindings
look like this.

```edn
{[:body :title] [:value "Contact (Graphden demo)"]
 [:body :body] [:ref :app.contact-demo/_contact-demo-page-body]}
```

The first `:body` in each path selects the response body. The second
`:body` in the last path selects the content of the HTML document.
The path tells you which occurrence you're configuring. Use the
current definition when reading a different template.

Serving a new route also requires registering it with a router. The
contact demo below shows how the installed application does this.

### When the simple template isn't enough

`:html-page-route` is GET-only. For other shapes drop down:

- **Same path, multiple methods** (e.g. GET + POST on
  `/contact`): use `:html-page-handler` (just the Ring
  handler — no route wrap) on the GET side of a method-map
  merge. The contact-form demo (`app/contact-demo/fns.edn`)
  does this. Follow `:_demo-contact-get-data` and
  `:_demo-contact-post-data` to `:_demo-contact-methods` and
  `:demo-contact`.
- **Non-Ring sinks** (write the rendered HTML to a file,
  return it as an email body): use `:html-page-rendered`
  which returns the raw text.

Choose the layer that returns the value your caller needs. A rendered
string, a callable handler and a route entry play different roles.

## Wiring the runtime

A button with `data-action` needs the browser dispatcher. Inspect the
scripts binding in `_contact-demo-page-handler` and follow the reference
to `app.editor/graphden-runtime-scripts`.

`:graphden-runtime-scripts` (in `app/editor/fns.edn`) is a
two-element list:

1. `<script src="/assets/graphden-runtime.js">` — loads the
   dispatcher + built-in handlers (`submit-form`, `navigate`,
   `custom`).
2. An inline `<script>` calling
   `bindActionDispatch(document.body)` on `DOMContentLoaded`
   so the runtime starts routing clicks.

After this any button in the page body whose `:attrs`
were built with `:dispatch-action` / `:dispatch-custom` /
`submit-form` will work — no extra wiring.

> **Why not `/assets/editor.js`?** That bundle is the whole
> editor and initialises the graph renderer + WebSocket
> subscriptions that crash a non-editor page.
> `/assets/graphden-runtime.js` is the minimal subset — just the
> dispatcher + built-in handlers.

## A full page: the contact-form demo

`app.contact-demo` (shipped) composes the form primitives, the
`web.runtime` attrs builders (`:dispatch-action` /
`:dispatch-custom`) and the page templates into a working
contact form.
Visit `/demo/contact` in the running editor; the page is:

```text
┌──────────────────────────────────────────────────────┐
│  Contact us                                          │
│                                                      │
│  Demo — every element on this page is composed       │
│  from web.components + web.runtime fn-defs.          │
│                                                      │
│  [you@example.com .....................]             │
│  [Tell us how we can help.........]                  │
│  [                                ]                  │
│                                                      │
│  [ Send ]                                            │
│                                                      │
│  (← submit response swaps in here)                   │
└──────────────────────────────────────────────────────┘
```

Source: `resources/packages/app/contact-demo/fns.edn`. The
shape:

1. `:_contact-demo-email-input` — `:parent :input`, `:attrs`
   bound to a literal `{:type "email" :name "email" ...}`.
2. `:_contact-demo-message-textarea` — same shape for textarea.
3. `:_contact-demo-submit-button` — `:parent :submit-button`,
   `:label` bound to `"Send"` and `[:attrs :extras]` supplying the target.
4. `:_contact-demo-result-panel` — empty `<div id="contact-result">`.
5. `:_contact-demo-form` — `:parent :form`, children = the first three
   items above in order.
6. `:_contact-demo-page-body` — header + intro + form + result
   panel wrapped in a sized `<div>`. Plus an outside-the-form
   `:_contact-demo-custom-button` (`:parent :custom-button`)
   demonstrating the escape hatch, and a live clock (Lesson 14).
7. `:_contact-demo-page-handler` — one fn-def with
   `:parent :html-page-handler` configuring title, body, head and
   scripts under the response body.
8. `:_demo-contact-{get,post}-data`, `:_demo-contact-methods`,
   `:demo-contact` — the method-map merge so GET and POST
   share the `/demo/contact` path.

## Try it: extend the demo

Design a name field for a copy of the demo. Start with the email
component's `:attrs` binding and change four values.

```edn
{:attrs [:value {:type "text" :name "name"
                 :placeholder "Your name" :required true}]}
```

In a package you maintain, give this input its own declaration and add a
qualified reference to it in your form's `:children` builder. To put the
name first, define the order in your own builder. Appending to the
existing list places it last. Keep the result panel outside the form.

Predict what changes in the submission. The browser sends `name` with
`email` and `message`, but `_contact-demo-email-from-form` still reads
only `"email"`. To greet the user by name, the response must also read
the new key. Check your prediction in the browser's Network panel when
you serve your copy.

## What's next

Lessons 01–09 covered the graph model. This lesson turns it on
itself: every element on a user-facing page is a fn-def, the
dispatch is graph-visible, the response is a fn-def too. The
escape hatch for the 20% of behaviour the components don't
cover (a custom hover effect, a one-off computed style) is
Lesson 11's `:custom-script` block.

To publish a handler on a configured app host, see
[Lesson 30](30-apps.md).

## Appendix: styling

`:graphden-page-head` injects a `<link rel="stylesheet"
href="/assets/graphden-components.css?v=…">` tag into `<head>`.
The stylesheet (`resources/packages/app/editor/components.css`)
uses tag-level selectors (`button`, `input`, `textarea`, `form`,
`a`, `img`, `h1-h3`) so the platform components get sensible
defaults — padding, focus rings, primary-button color for
`type="submit"`, form gap — without any inline `:style` attrs at
the call site. CSS design tokens (`--gd-primary-bg`,
`--gd-radius`, etc.) live at the top of the file; re-theme by
overriding them in your own stylesheet appended to `:head`. An empty head list leaves the page with browser defaults unless
another asset supplies styles.

For inline styles, follow `web.components/wrap-custom-style`. Its
binding `{:body [:project [:content]]}` passes CSS text into the
style tag. To serve a stylesheet separately, inspect
`app.page/stylesheet-route` and its referenced handler. Check the
response's `Content-Type` and the page's `<link>` URL in the Network
panel. A page that never requests your stylesheet cannot pick up edits
to it.
