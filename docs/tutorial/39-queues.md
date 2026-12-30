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

Use the isolated lesson branch. Services and messages survive branch
deletion. Keep the queue name, service UUID and message UUID separate.

1. Run `random-uuid` once and click **Copy result**. Keep the UUID in
   a note. Use just that text as a fresh queue name in both graphs.
   A function reference would generate a new name on every call.
2. On `core.system/parse-json` choose **⋯ → Extend**, name your child
   `tutorial-queue-handler` and **Save**. Under **Remaining inputs** bind
   `string` to the text `not JSON` and `keywordize` to the boolean `true`.
   This handler ignores the message and fails on a fixed string so you
   can repair the graph while keeping the message unchanged.
3. Extend `storage.queue/pg-queue-consumer` as `tutorial-queue-worker`.
   Bind `queue` to your copied UUID as plain text. For `handler`, use
   **Choose function** to select `tutorial-queue-handler` and confirm
   **Bind**. Keep the default lease interval.
4. Open **⋯ → Service settings** on the worker. Check the lesson branch,
   keep **Enabled** checked and click **Create & reconcile**. Record
   the service UUID. Wait for a running copy before publishing.
5. Extend `storage.queue/queue-publish` as `tutorial-queue-publish`.
   Bind `queue` to the same UUID as plain text. Bind `payload` to
   the JSON string `"original"`, including both quotes. Keep the default
   delay of zero.
6. Open **Run**, confirm the side effects and click **Run** once.
   History is saved automatically. Record the execution ID and returned
   message UUID. Under **Operate → Queues** find the exact message.
   After five failed attempts it becomes **dead**. Allow about 25 seconds,
   longer on a busy executor. Do not republish while waiting.
7. Return to the editor. In the worker's **Service settings**, clear
   **Enabled**, choose **Save & reconcile** and wait for the worker to stop.
8. In **Operate → Queues** click **Requeue** on the same dead message.
   Its state becomes pending with zero attempts and no error. The stopped
   worker leaves the message pending.
9. Return to `tutorial-queue-handler`. Under **Bound inputs** choose
   **Edit** beside `string`. Enter the two characters `{}` as plain text
   and click **Save**. Enable and reconcile the same worker. The parser
   now succeeds. Check the successful downstream execution and confirm
   the original message has disappeared after acknowledgement.
10. Disable the worker again, reconcile and wait for it to stop. Click
    **Finish** and choose cleanup. Remove the service before deleting
    the branch if cleaning up manually.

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
shipping the order. The practice handler above deliberately parses a
constant to isolate retry behavior. An order handler needs the actual payload.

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
