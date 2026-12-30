# Lesson 11 — The `:custom-script` escape hatch

**Goal** — Follow a JavaScript body from a saved graph binding to a
browser click, and decide whether a page needs a script tag or a handler.
Use only trusted source on an origin you control. Never splice form data
or other untrusted text into executable JavaScript.

**Concepts introduced**: `:js-source` type alias,
`:custom-script`, `:wrap-custom-script`, `:dispatch-custom`,
`data-action="custom"`, `data-custom-handler`, escape hatch.

## When you'd reach for this

Lesson 10 covered the platform components and the two
built-in click handlers (`navigate`, `submit-form`). Real
sites usually need a sliver of behaviour outside that scope —
a tooltip on hover, a date-picker library, a confetti burst
on form submit, scroll-to-anchor, etc. Rather than every such
need becoming a feature request for the platform, the escape
hatch lets you drop in raw JS through the same fn-def surface
you use for everything else.

Two shapes, picked by where you need the JS to live:

| Where the JS runs | Use |
|---|---|
| Once, when the page loads (script setup) | `:wrap-custom-script` in the page's `:scripts` list |
| Per-click on a button | `:dispatch-custom` bound to the button's `:attrs` |

## Page-level inline JS

`web.components/wrap-custom-script` constructs a script tag for a page's
scripts list. Open its package declaration. Its `:bind` map contains
one projection.

```edn
{:body [:project [:content]]}
```

Read this from right to left. The template takes the value of `:content`
and supplies it to the wrapper's `:body`. The configured type on the
target is `:js-source`. The projection matters when you follow the body
through more than one declaration.

For example, the following script adds browser tooltips to elements
carrying a `data-tip` attribute. Place the script after the elements
when serving your own page.

```javascript
document.querySelectorAll('[data-tip]').forEach(element => {
  element.title = element.dataset.tip;
});
```

### When to use `:custom-script` instead

`web.components/custom-script` returns the source text itself. Its
`:bind` map is `{:value [:project [:body]]}`. Use a named source when
more than one caller needs that text. A caller that needs a tag must
still wrap it. The click handler below takes the text directly.

## Per-click inline handlers

`:dispatch-custom` builds the button-attrs shape
`{:data-action "custom" :data-custom-handler <body>}`. The
runtime's `custom` action handler reads `data-custom-handler`
on click and evaluates it as:

```javascript
(new Function('btn', 'event', 'host', body))(btn, event, host);
```

So your JS body has three bindings in scope:

| Binding | What |
|---|---|
| `btn` | The clicked button element (has `dataset.*` for any extra `data-*` attrs you attach) |
| `event` | The click event (`event.target`, `event.preventDefault()`, …) |
| `host` | The dispatch host element (the root the dispatcher was bound to) |

On `/demo/contact`, **Wave at me** toggles the result panel without
a server request. In `app.contact-demo/_contact-demo-custom-button`,
the `:bind` map shows exactly where the text goes.

```edn
{:label [:value "Wave at me"]
 [:attrs :extras] [:value {:type "button"}]
 [:attrs :maps :item-0 :maps :item-1 :body]
 [:value "var t = document.getElementById('contact-result'); t.textContent = (t.textContent.trim() === '👋') ? '' : '👋';"]}
```

The longer key reaches the handler through two lists of maps. The
shorter one sets the button type so the click won't submit the form.
These paths describe this particular package composition. Follow the
fields of the selected function if you use a different template.

## What happens on parse / runtime error

If your body is syntactically invalid JS or throws at
runtime, the `custom` action handler catches the error and
logs it to `console.error` — the click is a silent no-op,
sibling buttons keep working. The point: a typo in one
escape-hatch body doesn't take down the rest of your page.

```text
custom handler: parse failed — Unexpected token '%'
custom handler: runtime error — Cannot read properties of null
```

Both surface in DevTools. There's no syntax check at graph-save
time — the runtime JS parser is the only validator.

## Editor widget

The input panel shows the fields the selected function exposes.
Look for the text value and check its path. A JS body is a string.
When editing a text field, enter the JavaScript itself, without the
double quotes used around a string in EDN. The editor checks the input
contract. Only the browser running that script can check its behavior
against the page's actual DOM.

## Try it: a script fn, in the editor

Extend `web.components/custom-script` as `tutorial-source`. Bind
`document.title = 'Graphden';` to `body` as plain text. Run the child.
The result is the source string. The editor's page title stays the same.

1. Open `web.components/custom-script` in the Explorer. Follow `:body`
   through the projection to `:value`.
2. Open `wrap-custom-script` and compare its return type. The wrapper
   builds a tag, while `custom-script` supplies source text.
3. In the contact demo, inspect **Wave at me** in the browser's
   Elements panel and find `data-custom-handler`. Match its value to
   the binding above. Keep the Network panel open while clicking it
   twice. The emoji appears and disappears without a form POST.

## Try it: extend `/demo/contact`

Try a new handler locally in the loaded demo's DOM before putting it
in your own package. Select the **Wave at me** button in the browser's
Elements panel. Replace only the value of `data-custom-handler` with
the following text.

```javascript
document.querySelector('textarea[name=message]').value = "Hi, I'd like to know more about ...";
```

Click the button. The message field fills with the template. Reload
the page to discard the local change. To keep it in a copy of the demo,
change the source string in the binding for the handler body and the
label to `Use template`. Leave the separate button type binding intact.

## Next

[Lesson 12 — State: cells, swap, and a graph-native cache](12-state-cells-and-caches.md)
