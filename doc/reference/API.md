# Clojure SDK API

Require `copilot.sdk` as `copilot` for primitives and `copilot.sdk.helpers`
as `h` for the text, JSON and scope helpers.

```clojure
(require '[copilot.sdk :as copilot])

(defn reply-text [session prompt]
  (some-> (copilot/send-and-wait!! session {:prompt prompt :timeout-ms 30000})
          :data :content))
```

## Resource lifetimes

| Call | Result and ownership |
|---|---|
| `(with-client [client options] body...)` | Block to open a native client; shut it down when the body exits. |
| `(with-session [session client options] body...)` | Create a session and detach it on exit. Detach does not delete history. |
| `(with-resumed-session [session client id options] body...)` | Resume a saved session and detach it on exit. If the body and detach both fail, the body error remains primary. |
| `(open-client!! options)` | Open an owned client; call `close!!` if not using `with-client`. |
| `(open-session!! client options)` | Open an owned new session; call `close!!` if not using `with-session`. |
| `(resume-session!! client id options)` | Open an owned handle to a saved session. Use `close!!` to detach it if not using `with-resumed-session`. |
| `(session-id session)` | Return the session ID immediately, not on a channel. Save it if the application will resume. |
| `(session-info session)` | Return `:session-id` and `:capabilities`, plus `:workspace-path`, `:transcript-recovery`, and `:permission-mode-result` when supplied. A refused permission mode can include a string `:reason`. `:capabilities` is `nil` if the runtime supplied no capabilities at open or in a notification. Test individual flags with `true?`. |
| `(close!! resource)` | Detach a session or shut down a client. Client close cancels session decision and event callbacks before waiting for detach acknowledgments. A refused detach does not reopen a closing client. |
| `(force-close!! client)` | Stop waiting for detach and shutdown acknowledgments, even if graceful client close is in progress. Wait for local cleanup and the native callback safety barrier. |
| `(delete-session!! client id)` | Permanently remove an exactly listed session from the client's default runtime store and invalidate its matching open handle. Return `nil` on success. Deletion never expands a UUID prefix. |

In a shared service, store each full session ID with its owning user or tenant
in trusted application storage. Before calling `resume-session!!` or
`with-resumed-session`, check the authenticated caller's access against that
record. Pass the stored ID only if the check succeeds. Neither knowing the ID
nor supplying a valid model credential authorizes access to saved history.

On shared runtime-owned storage, use full canonical UUIDs, such as those the
SDK generates for local sessions. Reject caller-supplied prefixes and do not
assign custom IDs that look like abbreviated UUIDs: the SDK looks them up by
prefix on resume, even if you stored the entire custom ID. With an
[application-owned session filesystem](#session-filesystem), the SDK passes
the exact ID without a prefix lookup.

Keep scopes open until operations that use them finish. Blocking functions
and macros do not belong inside `go`. The three scope macros retain the
primary failure when cleanup also fails. Treat a client close failure as
an error, not proof that the runtime released its resources.

Force close cannot confirm what the runtime did with an unanswered request.
Graceful close reports an error if force close interrupts a pending lifecycle
transition or prevents the shutdown acknowledgment, even when local release succeeds.
A graceful caller that joins an active force close also receives an error:
the runtime did not acknowledge graceful shutdown. Either close is a no-op
after successful release. Both callers receive an error if native release fails.

Graceful client close sends a limited number of session detaches at a time.
Each reply makes room for another detach. All detaches and pending session
transitions share one ten-second deadline. If it expires, close reports an
error without sending the remaining detaches.

If a delete's inventory check fails before it sends the delete, that live
session becomes eligible for detach. If the delete was already sent, close
waits for its result without submitting a detach, even if `session.deleted`
has made the ID available again. The ten-second deadline does not apply to
the later runtime shutdown or native cleanup.

Do not shut down a client synchronously from a worker it owns. The SDK
rejects `close!!` and `force-close!!` before changing client state. The
error is `:reverse-callback-client-close` for reverse requests such as
user input or hooks, and `:callback-client-close` for tool, permission,
form, command, MCP OAuth, and `:on-event` handlers, as well as model-list
and trace-context providers. A decision handler cannot detach or delete
its own session from that worker (`:callback-session-close`). This also
applies when the SDK calls a model or trace provider on behalf of the
active handler. An ordinary `:on-event` observer can detach or delete
its session; it has no decision to return.

To hand shutdown off from an ordinary handler, signal the client owner
or start a separate `future` and return. Shutdown can cancel the handler
instead of sending its answer. Filesystem operations that supply data for
teardown must not close their own client or session, even from a
continuation carrying the provider's bindings. They can normally detach a
sibling session, but not during client shutdown: that call would wait
for the very shutdown that needs their response. An independent client
does not share these restrictions.

During graceful close, the runtime can still call the session's initialized
filesystem provider to persist data before detach or to clean up a failed
open. If the runtime refuses to detach an open session, it can still use
that provider during `runtime.shutdown`. This also applies if the runtime
accepted the session but a later setup step failed: the original error
retains the failed detach, and only the initialized filesystem stays
available. A session-end hook becomes eligible only after all required
setup requests succeed, not when the initial create or resume is acknowledged.
A successful detach or shutdown acknowledgment ends access to that session's
provider. A [client filesystem resolver](#session-filesystem) can serve new
requests after detach. The SDK
requests interruption of pending file operations without running application
stream cleanup on the response reader. It cannot stop code that ignores
interruption. Client close gives its reverse-request
workers a shared 500 ms to stop. If work still runs, `close!!` reports
`:reverse-worker-timeout` and still attempts native release. The error
describes local cleanup, not a refusal of the runtime shutdown. Use
interruptible or independently bounded waits in your providers.

The runtime can also invoke a registered `:on-session-end` hook when
it detaches a session that finished opening. If the detach wait expires,
the SDK interrupts the running end hook, stops accepting new end hooks, and
discards any unsent hook output. This does not interrupt an application
filesystem write that the runtime still needs. An end hook can close its own
session handle without joining the detach that is waiting for that hook.
This applies to the hook body and continuations that convey Clojure's
dynamic bindings (for example, `future`). If you submit a continuation to
a Java executor, construct its task with `bound-fn` **inside the hook**.
Do not synchronously close the session on an unbound executor and return
its result to the hook: the SDK cannot distinguish it from an independent
caller that must wait for detach. Do not start another lifecycle operation
on that client from the hook. Other hooks, event observers, permission
handlers, and token providers do not stay active. If an ordinary handler
has finished but its reply is still being prepared when close starts,
the SDK discards the result. This does not recall replies already submitted.

When you detach a session or delete it directly, a successful acknowledgment
stops new decisions and events for that handle before the next runtime frame.
Events accepted before the acknowledgment still go to that handle's subscriptions
and ordinary `:on-event` observer, not to a later handle with the same ID.
Close waits for publication to the channels, not for user code. The observer
can finish after close returns, subject to its queue capacity and 500 ms drain
limit. Repeating an ordinary close on the same handle does not discard those
events. If the observer itself initiated the detach, a later explicit close
from another thread can cancel that observer without affecting a replacement
session. A decision callback already running cannot submit a new decision.
A refusal leaves the handle active. Closing the whole client cancels observers
instead of requesting a session drain.

The native image stays loaded until JVM exit. A client admits at most one
handle for a given session ID. Closing an old handle cannot detach a new
one. Store and resume with the **full ID** returned by `session-id`. Short
UUID prefixes depend on the runtime's session inventory. Interrupting a
prefix lookup releases the pending lookup without sending a resume request.
An eight-character prefix can resolve a persisted session after a completed
turn; opening and detaching an unused session does not guarantee discovery.
When using a session filesystem, supply its exact ID. If the runtime refuses a session
detach, the SDK reports the refusal instead of repeating the detach. Do not
treat the session as closed. If a detach or delete result includes a refusal
reason, it is available under `:reason` in the exception data. Interrupting a caller after it
sends a detach or delete does not undo the request. The SDK waits for its
bounded result and applies an acknowledged change to the handle before
reporting interruption. If a sent create, resume, detach, or delete times out
with a known ID but no acknowledgment, that client cannot reuse the ID:
the runtime may still apply the request. A `session.deleted` notification
received after a written delete times out does not clear this restriction.
If the notification arrived first, the ID can be reused even if the
delete caller later reports a timeout waiting for its own reply. That timeout
does not reopen the old handle or discard a turn result the SDK already
received with its matching event on a session without an observer.
If a delete of an open session
times out, closing the client also closes that handle's subscriptions
before returning; this does not establish whether the data was deleted.
For application-owned storage,
the already initialized filesystem stays available for that ID, not for
other sessions. A late positive detach, a late refusal or ID mismatch on
the open, a shutdown acknowledgment, or closing the connection ends this
access. A late positive detach or delete acknowledgment also ends any
unfinished turn wait on the original handle. It does not undo the reported
timeout, make the ID reusable, or trigger another release request. An explicit
refusal of create or resume is different: the caller can retry that ID. If necessary, reconcile
saved state from a new client. A close that cannot confirm callback
safety reports an error and can defer cleanup. A native call with an unknown outcome can leave a host
quarantined. Quarantined and active hosts count against the same bounded
registry. Do not open replacement clients in a retry loop.

If native shutdown succeeded but removal of the SDK-created temporary home
failed, the host slot is already free. The SDK reports `:private-home-cleanup`
with the generated directory in `:path`. It submits one directory-only retry
to a bounded worker, including when startup failed before it returned a client.
If the retry also fails, it logs the generated directory name and exception
class. If the queue is full, the cleanup error carries the scheduling failure
as a suppressed exception. A caller with a client can close it again to retry
without repeating native shutdown. If the private home is already absent,
cleanup is complete. The SDK does not remove an application-supplied
`:base-directory`.

For deletion, use a full UUID or an ordinary name such as `build-review`.
The public runtime API can expand a short ID to a different session, so
the SDK rejects IDs that look like abbreviated UUIDs (`:ambiguous-delete-id`),
even if the complete custom name is `deadbeef`. For runtime-owned storage,
a client rejects create, resume, or delete with `:session-id-case-conflict`
if it already reserves another spelling of that ID that differs only in
letter case. A case-insensitive store can treat the two as the same session;
the SDK does not redirect a delete to the other spelling.

**Delete targets the client's default store.** The runtime's public delete
accepts an ID, not a directory. A handle opened with `:config-directory`
can be deleted by that client only if the override exactly matches its
explicit `:base-directory`. Otherwise the SDK reports
`:session-delete-store-mismatch` without sending a delete or closing the
handle. To delete a saved session in another directory, detach it, then use
a client whose `:base-directory` is that directory. With `:session-fs`,
close the session and remove its data through the application provider.

Before sending a public delete, the SDK checks the default store's
`session.list` response for one exact spelling, even when it has a handle.
If a case variant is present, it reports `:session-id-case-conflict`.
If the listing does not confirm one exact ID, it reports
`:session-delete-unconfirmed` and leaves the files intact. This also
applies to an open handle. An unnamed local session with no saved turn can
already have workspace files but no entry in `list-sessions`. Detaching
it preserves those files. A handle or `session-metadata` is not a spelling
check: the runtime can echo the ID supplied by the caller.

For a local session you might discard without sending a prompt, set
`:name` **when creating it**, detach it, then delete its exact listed ID.
The pinned runtime lists such a named session after detach without needing
a model turn. For disposable sessions, another option is an
application-owned filesystem or a dedicated `:base-directory` created
solely for that workload. Close the client before the application disposes
of its own storage. Do not remove a shared runtime home. The SDK does
not bypass an unconfirmed listing by editing the runtime's files directly.

Listing and deletion are separate runtime requests, not a transaction
with other clients; coordinate external writers that share a store.
Graceful client close waits for deletions already sent.

## Query and scope helpers

```clojure
(require '[copilot.sdk.helpers :as h])

(defn follow-up [config prompt question]
  (h/with-conversation [s config]
    [(h/query!! s prompt) (h/query!! s question)]))
```

`config` has exactly `:client` and `:session`, with the same option maps
used by `with-client` and `with-session`. Supply the client mode, storage,
model, credentials and tool policy appropriate to the application. No
helper chooses a shared client, a signed-in account, or a permission handler.
The helpers check sensitive arguments themselves, including when Clojure
spec instrumentation is enabled. `with-conversation` checks the session
create options before opening a host, including the filesystem/provider
pair and any static provider's operations. Preflight does not invoke a
factory: the SDK passes it the session handle during open. `query-once!!` also checks the message
and deadline first: malformed messages report `:invalid-message` and invalid
deadlines report `:invalid-timeout`. These validation errors do not carry the
input values. Direct client/session acquisition and turn submission also
check their options and handles in the implementation: an invalid client
or resume ID does not attach the other arguments to a spec error. Checks
that depend on the running host still happen during open. Do not log full
spec errors from arbitrary instrumented functions; they can contain inputs.

For a structured answer, these functions are alternatives with the **same**
message and schema. Each sends the prompt only once. Apply any application
validation to the returned data.

```clojure
(require '[copilot.sdk :as copilot] '[copilot.sdk.helpers :as h])

(defn structured [s message] (h/query-json!! s message))

(defn structured-from-event [s message]
  (let [reply (copilot/send-and-wait!! s message)]
    (h/decode-json (get-in reply [:data :content]))))
```

| Call | Result and ownership |
|---|---|
| `(h/query!! session message)` | Block for this turn's text, or `nil` when there is no text. Borrow the session; never close it. |
| `(h/query-once!! config message)` | The same text result, with one new client and session. Release both before returning or throwing. Use an application-owned client instead of repeatedly opening hosts in a service. |
| `(h/with-conversation [s config] body...)` | Open one client and session, bind `s`, then detach the session and close the client on exit. Keep work that needs either handle inside the scope. |
| `(h/query-json!! session message)` | Send one message with `:prompt` and a `:response-schema` map. Decode **one** JSON value from the final assistant text, on the caller's thread. A JSON `null` returns `nil`; a missing structured reply is an error. |
| `(h/decode-json text)` | Decode JSON without sending a request. Object keys remain strings and decimals remain exact. Malformed input, trailing non-whitespace or more than 128 nested objects/arrays is an error. A schema requests an output shape; the decoder does not validate application rules. |
| `(h/with-subscription [events session] body...)` | Subscribe for the body; close **only** that subscription on exit. It observes the whole conversation. It does not start, wait for, or abort a turn. |

The blocking queries accept the turn's `:timeout-ms` in the message map and
throw on failure. A timeout does not undo accepted work. Use the
[turn primitives](#operations) if you need the final event or want to
choose when to wait.

## Operations

A **turn** is one prompt and its outcome. Choose **one** of these calls per
prompt; each starts a request. A message can be a prompt string or a
[message options map](#message-options).

| Call | Completes when | What the caller gets |
|---|---|---|
| `(copilot/send! session message)` | The runtime accepts the submission. | A result channel for the message ID, not the answer. |
| `(copilot/start-turn! session message)` | The runtime returns this turn's result and the SDK receives the completion event if the reply names one. | A result channel without waiting for the answer. On success it delivers `{:ok event}` for the main assistant's final message, or `{:ok nil}` for an ordinary turn with no reply. |
| `(copilot/send-and-wait!! session message)` | The same turn completion as `start-turn!`. | The caller blocks and gets the event or `nil` directly, or an exception on failure. Do not call it inside `go`. |

With `start-turn!`, keep the session open until you take the result or close
the channel to abandon your wait. Use `await!!` on an application thread or
`<!` on the already-started channel inside `go`. Preparation and lock
acquisition can happen before `start-turn!` returns. Both forms use the
same deadline and [event callback rules](#events-and-history); neither waits
for a subscription reader to consume events or for all session work to stop.

A result channel delivers **one** `{:ok value}`
or `{:error exception}` and closes. `(copilot/await!! result)` blocks a caller
thread, returns the value (including `nil`), or throws. Inside `go`, take the
result with `<!` and inspect it. An event subscription is not an operation.

Interrupting a direct `await!!` does not cancel the operation. If interruption
withdraws its take, it throws `InterruptedException` with the ordinary Java
cleared interrupt status. You may await the same channel again on the same
thread; do not resend the prompt. If the take already claimed the result, it
delivers that result and preserves the interrupt flag instead.
`send-and-wait!!` owns its result channel instead: if interrupted before
it takes the result, it closes that wait and throws `InterruptedException`.
It also checks for interruption at submission, including after waiting for
the client lock. It can withdraw a prompt the connection writer has not yet
claimed; it does not abort a turn already sent to the runtime. Interruption
leaves the calling thread's interrupt flag set.

For the other one-result operations, each channel waits for the condition in
the middle column. Querying state does not wait for that state to change.

| Call | Completes when | Successful value |
|---|---|---|
| `(status client)` | The runtime reports its current status. | Map with `:version`, `:protocol-version` and optional experimental `:host-diagnostics`. This does not enable diagnostics. |
| `(ping client)` or `(ping client message)` | The runtime replies to the control request; no model runs. | Response fields include `:message`, `:timestamp`, and `:protocol-version` when reported. |
| `(auth-status client)` | The runtime reports its current authentication state; it does not sign in. | Status map, including `:authenticated?` when reported. |
| `(list-models client)` | A cached list is available or the shared lookup finishes. | Vector of conversation models, not decision models. Entries can include `:issues` and `:custom-model` metadata. Each caller gets a separate channel; closing it does not cancel other callers. Successful lookups are cached per client. New calls fail once shutdown starts. |
| `(set-extension-host-state-notifications! client enabled?)` | The runtime acknowledges the boolean notification setting. | `nil`. Subscribe with `extension-host-state-events` before enabling. Other application callbacks are unchanged. |
| `(list-sessions client)` or `(list-sessions client filters)` | The runtime returns its current listing. | Vector of metadata. Optional string filters: `:cwd`, `:git-root`, `:repository`, `:branch`. |
| `(last-session-id client)` | The runtime answers the lookup. | Most recently updated session ID, or `nil`. |
| `(session-metadata client id)` | The runtime answers for this ID. | Metadata or `nil` if absent. Pass a nonblank ID string, not a handle. An invalid ID fails only this lookup. `:start-time` and `:modified-time` are `java.time.Instant` values. |
| `(abort! session)` | The runtime acknowledges the session abort, not when all listeners finish. | `nil`. This affects active session work, not just the local wait. |
| `(history session)` or `(history session view)` | The runtime returns its current history, not when an ongoing turn finishes. | Vector of events. Select `:idiom` (default) or `:raw`. |
| `(set-model! session model)` or `(set-model! session model tuning)` | The runtime accepts the change without asking for confirmation. | `nil`. If the switch needs confirmation, `await!!` throws with `:type :model-switch-confirmation-required` and the switch `:result` in `ex-data`. |
| `(switch-model! session model)` or `(switch-model! session model tuning)` | The runtime reports the outcome, including any need for confirmation. | Map with the reported `:status` (`:applied`, `:unchanged`, `:confirmation-required` or `:cancelled`), `:model-id`, `:deferred?`, `:queue-id`, `:model-state` and `:confirmation`. Omitted fields stay absent. |
| `(set-tools! session definitions)` **Experimental** | The runtime accepts this client's complete replacement set. | `nil`. See [tool and permission callbacks](#tool-and-permission-callbacks). |
| `(log! session message)` or `(log! session message options)` | The runtime acknowledges the timeline entry, not when subscribers read it. | `nil`. Optional `:level` is `:info`, `:warning`, or `:error`; `:ephemeral? true` omits the entry from saved history. |
| `(elicit! session form)` | The UI host answers, not when the form appears. | `:action` (`:accept`, `:decline`, `:cancel`), optional `:content` and optional `:_meta`. Preserves host JSON keys. Requires the advertised UI capability; does not read stdin. |

Use `switch-model!` when you need to know whether the model changed.
A deferred change waits for the current turn or another queued change.
The reported model can still be the previous one. Do not resend the request
because it was deferred.

Compaction can take another model call, so neither switch function has a
local timeout. A client can have 64 unanswered switches across both functions.
An excess request fails with `:model-switch-capacity` before submission.
A reply or session retirement releases the slot. Closing the result channel
does not cancel the switch. If you stop waiting, keep the channel to read
the outcome later. Closing the session ends outstanding waits but cannot
undo a change the runtime already made.

```clojure
(require '[copilot.sdk :as copilot])

(defn decline-switch-if-asked [session model]
  (let [result (copilot/await!! (copilot/switch-model! session model))]
    (if (= :confirmation-required (:status result))
      (copilot/await!! (copilot/switch-model! session model {:compaction-decision :cancel}))
      result)))
```

Compaction summarizes earlier messages to fit the new model. A confirmation
leaves the model unchanged. Inspect `:current-tokens` and `:target-limit`
in `:confirmation`. Repeat the switch with the same tuning and
`:compaction-decision :compact` to proceed, or `:cancel` to keep the model
and history. If `:long-context-limit` is present, you can instead request
`:context-tier :long-context`. Only `switch-model!` accepts a decision.

If the new model cannot read an existing compacted history, converting it
to text costs one extra model request. With `[:github :interactive-user?]`
set to `true` at creation, the runtime asks first and identifies the model
in `:history-conversion-model-display-name`. Otherwise it can convert
automatically. Pass `:compaction-decision :cancel` on the first request
to rule out that conversion.

Both functions take a model ID string and an optional tuning map with
`:reasoning-effort`, `:reasoning-summary`, `:context-tier`, and
`:model-capabilities`. Use `[:inference :capabilities]`
for the same capability override at session open. Its `:supports` map can set
`:vision?`, `:tool-calls?`, `:reasoning-effort?`, and `:adaptive-thinking`.
Its `:limits` map can set token or vision limits. An override describes a
model; it does not install a provider, enable a UI, or grant access. Omit
unused fields rather than sending `nil`.

For `elicit!`, pass `{:message text :requested-schema schema}`. Read
`[:capabilities :ui :elicitation]` from `(copilot/session-info session)`;
capabilities can change while the session is open. Without that capability
an open session reports an unsupported-host error. If the request waits
behind a trace lookup, the SDK checks again before sending the form.
Withdrawing the capability does not recall a form already submitted. A closed or replaced
handle reports `:session-closed` instead. This outbound UI request is distinct from
registering an application callback for a request **from** the runtime.
It also does not install a desktop UI scheduler. Native UI-thread scheduling
depends on the host, platform, and application event loop; the headless
examples do not test a desktop UI or an identity-provider flow.

There is no fixed SDK timeout for a human answer. Each client admits at most
64 unanswered outbound forms across its sessions. `:elicitation-capacity`
means the excess form was not sent. An answer or session retirement frees
capacity; closing a caller's result channel does not dismiss the form or
free its slot. These slots are separate from incoming form callbacks.
The result channel settles
when the host answers, the session closes or fails, or the connection ends.
A reply the SDK received first keeps its result even if you read it later.
If the session fails before detach is acknowledged, unanswered forms receive
the same failure as pending turns and event subscriptions.
A reply received after session failure or an acknowledged detach or delete
cannot turn a pending form into an acceptance. This also applies when
the release acknowledgment arrives after the caller's wait timed out,
with or without an application filesystem. Close the owning session
to abandon pending forms and cancel their application
handlers; merely stopping your local wait does not dismiss a form. An
unanswered form can occupy a form worker while the session is open.
Use a local deadline or cancellation control in the application handler if
the form needs one, and return `{:action :cancel}` to settle it.

Use that one operation for confirmation, selection, or text entry instead of
expecting three convenience functions. For example, check both the action and
the submitted boolean. Form property names in `:content` are strings for all
three actions. Content accompanying `:decline` or `:cancel` is not consent:

```clojure
(require '[copilot.sdk :as copilot])

(defn confirmed? [session]
  (let [form {:message "Include the appendix?"
              :requested-schema {:type "object" :properties {"confirmed" {:type "boolean"}}
                                 :required ["confirmed"]}}
        answer (copilot/await!! (copilot/elicit! session form))]
    (and (= :accept (:action answer)) (true? (get-in answer [:content "confirmed"])))))
```

## Client options

| Key | Type | Default or omission |
|---|---|---|
| `:mode` | `:empty` or `:coding-agent` | Required. There is no default to start a subprocess. |
| `:base-directory` | Nonblank string | Copilot session and cache root, not a boundary for all process writes. Required for `:empty` unless you supply `:session-fs`. Use a directory private to the tenant or application; see [deployment limits](../getting-started.md#add-the-sdk-to-another-application). |
| `:session-fs` | Map | Omitted uses the runtime's own filesystem. Requires a [session filesystem provider](#session-filesystem) on each create and resume. |
| `:resolve-session-fs-provider` | Function of one session ID | Optional; requires `:session-fs`. Resolves storage for a filesystem request when no session provider is attached. Omit to reject those requests. |
| `:github` | Map | `:token` and `:use-logged-in-user?` set account defaults for this client's embedded runtime, not for other clients in the JVM. Automatic login is off by default in `:empty`; `:coding-agent` can use the logged-in user when no token is supplied. For OAuth application identity, see `:client-id` and `:client-secret` below. |
| `:client-info` | Map | Optional string `:application-name`, `:application-version`, `:integration-name`, and `:integration-version` identify the host at connection time. |
| `:models` | Map | Optional zero-argument `:on-list` supplies a vector of model descriptions, directly or on a core.async channel. Omit to use the runtime's list. |
| `:plugins` | Map | `:builtin-directories` is a vector of trusted absolute host paths. Omitted or `[]` registers none. This is distinct from session-level plugin discovery. |
| `:run-on-ui-thread` | Function of one action | Optional desktop integration. Have the application's UI thread invoke the supplied zero-argument action exactly once, and wait for it to finish before returning. Omit on headless hosts. |
| `:session-idle-timeout-seconds` | Nonnegative integer | Omit for the native runtime's timeout policy. |
| `:observability` | Map | Optional `:log-level`: `:none`, `:error`, `:warning`, `:info`, `:debug`, or `:all`. A zero-argument `:on-get-trace-context` can supply `:traceparent` and `:tracestate`. `:telemetry` configures the native host's OpenTelemetry exporter. |

To use your own GitHub.com OAuth app, set `[:github :client-id]` on the
client. Browser sign-in also needs `[:github :client-secret]`; device sign-in
and Entra-to-GitHub exchange do not. Both values must be nonblank strings.
Omit both for the built-in app. These settings apply at connection time, not
to a session or to a token your application already obtained.

`:coding-agent` is for a host that intends normal coding capabilities. In
`:empty` mode the SDK removes ambient GitHub/Copilot token settings **from the
runtime environment**; it does not scrub secrets from the application JVM.
It disables repository hooks, host Git operations, local
credential storage, skills, and cross-session memory by default. This is not
an OS sandbox. Do not trust repository contents, subprocesses, remote
servers, or model output merely because you selected `:empty`.

### Host telemetry and plugins

The **presence** of `[:observability :telemetry]`, even `{}`, enables
OpenTelemetry for the native host. There is no `:enabled?` key in this map.
Supply string `:source-name`, `:exporter-type`, `:file-path`, or
`:otlp-endpoint` as required. `:otlp-protocol` accepts `"http/json"` or
`"http/protobuf"`. Omitted fields leave the host's environment settings in
effect; runtime policy takes precedence.

`{:capture-content? false}` inside that map explicitly disables content capture;
`true` can put prompt and response content into spans. Use approved files or
collector endpoints only. Model or request metadata can be sensitive even
without content. Request trace context and GitHub service telemetry are
separate controls.

The SDK looks up trace context for create, resume, and message submission.
For a send, lookup starts when the session admits the request, with the
caller's dynamic bindings. Its 10-second budget includes time waiting behind
earlier requests. Model and trace providers share four workers per client.
Do not read a Java `ThreadLocal` or `InheritableThreadLocal` in a provider
to find the caller's active span. Read the headers on the submitting thread
and store the immutable map in a Clojure dynamic var:

```clojure
(require '[copilot.sdk :as copilot])

(def ^:dynamic *trace-headers* {})
(def tracing {:observability {:on-get-trace-context (fn [] *trace-headers*)}})

(defn send-traced! [session headers prompt]
  (binding [*trace-headers* headers]
    (copilot/send! session prompt)))
```

Use `tracing` as part of the client options. The provider sees the binding
for that request, not the Java thread-local state of a previous request.
If all four are busy, the SDK omits the optional trace headers; it does not
queue or retry the lookup. Interrupting a create or resume during trace
lookup cancels that lookup without sending the session request. A provider
that ignores interruption still occupies its worker until it returns.
Callers sharing a model lookup receive `:provider-timeout` without waiting
for an interrupted application stream to finish closing.
Closing discovery discards the model cache and
releases the SDK's references to both application providers.

Later sends, aborts, history reads, timeline entries, UI requests, model
changes, and experimental tool replacements on the same session cannot
overtake a send waiting for trace headers.
If that send's trace provider tries to queue one of these operations on the
same session, it receives `:trace-provider-reentry` instead of waiting for
its own headers. This also applies to `future` calls that carry the provider's
bindings. A history read on a different session can proceed.
This orders submission, not completion. Each session permits 64 live
reservations; excess requests report `:admission-capacity`. A reservation
is not a submitted RPC. It cannot submit while detach or deletion is in
progress. A refusal leaves the handle usable for a new call; it does not
replay an unsent request. A confirmed release cancels outstanding trace
lookups and unsent reservations without waiting for event delivery or a
separate delete reply. If connection loss retires the session, its
existing reservations report that loss. New calls on the closed handle
report `:session-closed`.

The turn deadline for `start-turn!` and `send-and-wait!!` starts after the
session registers the wait, before message preparation. With or without tracing, the SDK checks the
deadline under the client lock after wire conversion, when registering the
RPC as pending. Registration places the request in the local outgoing queue;
it does not mean the runtime received the prompt. If the deadline has already
passed, the SDK sends neither the prompt nor a cancellation.
The deadline does not interrupt preparation or lock acquisition;
`start-turn!` can return its result channel after the deadline.

Explicitly closing the `start-turn!` result channel abandons only that
caller's wait and frees its slot. On close, interruption of the owning
blocking call, or timeout, an unsent reservation or a queued frame not yet
claimed by the writer can be withdrawn without sending the prompt. Once the
writer claims it, the prompt may execute and the SDK only cancels its pending
reply; it does not abort runtime work. When an interrupt races submission,
either side can win. An interrupt or timeout alone does not tell you whether
the runtime received the prompt. Do not retry blindly. Use `abort!` to explicitly ask the
runtime to stop session work. A finished or abandoned wait also releases its deadline
timer without waiting for the original timeout. Interrupting `await!!` alone
does not close the channel.

Register only built-in plugin directories the application controls. They are
registered during client startup, not installed from a marketplace, and a
registration failure prevents opening the client.

## Session options

Pass a map on create or resume. Unknown options fail rather than silently
falling back to a CLI. Omit a key to use its default; `nil` is not a general
substitute for omission. Common configuration groups are listed below.

For a shared service that uses GitHub-backed models, use `:empty` without
a client token and leave automatic login off. On each create and resume,
pass the intended user's `[:github :token]` or `[:github :token-provider]`
in the session options. This selects the GitHub account, not the owner of
the saved conversation.

| Key or group | Type and use | Default or omission |
|---|---|---|
| `:session-id`, `:name` | Create-only strings. Pass the ID as a separate argument on resume. `:name` is for local sessions. | Local create generates an ID if omitted; cloud create can receive one from the service. |
| `:cloud` | Create-only map; optional `:repository` takes `:owner`, `:name`, and optional `:branch` strings. | Omit for a local session. A cloud request requires the relevant service access; it is not a different SDK transport. |
| `:model`, `:client-name`, `:working-directory`, `:config-directory` | Optional strings. `:enable-config-discovery?` is a boolean. | Omit to leave selection to the runtime. |
| `:extension-paths` | Vector of host-trusted standalone extension entry files. Relative paths resolve against this request's working directory. | Omission or `[]` on owning resume removes previous entries. Supplying a path does not enable extensions or grant permissions. |
| `:inference` | `:reasoning-effort` string, `:reasoning-summary` keyword, `:context-tier`, and named provider/model vectors. | The named catalog is experimental upstream. `:default-provider` accepts a name or explicit `nil`. See [Getting started](../getting-started.md) for a complete catalog. |
| `:events` | `:streaming?`, `:include-sub-agent-streaming-events?`, optional `(fn [event] ...)` at `:on-event`. | Streaming is not requested unless configured. Each client has 16 `:on-event` workers; [subscriptions](#events-and-history) do not use them. |
| `:execution` | `:max-tool-turns` is an integer from 0 to 4294967295. Each logical model turn counts, even if it requests no tools. Retries within a turn and auxiliary model calls do not count. | Omit for no cap on create or to retain the saved limit on resume. Zero prevents the first primary call. Local sessions only; not supported by Fusion. |
| `:tools` | Vectors `:available-tools`, `:excluded-tools`, `:definitions`; optional `:search`, `:large-output`, `:image-generation` and `:programmatic-tool-calling` maps. | `:empty` requires an explicit `:available-tools` on create **and** resume. `[]` means no tools; a bare `"*"` is not an allowlist. |
| `:permissions` | `:on-request` takes a request and invocation context. | Without a handler on this or another connection, the runtime denies requests that need approval. For [manual answers](#tool-and-permission-callbacks), return `{:kind :no-result}`. |
| `:github` | Session `:token` or `:token-provider`; `:capi` options include `:enabled?` and `:auto-tier`. | No provider callback unless registered. Do not specify both session token forms. |
| `:interaction` | `:commands` vector and callbacks for user input, elicitation, shell authentication, plan exit, or automatic mode changes. Boolean `:auto-mode-recovery?` requests recovery of an active request. | No implicit user decision. Recovery is not requested by default. Re-register callbacks after detach. |
| `:hooks` | `:handlers` map, `:directories` vector, `:enable-repository-hooks?` and `:enable-host-hooks?` booleans. | Repository hooks default off in `:empty`. Host-discovered user/plugin hooks default on; disabling them does not disable application callbacks or managed-policy hooks. |
| `:mcp` | `:servers` map keyed by server name strings, `:disabled-servers` vector, `:on-auth-request` callback. | Stdio MCP servers execute a command; HTTP/SSE servers contact an endpoint. Only configure trusted servers. No MCP server is needed to load the SDK. |
| `:agents` | `:definitions` vector with `:name` and `:prompt`, `:selected`, and discovery directories. | Do not infer tool permissions from a custom agent's name. |
| `:system-message` | Map with `:mode` `:append`, `:replace`, or `:customize`; `:replace` requires `:content`. | `:empty` removes the environment-context prompt section by default. |
| `:filesystem` | `:additional-directories` is a vector of paths. `:trust-working-directory` accepts `:session` on create or resume, or `:user` on create only. | Omit to leave trust unchanged. Only declare trust the application obtained for an explicit, absolute `:working-directory` that exists locally. Not for cloud sessions or an application-owned session filesystem. |
| `:extensions` | `:require-repository-trust?` is a boolean. Set it to `true` to require trust before loading project extensions and repository-enabled plugin extensions. | Omission uses launch approval on create or after a runtime restart. Resuming a loaded session keeps its setting. |
| `:instructions` | `:include-additional-directories?` loads always-on instructions from the folders in `[:filesystem :additional-directories]`, not their parents. | Defaults to `false`. Cannot be enabled with an application-owned session filesystem. |
| `:git`, `:skills`, `:plugins` | Group Git access, skill discovery and plugin directories. | Grant discovery access deliberately. No separate runtime process isolates what you grant. |
| `:policy` | `:allowed-models` vector; `:managed-settings` map; managed-model policy options. | `[:managed-settings :permissions :disable-bypass-permissions-mode]` accepts `true` to prevent bypass, `false` or omission for no added restriction, or a legacy policy string. Unknown strings restrict bypass. Other policy layers still apply. |
| `:state` | `:infinite-sessions` with `:enabled?` and optional compaction thresholds; memory, storage, and session filesystem options. `[:memory :store-memory]` is an [experimental local-session callback](#application-owned-memory-writes-experimental). | Closing a session does not delete its persisted history. Omit the writer for built-in memory behavior. |
| `:suppress-resume-event?`, `:allow-transcript-recovery?`, `:continue-pending-work?` | Resume-only booleans. | Omit to leave the runtime behavior unchanged. |

Working-directory trust makes repository configuration eligible to load. It
does not approve tool calls or grant access to secrets. `:user` persists the
grant after initialization. `:session` lasts only in the current runtime.
After a restart, supply session trust and the extension trust requirement
again. The create-only `[:instructions :refresh-custom-instructions?]`
invalidates the discovery cache, not instructions already loaded by other sessions.

Set these tool options on create or resume, not with `set-tools!`. They do
not replace the tool allowlist or permission checks. Supply them again after
a runtime restart.

| Key under `:tools` | Type and use | Default or omission |
|---|---|---|
| `:image-generation` | Map of optional booleans. `:enabled?` allows generation with an authorized Copilot image model, not a BYOK model. `:watermark?` requests a visible label. `:save-to-disk?` saves results under the session's `images` directory. | Disabled on create and cold resume; a loaded session keeps its setting. The user's watermark preference applies by default. Saving defaults to `true` when local session storage exists. Neither switch enables generation. |
| `:programmatic-tool-calling` | Map with optional boolean `:enabled?`. The `run_program` tool lets the model call other tools from a short program. | Normally off. A runtime setting can enable it when omitted; pass `false` to keep it off. |

For `:system-message` customization, look up section identifiers and descriptions
in `copilot.sdk.specs/system-message-sections`. For example:

```clojure
(require '[copilot.sdk.specs :as specs])

(get-in specs/system-message-sections [:tone :description])
;; => "Response style, length, and format."
```

For a cloud create with no explicit ID, the SDK holds events received after
it submits the request. When the runtime assigns an ID, the `:on-event`
callback receives the retained events for that ID in order, before live
events. A subscription attached after open does not receive this batch.
Neither automatic nor manual responders can answer a request known to be
completed, hook-resolved, or aborted. A pending automatic decision waits
for any required session filesystem provider to initialize. Before starting
the handler, the SDK processes completions already queued when storage became
ready. A failed factory does not run the handler. Up to 16 decisions can wait
for storage on a session; exceeding that limit fails the session rather than
starting work without storage.
Direct host requests, such as user input or a pre-tool hook, are refused if
the required provider is not ready at receipt. They do not queue a user
decision or invoke a hook. Initial credential requests are separate: they
can precede the server-assigned ID.
Before a manual `respond!!` claims a request or a queued handler starts,
the SDK processes received events that affect decisions, including storage
readiness. Informational messages and replayed requests or aborts do not
delay decisions. A replayed completion or hook resolution still counts.
The same rule applies when sending the first callback reply or retrying a
rejected one. A live completion or abort suppresses an unsent result.
The SDK does not wait for unrelated handlers. A manual permission answer
also waits for its own handler to abstain. These checks share a ten-second
deadline. On timeout, the manual reply fails without sending; an automatic
admission timeout fails a still-active session. A timeout after
a confirmed release does not discard observations already accepted. A restored
request can be answered by ID even when the runtime did not re-emit it, until
a live session-wide abort. New requests emitted after the abort can still be
answered. A checkpoint
that records completion or hook resolution rules out a new manual reply; it
also removes a handler that is still waiting to start. It does not cancel a
running handler or its original reply. A later abstention or rejection of that
reply does not reopen the settled request.

Across pending creates, each client holds at most 8,192 events and 16 MiB
of encoded frame data. To make room, it drops whole batches for the oldest
unregistered IDs and logs a warning. An oversized frame discards the held
batch for its own ID, so an earlier request cannot outlive a lost completion.
Later frames for an evicted ID can still be held and delivered. After an
eviction warning, the open-time observer may see only the tail of the stream.
An observed deletion ends the old conversation's eligibility; a refused
delete does not discard events for a conversation that still exists.
If the connection cannot queue a retained batch, open reports the failure.

Do not delete a saved ID without an open handle while this client is waiting
for a cloud create to return its ID. The delete request names only an ID;
until the allocation is identified, the SDK cannot prove the two operations
refer to different sessions. It refuses the delete without sending it. Wait
for the create result, then confirm which saved session you intend to delete.
If a create identifies the target while a permitted delete is still checking
the inventory, the create keeps the ID. The unsent delete cannot act on that
new handle.
If a create was written but its allocation remains unknown, this client
refuses later server-assigned creates and ID-only deletes without a handle
(`session_allocation_unresolved`). Early events cannot safely be assigned to
other outstanding creates, so the SDK discards their unidentified batches.
Use a fresh client and reconcile the saved sessions before deleting one.
An independent client that can delete or reuse IDs in the same store must
also coordinate with your application: the runtime delete has no generation
precondition.

If the returned ID already belongs to an open handle, the second open fails
without deleting the first. If local setup fails after the runtime
acknowledges a newly allocated cloud ID, the SDK
attempts to delete that allocation only if the ID cannot expand to another
session and the allocation belongs to the client's default runtime store.
Once the runtime confirms that release, early events for a replacement
belong to its new handle. They need not wait for the failed opener to return.
For an abbreviated UUID, an unconfirmed storage root, or an
application-owned filesystem, it sends no delete, attaches
`:session-cleanup-unconfirmed` to the setup error, and prevents that client
from reusing the ID. For an unambiguous ID in another store or an
application-owned filesystem, it still detaches the live session it acquired.
Detach does not remove the saved data. Graceful close waits for admitted
creates, even those that have not received a session ID yet, and reports
unconfirmed cleanup.
It never guesses an ID when the allocation is unconfirmed.
Closing an open session normally still detaches rather than deletes.

If a timeout withdraws a create, resume, detach, or delete before the
writer commits to sending it, the SDK does not send it later. A delete
is not committed merely because the writer took it from the queue: the
writer must first confirm it still owns the target.
Interrupting the caller after a create was sent does not cancel the remote
allocation. The SDK stops admitting callbacks for that open and waits up to
the request deadline for a reply so it can clean up a known allocation. If
the request times out or the connection fails before the server returns an
ID, the outcome is unknown: the SDK does not guess an ID and cannot
guarantee deletion.

Create and resume reserve a known ID before they call the application's
trace provider. A nested open of that ID gets `:session-already-open`; a
different ID remains available.

If an explicit create or resume returns a different ID, the SDK reports
`:session-id-mismatch` with `:session-id` and `:returned-session-id`. It
detaches the returned ID only if it can reserve it without displacing
another owner. The mismatch does not delete saved history. A failed
cleanup remains attached to the original error. If the runtime did not
even return a valid ID, the SDK does not guess which session to detach.

If create or resume **succeeded** before setup failed, only a successful
cleanup frees the ID. If the runtime refuses that cleanup or does not
acknowledge it, this client cannot reuse the ID: a callback could still
belong to the old session. Other IDs remain usable on a connected client.
If the runtime refused the **initial create or resume**, there was no
acquisition to undo. Later frames cannot call that generation's filesystem
or other callbacks, and the caller can retry the ID after rollback. These are protocol
guarantees, not a live cloud service or entitlement test.

**Configuration limits.** The named BYOK catalog supports provider/model
definitions and fixed credentials, not rotating bearer tokens or request
rewrite controls. Session `[:github :token-provider]` is a different contract.
Experimental startup permission modes, sandbox settings and overrides,
diagnostics configuration, extension-source overrides, host-policy prechecks
and tool progress callbacks are not available. The same applies to decision
models, service tiers, Fusion feedback, tool target bindings, image retention
limits and parking Autopilot for a permission decision. Receiving an event
does not imply support for configuring its source.

### MCP servers and custom agents

```clojure
(defn research-options [server-command catalog-url]
  {:mcp {:servers {"notes" {:type :stdio :command server-command
                            :args ["--stdio"] :tools ["lookup"] :timeout 5000}}}
   :agents {:selected "catalog-reader"
            :definitions [{:name "catalog-reader" :prompt "Look up the requested catalog entry."
                           :mcp-servers {"catalog" {:type :http :url catalog-url
                                                    :tools ["find_entry"] :timeout 5000}}}]}})
```

Supply an installed, trusted server executable and a trusted MCP endpoint.
Merge these options into your session configuration. The `"notes"` server is
configured for the session; `"catalog"` is configured only for this agent.
These are configuration examples, not servers bundled with the SDK.

| Scope | Keys and defaults |
|---|---|
| Local MCP server | `:command` is required. Omitted `:type`, `:stdio`, and `:local` select a subprocess. Optional `:args` is a vector of strings, `:env` a string-to-string map, and `:working-directory` a string. |
| Remote MCP server | `:type` (`:http` or `:sse`) and `:url` are required. Optional `:headers` is a string-to-string map. Do not store credentials in source. |
| Either server | `:timeout` is in milliseconds. Optional `:defer-tools :auto` allows deferral behind tool search; `:never` keeps the server's tools in the initial list. Omit it for the runtime default. Server `:tools` omitted or `["*"]` includes all its tools; `[]` includes none. This is not the session's tool allowlist or a permission grant. |
| Custom agent | `:name` and `:prompt` are required. Agent `:tools` omitted or `nil` does not restrict tools further; `[]` selects none. `:model-policy :required` requires the configured `:model`; omitted policy permits fallback. A local subagent can set its own `:max-tool-turns`; otherwise it inherits the parent's limit, subject to tighter built-in limits. Per-agent `:hooks` maps event-name strings to vectors of declarative actions, not Clojure functions. |

### Tool and permission callbacks

Put tool definitions in `[:tools :definitions]`. Use `:name`, `:description`,
a JSON Schema in `:parameters`, and a `(fn [arguments invocation] ...)`
handler. The invocation includes the session and tool-call IDs and a
`:cancelled?` function. A handler can return text. An automatic permission
callback also receives the pending `:request-id` in its invocation context.
Check the operation and its arguments before considering any approval.

```clojure
(require '[copilot.sdk :as copilot])

(defn lookup-options [entries]
  {:tools
   {:available-tools ["custom:lookup"]
    :definitions [{:name "lookup" :description "Read one entry from the supplied map."
                   :parameters {:type "object" :properties {:key {:type "string"}}
                                :required ["key"] :additionalProperties false}
                   :handler (fn [{:keys [key]} _] (get entries key "not found"))}]}
   :permissions
   {:on-request
    (fn [{:keys [kind tool-name args]} invocation]
      (cond
        (not (and (= kind "custom-tool") (= tool-name "lookup") (contains? entries (:key args))))
        {:kind :reject}

        (:can-accept-assisted-approval? invocation) (copilot/accept-assisted-approval)
        (:host-auto-approval-allowed? invocation)
        {:kind :attributed :result {:kind :approve-once}
         :decision-context {:source :host-policy :surface :sdk :outcome :auto-approved}}

        :else {:kind :user-not-available}))}})
```

Pass this map, together with explicit model configuration, to `with-session`.
Tool execution and permission decisions run in the application. In a shared
service, each tool handler must check that the authenticated caller may perform
the requested operation. A model credential does not replace that check. Do
not attribute an automated decision to a person.

The runtime distinguishes its own recommendation (Assisted Permissions)
from your application's policy. The invocation gives you three booleans:

| Key | Meaning |
|---|---|
| `:can-accept-assisted-approval?` | You can return `(copilot/accept-assisted-approval)` to approve once and credit Assisted Permissions. |
| `:host-auto-approval-allowed?` | The application can approve under its own policy. Use `:host-policy` attribution as above. An unattributed approval can be recorded as a user decision. |
| `:requires-human-approval?` | Neither automated path is permitted. Ask a person or decline. |

The SDK reads `:approval-policy` from `:copilot/permission.requested`.
If it is absent, Assisted approval is unavailable. The application can
approve automatically only if neither the raw request nor `:prompt-request`
requires managed approval or a sandbox bypass. Explicit `nil` permits neither
path. A path prompt can include `:full-command-text` and `:intention`.
For calls inside `run_program`, `:program-tool-call-id` identifies the parent
program. Do not resume the child call separately.

**Experimental: replace tools on an open session.** Pass the same definitions
vector you would pass on create or resume. An empty vector removes this
client's tools. Neither call changes the allowlist, grants permission, or
removes built-in, MCP, plugin, or other clients' tools.

```clojure
(require '[copilot.sdk :as copilot])

(let [definitions (get-in (lookup-options {"A" "ready"}) [:tools :definitions])]
  (copilot/await!! (copilot/set-tools! session definitions)))
;; => nil
(copilot/await!! (copilot/set-tools! session []))
;; => nil
```

Replacements run one at a time in submission order. A rejection leaves the
previous handlers active. Tool calls received before acceptance finish with
their original handlers. The model sees the new tools on its next request;
an earlier request can still call a removed tool and get a tool error. Replace
while idle to avoid that error.

Each session accepts up to 64 outstanding replacements. Further calls fail
with `:tool-update-capacity`. There is no SDK deadline: without a reply, later
replacements wait, but other operations can proceed. A later send's trace
provider can wait for an earlier replacement without preventing it from being
sent. Abandoning a result does not undo the change. Closing the session ends
outstanding replacements.

On a tool definition, `:only-overrides-built-in-tool? true` replaces the
same-named built-in only if it exists for the session and executing model,
before tool filters apply. Otherwise the runtime ignores the definition.
By contrast, `:overrides-built-in-tool? true` also adds an ordinary tool
when no built-in matches. The conditional flag wins when both are true.
Neither grants permission. Omit both or use `false` for an ordinary tool.

Each session runs up to two tool, permission, command, or MCP OAuth
callbacks at a time. A busy session queues up to 16 more in arrival order.
The client shares eight workers and up to 128 waiting requests across
sessions. Within each worker pool, a free worker takes the oldest request
whose session has a slot. Work that can start immediately does not need
space in the waiting queue.
If the SDK cannot admit more work, it returns a failure or unavailable
decision for requests that are still pending. A busy reply does not run
an application handler or grant permission. Keep callbacks short and
honor cancellation. Completion or cancellation frees a busy-reply slot
immediately if the reply has not been submitted. A submitted reply occupies
its slot until its acknowledgment, closure or timeout.

If a session exhausts its callback request history or its outstanding
busy replies, the handle stops admitting new requests. Pending turns,
forms, and event subscriptions report the same failure, even if the
application detects it in `respond!!` and no later event arrives. A later
runtime reply cannot complete an unanswered turn or form. If the connection
ends after this failure, a request still being prepared keeps that failure.
A manual answer being prepared keeps the same failure even if the handle
is then detached; the SDK does not send it.
Close the failed handle to detach it. The runtime can still use the session
filesystem and its end hook for cleanup, but ordinary callbacks stop.
Other sessions on the client can continue.

Two concurrent tools can each wait for `elicit!` on their own session.
Form handlers run on separate workers, with at most two active per session
and four per client. Forms that must wait use the same bounded waiting
queue; the SDK replies `:cancel` if there is no room to wait.
A form handler cannot call `elicit!` on **any session of the same client**
from the handler or a continuation carrying its Clojure bindings
(`:recursive-elicitation`). Do not wait for such a form on an unbound
executor either. Return the answer and ask a follow-up from the caller.
A separate client has its own form workers.

If an automatic permission handler throws or returns an invalid decision,
the SDK replies `{:kind :user-not-available}`, without attributing it to a user.
If the runtime definitively rejects a different automatic decision as invalid
parameters, the SDK sends **one** `:user-not-available` reply for that request.
It does not run the handler again. If the runtime rejects that terminal reply
as invalid parameters, the still-live request is available for manual
response. A timeout, disconnect, or negative acknowledgment does not trigger
a retry. This also applies when a full callback queue caused the SDK to send
a busy tool error or `:user-not-available` without running a handler. Only a
definitive invalid-parameters rejection permits manual repair of that
still-live request. Hook-resolved requests and replay checkpoints do not invoke the
handler; cancellation suppresses stale replies. No absent handler grants
permission.

Shell permission requests and their command prompts can include `:read-only`.
When true, only the work that still needs approval is read-only. The full
command can still have side effects from work already approved. This is not
a permission grant; the handler still decides. Absence and explicit `false`
remain distinct. For these requests the runtime limits a scoped approval to
one execution.

To return an MCP tool result from a Clojure handler, use the pure function
`copilot/mcp-tool-result`. Supply a `:content` vector with string block types
`"text"`, `"image"`, or `"resource"` and an optional `:is-error?` flag. Text
is joined with newlines. Image data and resource blobs use canonical Base64;
a resource blob without a MIME type defaults to `application/octet-stream`.
The result includes `:result-type`, `:text-result-for-llm`, and binary results
only when present. Conversion does not start an MCP server.

A structured tool result may include `:skip-large-output-processing? true`
to bypass the runtime's spill-to-file processing for that result. `false`
or omission uses the session's normal large-output policy. This flag does
not approve the underlying tool call.

If the application resolves a pending request itself, use
`(copilot/respond!! session kind answer)`. It **blocks** until it receives
an affirmative runtime acknowledgment or fails; do not pass it to `await!!`.
After submission, interrupting the caller does not abandon the bounded wait
or resend the answer. The caller receives the result or error and keeps its
interrupt status. For `:tool`, supply the original
`:request-id` and exactly one of `:result` or a nonempty `:error` string.
For `:permission`, supply `:request-id` and a decision in `:result`. Do not
retry an already settled request or answer a request belonging to another
session. When the prompt advertises a confirmation option, an automatic
or manual decision can include its matching string `:selected-option-id`
on `:approve-once`, `:approve-for-session`, `:approved`, `:user-not-available`,
or `:denied-interactively-by-user`. Omit it when no option was selected.
The option ID does not attribute a decision to a person.
For extension launch approval, match the incoming `"extension-launch"` kind
and its `:extension-name`; new launch requests need not include `:capabilities`.
Use `{:kind :extension-launch :extension-name name}` for a reusable session
or location approval. Do not send the old `:extension-permission-access`
kind. A launch approval does not grant access to sensitive environment variables.

If `respond!!` throws a JSON-RPC invalid-parameters error (`-32602`),
you can correct the answer on the same live handle unless the request has
since completed or been aborted. Do not retry an ambiguous delivery. A
`{:kind :no-result}` abstention is not a manual resolution.

On **both create and resume**, omitting `:on-request` means this client
does not handle new requests. If no other client handles them, the runtime
denies requests that need approval as `user-not-available` without emitting
`:copilot/permission.requested`. To answer later, register
`:permissions {:on-request (constantly {:kind :no-result})}` on each open.
Pass the event's `[:data :request-id]` to `respond!!` from an application
thread. You can do this as soon as you receive the event. If the handler
is still queued or running, `respond!!` waits for it to abstain. An automatic
answer, completion or abort prevents a second answer. Do not call `respond!!`
from the handler itself. You can hand the answer to a separate `future`,
but return `{:kind :no-result}` without waiting for that future. A local
wait timeout does not deny permission or abort the turn.
See [manual-tool-resume](../../examples/manual_tool_resume.clj).

After a successful detach or delete acknowledgment, a late runtime reply
cannot turn an unanswered turn request into success. Without an
`:on-event` observer, a turn keeps its runtime result or error if the SDK
received the reply and its matching completion event before the acknowledgment,
even if the event is still queued for publication. A missing reply or
completion fails the wait. With an observer, explicit release ends an
unfinished wait; the observer can still drain accepted events.
Do not depend on one error type for detach: the local
handle may close first, or the runtime may report a session error or an
aborted turn first. None of these outcomes approves the pending request.
An ordinary resume interrupts unfinished work; a permission request still
visible in history need not be actionable. To continue pending work, resume
with `:continue-pending-work? true`
and answer the **saved** permission request ID. Do not wait for another
notification for that ID. `respond!!` does not enumerate pending requests.

`copilot/approve-all` is an **explicit opt-in** permission handler for trusted,
unmanaged use. It returns `{:kind :no-result}` rather than granting a request that
requires managed approval, and refuses use with managed settings enabled.
It is not the default. Prefer a handler that verifies both the operation and
its arguments, as above.

### Credentials and interactive callbacks

The offline examples do not certify rotating live credentials, all hook
types, interactive UI, or third-party MCP servers. Verify the host capabilities
and callbacks your application depends on before migrating.

A session `[:github :token-provider]` receives a map with `:host`,
`:reason` (`:initial` or `:refresh`), and `:session-id` when known.
An initial request for a cloud session can precede its server-assigned ID.
It may be called **before** open/resume returns. Return `{:kind :cancelled}`
or `{:kind :token :access-token token :expires-in seconds}` with more than
3,600 seconds remaining; `:token-type` is optional. A core.async channel of
the same result is also accepted. The runtime owns refresh timing. Supply
the provider again on resume; the SDK registers it. Do not put credentials
in logs, prompts, tool output, or a saved example.

Command handlers receive invocation context. An elicitation handler receives
the pending `:request-id` and optional `:_meta`; metadata member names stay
as supplied by the host. Elicitation returns `:action`
(`:accept`, `:decline`, or `:cancel`), optional `:content`, and optional
`:_meta` for negotiated extensions. Do not put image bytes in primitive
form content. `elicit!` accepts a message and form schema, not caller-supplied
request metadata. If the runtime explicitly rejects an answer as invalid
parameters, the SDK sends one cancellation without repeating the form data.

User input returns `:answer` and `:was-freeform?`. A legacy `ask_user` request can
advertise `:image-attachment-constraints`: allowed MIME types, maximum
image count, and maximum decoded bytes per image. Only then may the handler
also return an `:attachments` vector of image maps with `:type :image`,
`:mime-type` and Base64 `:data`. A text-only answer needs no change.
For an image-only answer, use `:answer ""` and `:was-freeform? true`.

Shell authentication handles `:secret`, `:text`, or `:confirm` input;
cancel with `{:action :cancel}`.
Declare `[:interaction :on-shell-authentication-request]` only if the host can
securely collect the user's response. The invocation's read-only `:cancel-ch`
closes when the response is no longer needed. A parked `core.async/take!`
listener does not run on the RPC reader. Keep the listener nonblocking or
schedule longer cleanup on an application-owned worker. A matching cancellation
received before the reply is admitted wins even if the handler has already
returned an answer. A normal handler return is not a cancellation. It
cannot be invalidated merely because its worker has not finished returning.
When a pending prompt is cancelled, the runtime receives the cancellation
answer without waiting for the application's terminal or stream to close.
The application worker still occupies its slot until the handler exits.
Cancellation cannot recall a submitted reply. Never log secret input.

A client can wait for four human responses across all its sessions: user
input, shell authentication, plan exit, and auto-mode changes share those
four slots. Each request has five minutes from receipt. If all slots are busy
or a request times out, the SDK cancels shell authentication, rejects plan
exit, declines an auto-mode switch, or reports user input unavailable. It does
not queue another question. A completed user-input, plan-exit, or auto-mode
handler frees its slot before its answer is sent, so the runtime can ask a
follow-up immediately. Filesystem, hook, token-provider, and native UI
callbacks use separate workers with a 60-second deadline. A transform
that changes several system-message sections shares one deadline across
all sections. If it expires, the SDK reports a timeout instead of sending
part of the transformed message.

Return `{:approved? false}` to reject a plan exit request. An auto-mode switch
handler receives `[request invocation]` and can return `:no`, `:yes`, or
`:yes-always`. Set `[:interaction :auto-mode-recovery?]` to `true` only with
`:on-auto-mode-switch-request`. Create or resume fails with
`:unsupported-auto-mode-recovery` if the runtime does not acknowledge the
capability. A recovery offer has a nested `:auto-mode-recovery` map with
`:request-id`, `:original-model`, and `:allow-always?`. If `:allow-always?`
is false, `:yes-always` is treated as `:no`. Without recovery, a switch
request can apply to future messages rather than the current one.

An MCP OAuth handler at `[:mcp :on-auth-request]` takes a request and
invocation context. The request can include `:configured-scope`, a
space-separated string of scopes to use if the server did not specify them.
A `:reason` of `"refresh"` can arrive **before** a tool permission request.
Do not wait for permission before answering. Supply an access token or
cancel; hand refresh back to the runtime only when the
request advertises `:runtime-refresh-supported`. If supplied, `:expires-in`
must be a positive integer in seconds. An invalid lifetime cancels the
request without sending the token. If the runtime explicitly rejects a token
reply as invalid parameters, the SDK sends one cancellation, not the token
again. MCP OAuth does not authenticate the Clojure-to-Rust connection.
In `:empty` mode, `[:mcp :oauth-token-storage]` defaults to `:in-memory`.
Otherwise, omission lets a loaded session keep its current storage.
Specify `:in-memory` or `:persistent` when the choice matters.

### Session hooks

```clojure
(def hook-options
  {:hooks {:enable-host-hooks? false
           :handlers
           {:on-user-prompt-transformed
            (fn [{:keys [transformed-prompt]} _invocation]
              (when (string? transformed-prompt)
                {:modified-transformed-prompt (str transformed-prompt "\nUse plain language.")}))}}})
```

Set `:enable-host-hooks? false` on create or resume to stop discovered user
and plugin hooks, including their startup prompts and hooks in discovered
custom agents. Managed-policy hooks, required plugins, explicit hook and
agent directories, repository hooks, and `:handlers` stay active.
Omission keeps the runtime default of true; `nil` is invalid.
This option does not add a live options-update API.

Register `(fn [input invocation] ...)` on each create or resume. The
invocation contains the registered `:session-id`; the input's `:session-id`
identifies the emitting runtime session and can differ for child agents.
Common input fields include `:working-directory` and `:timestamp` (numeric
epoch milliseconds become `java.time.Instant`). The runtime can also send
`:agent-id`, `:agent-type`, `:parent-agent-id`, `:traceparent`, and
`:tracestate`. The table describes expected input, **not** a guarantee that
the SDK validates or fills missing fields. Check values your handler needs.

| Handler under `[:hooks :handlers]` | Hook-specific input | Optional result fields |
|---|---|---|
| `:on-pre-tool-use` | `:tool-name`, `:tool-args`, optional `:tool-call-id` | `:permission-decision` (`:allow`, `:deny`, `:ask`), `:permission-decision-reason`, `:modified-args` (JSON; ignored with `:ask`), `:additional-context`, `:suppress-output?` |
| `:on-pre-mcp-tool-call` | `:server-name`, `:tool-name`, `:arguments`, optional `:tool-call-id` and `:_meta` | `:meta-to-use`: omit to retain metadata, a map to replace it, or `nil` to clear hook-controlled metadata, not runtime-owned keys. |
| `:on-post-tool-use` | Successful `:tool-result`, `:tool-name`, `:tool-args`, optional `:tool-call-id` | `:modified-result` (structured tool result with `:text-result-for-llm` and `:result-type`), `:additional-context`, `:suppress-output?` |
| `:on-post-tool-use-failure` | `:tool-name`, `:tool-args`, `:error` string, optional `:tool-call-id`; no full tool result | `:additional-context` for the model. This hook handles `:failure`, not rejection, denial, or timeout. |
| `:on-user-prompt-submitted` | `:prompt` | `:modified-prompt`, `:additional-context`, `:suppress-output?`, or `:decision :block` with optional `:reason` |
| `:on-user-prompt-transformed` | `:prompt`, `:transformed-prompt` | `:modified-transformed-prompt` before persistence and model submission |
| `:on-session-start` | `:source` (`:startup`, `:resume`, `:new`), optional `:initial-prompt` | `:additional-context`, `:modified-config` (JSON object) |
| `:on-session-end` | `:reason` (`:complete`, `:error`, `:abort`, `:timeout`, `:user-exit`), optional `:final-message`, `:error` | `:suppress-output?`, `:cleanup-actions` (vector of strings), `:session-summary` |
| `:on-error-occurred` | `:error`, `:error-context` (`:model-call`, `:tool-execution`, `:system`, `:user-input`), `:recoverable?` | `:error-handling` (`:retry`, `:skip`, `:abort`), `:retry-count` (number), `:user-notification`, `:suppress-output?` |
| `:on-agent-stop` | Optional `:stop-reason`, `:transcript-path`, `:stop-hook-active?` | `:decision :block` with a `:reason` to continue instead of stopping. Check `:stop-hook-active?` to avoid repeatedly blocking. |
| `:on-subagent-start` | `:agent-name`, `:transcript-path`, optional `:agent-display-name`, `:agent-description` | `:additional-context` for the child's first prompt |
| `:on-subagent-stop` | Subagent-start fields plus `:agent-type`, `:stop-reason` (`"end_turn"`), `:response`, optional `:agent-id` | `:modified-response` to replace the response reported to the parent, optional `:decision :allow`; `:decision :block` with a nonempty `:reason` continues the child instead. |

Return a map or `nil`, directly or via a core.async channel. Text fields are
strings and `:suppress-output?` is boolean. Omitting a handler, returning
`nil`, or throwing an ordinary exception produces **no hook output**; do not
rely on throwing to deny an operation. An invalid non-nil result (for example
an unknown key), an interrupted callback, a JVM `Error`, or a worker timeout reports a
reverse request error instead. All values inside a post-tool hook's
`:modified-result` must encode as JSON. Only SDK field names are converted.
Additional JSON fields and their nested names keep their spelling, including
case, punctuation and keyword namespaces. An application spec registered
under an extra field's name does not impose a schema on the tool's JSON.
If an extra wire name matches a
Clojure SDK keyword (for example, `"result-type"` alongside `"resultType"`),
the extra uses a string key. An invalid value fails that hook, not unrelated
requests on the client. Register only the hooks your application
handles. A subscription observes events and cannot change a hook decision.

### Application-owned memory writes (experimental)

```clojure
(require '[copilot.sdk :as copilot])

(defn remember-fixture!! [client session-options records]
  (let [memory {:enabled? true :store-memory (fn [item _] (swap! records conj item))}]
    (copilot/with-session [s client (assoc-in session-options [:state :memory] memory)]
      (copilot/send-and-wait!! s "Remember that the fixture uses EDN. Source: fixture.edn:1."))))
```

`records` is an application-owned atom containing a set for this example.
Bind it to the authorized caller before opening the session. Keep the session's
model and permission settings. In `:empty` mode, include `"builtin:store_memory"`
in `[:tools :available-tools]`. The runtime validates the memory, filters secrets
and requests approval; registering a writer does not grant permission.

The writer receives `[memory {:keys [cancel-ch]}]`. The memory has five string
fields: `:session-id`, `:subject`, `:fact`, `:citations`, and `:reason`.
The session ID identifies the conversation, not the user. Return only after
the write finishes, or return a channel, future or promise that completes
after the write. A synchronous exception or a failed future fails the tool
call. A channel producer must deliver its exception as a value: the first
value or an empty close completes the call, and an empty close means success.
Other return values are ignored. The SDK does not log the memory or exception,
retry the write, or fall back to another store.

Memory writes and detached session filesystem requests share two slots per
client. If both are occupied, a new write fails without waiting or calling
the writer. A writer that blocks an SDK worker despite cancellation keeps its
slot until it returns. This leaves workers for hooks and attached filesystem I/O.

The read-only `cancel-ch` closes if the runtime cancels, the 60-second
deadline expires, or the owner disconnects. A confirmed detach or deletion
closes the old writer's signal before session cleanup. Stop pending I/O,
including work started on your own executor. Cancellation cannot undo a write
already committed; design for repeated tool calls. This option requires
`:enabled? true` and a local session. Supply the
writer again on resume; omission restores normal runtime behavior. While set,
only the main agent can store memories. The runtime does not recall memories
or offer `vote_memory`; the application owns recall, retention and access.
See the [write ownership decision](../adr/2026-11-29-application-owned-memory.md).

### Session filesystem

Run the [session filesystem example](../../examples/session_filesystem.clj):

```bash
./run-all-examples.sh session-filesystem
# PASS: session-filesystem
```

The example gives a named session an in-memory store, writes a timeline
entry, then closes the session and client. A fresh client reads that entry
from history. No model call is needed. Its text-only provider is an example,
not a production filesystem.

On the client, `:session-fs` requires string `:initial-cwd`,
`:session-state-path`, and `:conventions` (`"posix"` or `"windows"`).
These are provider paths, not a grant of host filesystem access. With
`:empty` and no `:base-directory`, the SDK creates a private temporary
runtime home. On **each** create or resume, supply a provider map or a
factory under `[:state :create-session-fs-provider]`. A factory receives
the session handle during setup, before it can send messages. Do not
start a lifecycle operation on that client from the factory or a continuation
carrying its bindings while the factory is active (`:session-fs-factory-reentry`).
After the factory returns, a retained continuation no longer owns its work.
Capture the intended store or tenant explicitly when you construct the
factory. SDK callback workers do not inherit the opener's Java
`InheritableThreadLocal` values, and the same worker can serve other sessions.
The application owns storage, tenant isolation and access checks.

To serve filesystem requests without an attached session, also supply
`:resolve-session-fs-provider` on the **client**. For example, keep a map of
the exact session IDs that this client may access:

```clojure
(defn storage-options [session-fs authorized-providers]
  {:session-fs session-fs
   :resolve-session-fs-provider
   (fn [session-id]
     (or (get @authorized-providers session-id)
         (throw (ex-info "Session storage is unavailable" {}))))})
```

The resolver receives the session ID, not a path or proof of authorization.
Check access on every call and return a provider map directly, backed by the
same store for that ID. The SDK does not cache the map. A thrown exception,
`nil`, or a provider missing a declared capability fails the request before
any file operation. The SDK does not send the lookup exception text or try local
storage. The resolver has the same lifecycle restrictions as the session factory.

An attached provider takes priority, including while its factory runs and
during detach. A request already routed to that provider never switches to
the resolver. New requests can use the resolver after detach is acknowledged.
During graceful client close the resolver remains available for the
runtime's final writes, until the shutdown acknowledgment or connection close.
Force-close also revokes it. Detached requests share two slots per client with
experimental [memory writes](#application-owned-memory-writes-experimental);
excess requests fail without calling the resolver.
Lookup and I/O share one 60-second deadline. Code that ignores interruption
keeps its slot until it returns, even after timeout. Use bounded, interruptible I/O.

Provider functions take **positional arguments**. Path and content arguments
below are strings unless marked as bytes. Mode is an integer or `nil`;
omitted `recursive?` and `force?` flags arrive as `false`. For a missing file,
throw `NoSuchFileException` or `ex-info` with `{:code "ENOENT"}`.

| Required operation | Arguments | Result |
|---|---|---|
| `:read-file` | `[path]` | Full text |
| `:write-file`, `:append-file` | `[path content mode]` | Create missing parents and write or append text; return value ignored. |
| `:exists` | `[path]` | Boolean |
| `:stat` | `[path]` | Map with booleans `:is-file` and `:is-directory`, `:size` in bytes, and ISO timestamp strings `:mtime` and `:birthtime`. |
| `:mkdir` | `[path recursive? mode]` | Create directory; return value ignored. |
| `:readdir` | `[path]` | Vector of entry names |
| `:readdir-with-types` | `[path]` | Vector of maps, e.g. `{:name "notes" :type :directory}` or `{:name "plan.md" :type :file}` |
| `:rm` | `[path recursive? force?]` | Remove path; `force?` tolerates missing paths. Return value ignored. |
| `:rename` | `[src dest]` | Move file or directory; return value ignored. |

Optional operations are off by default. Set a flag in client
`[:session-fs :capabilities]` only if **every** session provider implements it.

| Flag | Provider functions and results |
|---|---|
| `:binary` | `:read-file-bytes [path]` returns a JVM byte array; `:write-file-bytes [path bytes mode]` receives one. The SDK handles Base64 on the wire. |
| `:read-file-range` | `:read-file-range [path offset length]` returns `{:content byte-array :byte-length total-file-size}` from the same read. Use byte offsets, not character offsets. `nil` length means through EOF; zero length or an offset past EOF returns empty content. Independent of `:binary`; implement bounded reads without downloading the full file for a slice. |
| `:sqlite` | In a nested `:sqlite` map, supply `:exists []` (boolean) and `:query [query-type sql params]` (`:exec`, `:run`, or `:query`; named bindings or `nil`). Return `nil` for an empty result or a map with `:rows` (vector of row maps), `:columns` (vector of names), `:rows-affected` (nonnegative integer), and optional `:last-insert-rowid`. Optional `:transaction [statements]` runs maps with `:query-type`, `:query`, and optional `:params` atomically and returns one result map per statement, in order. |

The [framed provider tests](../../test/github/copilot_sdk/native_fs_test.clj)
exercise binary data, byte ranges, and SQLite results without requiring a
model or database service.

## Message options

Pass a prompt string or a map. Do not infer a new application permission
from an attachment, a model response, or a message's source.

| Key | Type | Default or omission |
|---|---|---|
| `:prompt` | String | Required in a message map. |
| `:timeout-ms` | Positive integer, at most 2147483647 | `start-turn!` and `send-and-wait!!` only; defaults to 60000. A timeout ends the local wait, **not** the agent's work. Do not retry blindly. |
| `:mode` | `:enqueue` or `:immediate` | Omitted uses the runtime delivery mode. Immediate steering cannot request structured output. |
| `:max-tool-turns` | Integer from 0 to 4294967295 | Override the session limit for this request. Omit to keep the session default. Not valid with `:mode :immediate`. |
| `:agent-mode` | `:interactive`, `:plan`, `:autopilot`, or `:shell` | Omitted uses the session mode. |
| `:attachments` | Vector of attachment maps | Omitted sends none. Examples: `{:type :file :path path}`, `{:type :blob :data base64-text :mime-type media-type}`. |
| `:response-schema` | JSON Schema map | Omit for normal text. A structured wait requires a nonblank final root assistant response without tool requests; otherwise it fails. The result is still an event, not a parsed JSON map. |
| `:source`, `:display-prompt`, `:client-turn-id`, `:request-headers` | Source (`:user`, `:system`, agent or automation ID map), display string, application turn ID, string-to-string headers | Omit unless needed. |

A steering message from any source can replace the turn's `:client-turn-id`
for subsequent MCP calls. A visible user steering message without an ID
clears it. Resume does not restore this in-memory ID.

For example, allow one model turn on an open local session:

```clojure
(require '[copilot.sdk.helpers :as h])

(defn answer-in-one-turn [session question]
  (h/query!! session {:prompt question :max-tool-turns 1}))
```

Tools requested on the last allowed turn still run. If another turn is
needed, the runtime emits `:copilot/session.error` with `:error-type`
`"max_tool_turns"` instead of making that model call. Session start and
resume events can report the session's `:max-tool-turns` in their data.

## Events and history

`(copilot/subscribe session)` returns a **read channel of event maps**, not
`{:ok event}` results. It observes the whole conversation, not a particular
prompt. With overlapping turns, a live text fragment identifies an assistant
message but not necessarily the prompt that produced it. Use the turn's own
result for its answer; do not infer it from event order or `session.idle`.
Drain the subscription while the turn runs. An event has a type such
as `:copilot/assistant.message_delta` and content at `[:data :delta-content]`.
Each subscription buffers up to 64 events. Filtering by `:type` **after**
taking, including in a downstream channel, does not reduce admission to that
buffer. Drain promptly and check for a terminal `{:error exception}` before
filtering. On overflow, `ex-data` contains `:type :subscription-overflow`
and the first undelivered `:event`; this subscription will not resume.
Subscribe again for future events and use `history` to reconcile persisted
events by ID. History cannot restore ephemeral deltas. Do not resend the turn.
Use `clojure.core.async/close!` to unsubscribe in `finally`; this neither
aborts a turn nor detaches a session. Shutdown can also end a subscription
with an error.
As on an ordinary core.async channel, a `take!` callback must not block.
For blocking work, take with `<!!` on a thread your application owns.

Use `:events {:on-event f}` at open or resume to receive startup events.
Unlike this callback, `subscribe` does not replay events from before
registration. An idle callback reserves no worker. Up to **16 observer
callbacks per client** can run at once, and only one runs per session handle.
If all workers are busy, other sessions can still open or resume. Their
callbacks wait. After each callback, a session with more events goes to
the back of the queue. A blocked callback keeps its worker until it returns.

Each observer buffers **64 entries**. A retained startup batch takes one
entry and runs in order before live events for that session. There is no
separate client-wide buffer limit. If another event does not fit, the SDK
stops that observer and discards its pending events. When a worker is free,
the callback receives `{:error ex}` with `:type :observer-overflow` in
`(ex-data ex)`, unless delivery was cancelled. Other observers, subscriptions
and decisions continue.

Keep callbacks short. A type check inside a callback runs after the event
enters its queue. The SDK ignores the return value, including a channel.
A turn normally waits for its session's observer to receive the named
completion event. A turn started by an observer on the **same client** still
waits for the runtime reply and matching event. If the starting callback
is still running at that point, the turn does not wait for pending callback
delivery: all 16 workers could be waiting for turns on another session.
The target observer still receives events in order. Independent callers,
observers on other clients, and work that outlives the starting callback
keep the normal delivery guarantee. If shutdown cancels
delivery of the completion event, the outstanding turn fails rather than
returning a successful result. A callback exception is logged; it does not turn
a successful runtime response into a failed turn. If application I/O throws
a nonfatal exception during interruption, the SDK logs its class without
including the application's exception message. That exception does not turn
a confirmed detach or shutdown into a failure. A fatal error during
interruption reaches the worker's uncaught-exception handler even if no
caller waits for it. Keep blocking decisions out
of event observers.

If the connection ends unexpectedly, the SDK stops accepting decisions and
new requests. Events already accepted by the reader still go to subscriptions
and ordinary observers in order. After the last accepted notification, an
observer has up to 500 ms to drain; a timeout is logged and any outstanding
delivery receipts fail. If a detach, delete, or failed open is already in
progress when the connection ends, its cleanup cancels the session observer.
A detach or delete that received no reply reports the connection error,
including when delete was still checking the session inventory. Closing
the handle after connection loss also cancels its observer. In both cases,
subscriptions keep events the reader already accepted, and a session without
an observer keeps a turn result confirmed before the loss.
When the observer itself closes its session,
the SDK stops further delivery without interrupting that callback's remaining
work. The earlier drain timer no longer applies once self-close has stopped
delivery. Until that callback returns, closing the session or client from
another thread can still interrupt it. The handle cannot be used for new work after
`close!!` returns. No detach is sent on a dead connection. Still close the
client to stop any remaining observers and release its native host. A graceful
client close cannot confirm remote shutdown after connection loss.
If a turn received its runtime reply and matching completion event
before EOF, it waits for observer delivery under the original deadline. If
the observer drains, the turn returns the runtime result or error. If the
drain times out or the worker stops before delivery finishes, the wait fails
with `:observer-drain-timeout` or `:observer-stopped`. An unanswered request
or a reply still missing its named event also fails.

`(copilot/lifecycle-events client)` is a separate read channel for
runtime-reported **client lifecycle** notifications about sessions. Close it
to unsubscribe without detaching those sessions. Do not look for assistant
text on the lifecycle channel. The SDK does not synthesize a notification
for each local open/close/delete. Do not use the arrival of one as evidence
that an operation completed. Use the operation's own result and query
`session-metadata` or `list-sessions` for current runtime state.

### Extension-state notifications

```clojure
(require '[clojure.core.async :as a]
         '[copilot.sdk :as copilot])

(defn print-extension-change [client]
  (let [changes (copilot/extension-host-state-events client)]
    (try
      (copilot/await!! (copilot/set-extension-host-state-notifications! client true))
      (let [[value port] (a/alts!! [changes (a/timeout 10000)])]
        (when-not (= port changes)
          (throw (ex-info "Timed out waiting for extension state" {})))
        (when-let [error (:error value)] (throw error))
        (when (nil? value) (throw (ex-info "Extension-state subscription closed" {})))
        (println "Extension state changed:" value))
      (finally (a/close! changes)))))
```

This client-wide channel carries session ID strings, not event maps or an
extension inventory. It receives changes only after subscription; subscribing
does not enable runtime notifications. Only the original runtime controller
can enable them. The native Clojure client owns that connection.

Each subscription preserves arrival order and buffers 64 IDs. Overflow or
client closure ends the channel with `{:error exception}`, as for other event
subscriptions. Consume on an application-owned thread when your work blocks.
Closing one subscription does not affect the others. Setting notifications
to false preserves subscriptions and already received notifications; it
does not cancel queued deliveries. Client shutdown closes all subscriptions.
See the credential-free [extension-events example](../../examples/extension_events.clj)
for create, enable, disable, and cleanup in one scope.

### Historical event values

The default `history` view, like a live session event, uses a keyword `:type`
and leaves the envelope's `:timestamp` as an ISO string. If an event was
copied from another session, optional `:occurred-at` is the time it happened;
`:timestamp` is when this copy was recorded. Both are ISO strings. Selected fields
**inside `:data`** become `java.time.Instant`: `:start-time` on
`:copilot/session.start` and `:cache-expires-at` on `:copilot/assistant.usage`.
If coercion fails, the SDK retains the original data and normalizes the type.
For archival or inspection use `(copilot/await!! (copilot/history session :raw))`: this returns
the original JSON values, with string keys, timestamp strings, explicit nulls
as `nil`, and exact integers. These are decoded values, not the original bytes.

User messages and system notifications can include `:responses-text-format`
in their data. Its `:format` and `:initial-format` values are opaque JSON:
nested application keys retain their original spelling in both live events
and history. An omitted value is different from explicit JSON null (`nil`).
For usage events, an absent `:cache-read-tokens` does not mean the provider
reported zero. Session errors can include `"empty_turn"` or
`"static_context_blocked"` in `:error-code`; inspect the code rather than
parsing the message.

In live events and history, `:copilot/user.message` can include an
`:actor-login` (string or explicit `nil`) and ordered `:host-instructions-before`
and `:host-instructions-after` vectors. Each instruction has `:message-id`,
`:role` (`"system"` or `"developer"`) and `:content`. These are observations,
not extra message options. `:copilot/session.skills_loaded` can report
`:truncation` and mark individual skills `:truncated`. A session error can
include `:retry-after-seconds`; `:copilot/model.call_failure` can report
the transport failure class and operation. Missing values are not defaults.

## Historical reference links

Older architecture decisions link to these 1.x names. None is a 2.x alias.

### create-session

Use `with-session` or `open-session!!`. The [1.x create-session reference](https://github.com/copilot-community-sdk/copilot-sdk-clojure/blob/01246672fc5fb8e8f2b50437eea6a55145e54934/doc/reference/API.md#create-session)
describes the old API.

### query-seq

Use `subscribe` within an owned session instead of the 1.x lazy sequence.
The [1.x query-seq contract](https://github.com/copilot-community-sdk/copilot-sdk-clojure/blob/01246672fc5fb8e8f2b50437eea6a55145e54934/doc/reference/API.md#query-seq)
applies only to that revision.

### query-chan

Use `start-turn!` for a request result or `subscribe` for a session event
stream. See [the 1.x query-chan contract](https://github.com/copilot-community-sdk/copilot-sdk-clojure/blob/01246672fc5fb8e8f2b50437eea6a55145e54934/doc/reference/API.md#query-chan)
if maintaining an old application.
