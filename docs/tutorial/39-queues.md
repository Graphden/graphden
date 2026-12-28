# Lesson 39 — Queues: asynchronous work between services

**Goal**: by the end of this lesson you can hand work from one
service to another without either waiting for the other — publish a
message, run a consumer service that handles it, watch a failing
message retry and then land in the dead-letter state, and keep the
message's shape as a contract in the graph.

**Concepts introduced**: `:queue-publish`, `:queue-message`,
`:pg-queue-consumer` / `:queue-consumer`, `:take` / `:ack` / `:nack`
as swappable backend slots, visibility timeout, retry, dead letter,
the `NOTIFY` wake.

**You need:** an editable worker and handler as described below, permission
to manage persistent services, a self-hosted or dedicated executor and an
available service slot. A shared cloud plan can publish queue
messages but cannot start this consumer. Lesson 35's temporary HTTP publication
does not grant background-process permission or service quota.

## Why a queue, and why Postgres

An HTTP caller waits for a response. A queue lets a producer hand work to a
consumer that runs independently. Graphden stores messages in PostgreSQL:
`FOR UPDATE SKIP LOCKED` claims a due row, a visibility deadline releases the
claim if its worker dies, and failed handling retries before reaching the
`dead` state. A `NOTIFY` wakes an idle consumer. There is no separate broker.

Message delivery is at least once. Make effects idempotent: a worker can perform
an effect and die before acknowledging the message.

## Try it: publish, fail, requeue, repair, acknowledge

Use an isolated branch with an editable worker derived from
`storage.queue/pg-queue-consumer` and a handler that accepts a queue
message. The binding fragments below show the setup a package author can
provide. Choose a fresh queue name such as `tutorial-39-<fresh UUID>` and
use that exact text on both sides. Deleting a branch does not remove queue
messages or service rows.

1. On a child of `storage.queue/queue-publish` named `tutorial-queue-publish`,
   bind `queue` to the new name and `delay-ms` to `0`. Leave `payload` open.
2. **Run** it with payload `"sample"`, with **Save to history** enabled. Record
   the execution ID and the returned message UUID. Operate → Queues now shows
   one pending message on this queue. Publishing alone does not run a consumer.
3. Inspect the prepared handler. It reads `message.payload`, then calls a
   local child of `core.system/parse-json` called `tutorial-queue-parser`.
   On the parser, bind `string` to the text `not JSON` and `keywordize` to
   the boolean `true`. This intentionally fails every time the handler
   runs, without contacting any external service.
4. Under **Remaining inputs** on the worker, bind `queue` to the same
   name. For `handler`, use **Choose function** to select
   `tutorial-queue-handler`. Confirm **Bind**. Leave the optional
   `lease-every-ms` at its default.
5. Open **⋯ → Service settings** on the worker. Select the lesson's exact branch,
   keep **Enabled** on and use **singleton**. Choose **Create & reconcile**.
   Record this service's UUID. Verify that its running instance appears; a
   saved desired-state row alone is not proof that the worker started.
6. Reopen Operate → Queues as it works. Each failed claim increments attempts.
   With the production defaults, retries wait five seconds; after five attempts
   the exact message is **dead** with its error recorded. This can take longer
   on a busy executor. Do not republish while waiting.
7. Disable this worker through its Service settings and **Save & reconcile**.
   Verify its running instance disappears before continuing.
8. In Operate → Queues, find this unique queue's dead message and choose
   **Requeue**. The same UUID becomes pending, with attempts reset to zero and
   the error cleared. It remains pending while the consumer is stopped.
9. On `tutorial-queue-parser`, choose **Edit** beside `string` in **Bound
   inputs**. Enter the two characters `{}` and click **Save**. Enable the
   existing worker again on the same branch. The corrected graph returns
   successfully, so the consumer ACKs the message: that exact message row
   disappears. Inspect its handling execution to distinguish success from a
   manual deletion.
10. Disable the recorded service UUID and verify that no registered running
    instance remains, then **Delete service**. Remove any remaining message by its recorded UUID. Only
    then delete the lesson functions or branch.

The handler has one input called `message`. The queue supplies its
`id`, `queue`, `payload`, `attempts`, `trace-id` and `parent-execution-id`.
In the following binding fragments, the payload reader takes the message
as its collection. The handler passes its input through to that reader
and runs the parser second. Only the parser's saved literal changes during
the repair.

```edn
;; tutorial.queue/payload, derived from core.collections/get
{:configure {[:coll] {:type :storage.queue/queue-message-shape}}
 :bind {:coll [:project [:message]]
        :key [:value :payload]
        :default [:value nil]}}

;; tutorial.queue/tutorial-queue-handler, derived from core.concurrency/do
{:alias-sources {:message {:path [:steps :item-0 :message]
                           :type :storage.queue/queue-message-shape}}
 :bind {:steps [:list-builder
                {:tail :append-only
                 :items [[:ref :tutorial.queue/payload]
                         [:ref :tutorial.queue/tutorial-queue-parser]]}]
        [:steps :item-0 :message] [:project [:message]]}}
```

These fragments assume the message record has been declared in each
input contract. They illustrate the connections within the package.
For a real handler, process the actual payload instead of parsing a
fixed string.

If a publish response is lost, do not blindly run it again: it may already have
queued a message. Stop the known worker before recovery. A known persisted
execution ID can recover its result and exact message UUID. An unidentified
attempt remains unresolved; neither a matching function name nor the latest
queue row proves which message it created. Do not delete messages or services
by a shared name, and do not claim branch deletion cleans up either kind.

The consumer records traced handling executions. A message published by a
persisted Run carries that run's trace identity, so its successful or failed
handling appears under **Downstream calls**. This is an actual background
worker, unlike lesson 35's finite request handler.

## The knobs, and the backend

`pg-queue-consumer` binds its backend references to private definitions:
batches of 10, a 30-second visibility timeout, a five-second empty wait,
a five-second retry delay, and five attempts. Its ancestor `queue-consumer`
also sets a ten-second heartbeat period.

To change backend parameters, start a package composition at the earlier
`storage.queue/queue-consumer` ancestor, where the backend fields are
open. For example, prepare these children in an `orders` namespace.

| Child | Parent in `storage.queue` | Saved values |
|---|---|---|
| `take` | `queue-take` | `queue` = `"orders"`, `batch` = 10, `visibility-ms` = 30000, `wait-ms` = 5000 |
| `nack` | `queue-nack` | `retry-ms` = 500, `max-attempts` = 3 |
| `extend` | `queue-extend` | `visibility-ms` = 30000 |

Keep the message-specific fields open. With a handler named
`orders/ship-order`, the worker's binding map is as follows.

```edn
{:bind {:take [:ref :orders/take]
        :ack [:ref :storage.queue/queue-ack]
        :nack [:ref :orders/nack]
        :extend [:ref :orders/extend]
        :handler [:ref :orders/ship-order]}}
```

The loop, try/ack/nack, heartbeat, and handler call are graph composition. A
broker package can supply different backend primitives to those same open
callable slots. A backend without leases derives `queue-consumer-leaseless`,
which supplies its existing no-op extension callable.

## The contract lives in the graph

As with HTTP (lesson 38), distinguish the transport envelope from the
application data. The queue checks the envelope, but a JSON payload
can carry many shapes. For example, an order might require a text
`sku` and an integer `qty`.

```json
{"sku":"A42","qty":3}
```

Define the record `{:sku :text :qty :int}` in a shared contract.
Check the producer's payload against it before publishing. In the
consumer, extract `message.payload` and check its shape again before
shipping the order. The `payload` reader above extracts the value
without validating it.

Test with a valid order and one with `"qty":"three"`. The second
message should fail before shipment. A thrown validation error triggers
the worker's retry policy, so plan for malformed orders in the dead
letter queue.

## What we glossed over

- Ordering: a single `:singleton` worker drains roughly in publish
  order; a `:pool` of workers handles messages in parallel, and a
  retried message goes to the back of its delay. Strict ordering per
  key is not a promise.
- At-least-once: a worker that dies between handling and acking sees
  the message again after the visibility timeout (a live worker keeps
  renewing its claim, so only a dead one loses it). Make handlers
  idempotent, or key the side effect on the message id.
- Dead letters stay until you requeue or delete them (Organization →
  Queues); there is no automatic sweep.

## Next

[Lesson 40 — The Marketplace](40-marketplace-themes-keymaps.md):
themes, keyboard layouts, and what others published.
