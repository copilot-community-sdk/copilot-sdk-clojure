# Deployment patterns

The **agent loop** calls the model, dispatches the tools it requests, and
sends their results back to the model. The native loop runs in the JVM that
opens the client. The model endpoint can be elsewhere. A Clojure tool handler
runs in the JVM, but it can ask another process to do the work.

## Choose where work runs

Use the two placement decisions from the [SDK 2.0 architecture guide](https://commandline.microsoft.com/microsoft-copilot-sdk-2-0-github/).
The linked examples show the SDK calls, not the infrastructure.

| Pattern | Where the loop runs | Where tools act | What your application does |
|---|---|---|---|
| Whole agent per container | [One client and session](../../examples/basic_chat.clj) in a JVM inside each container. | Shell and file tools, if enabled, act inside that same container. | Start, restrict and stop the container for each session. |
| Many sessions on one client | [One client for the service](#serve-multiple-users), one session per conversation. | No tools, or tools that call the application's APIs. | Route each caller to its own session, credentials and stored state. |
| Promote a session to a sandbox | **No live promotion.** Between turns, detach in the service JVM and [resume by ID](../../examples/session_resume.clj) with a new handle in the sandbox JVM. | Start without shell or file tools; enable the required tools only in the sandbox. | Provision the sandbox, share the saved session state, and route the next request to the new owner. |
| Shared loop, isolated tools | Stays in the service JVM. | Shell and file operations run in the sandbox. It needs no agent. | Supply the sandbox and a [custom tool handler](../../examples/tool_integration.clj) that sends it an authorized operation and returns the result. Leave host shell and file tools off the allowlist. |
| Isolated workers | A coordinator session runs in the service JVM. Each worker runs its own client and session in a sandbox JVM. | Each worker uses the tools in its own sandbox. | Register a delegation tool. Start workers, send each a task rather than a single tool call, collect its result, and stop it. |
| Direct tools and workers | The coordinator keeps its loop; workers have their own loops. | A direct tool can read one file in the coordinator's sandbox; a worker can review a set of files in its own sandbox. | Register both tools on the coordinator session. Check permissions for direct operations and for delegated tasks. |

The [multi-agent example](../../examples/multi_agent.clj) starts parallel
turns and combines their results on **one client in one JVM**. It does not
create isolated workers. Nor can other application processes connect to that
client's runtime. Unlike the [Node.js 2.0.4 connection factories](https://github.com/microsoft/copilot-sdk/blob/b37e9a311f9fb6a7c31a568af13369ea059aa3e9/nodejs/src/types.ts#L348-L405),
the [Clojure SDK](../adr/2026-11-24-native-only-runtime.md#decision) neither
connects to a runtime over TCP nor starts one over stdio.

For a hybrid service, omit `:cloud` when creating a local session. To route
work to a cloud session, use the [create-only `:cloud` option](../reference/API.md#session-options).
Both use the embedded client; `:cloud` does not select a TCP transport.

## Serve multiple users

Open one `:empty` client without a token or automatic login. Request handlers
**borrow** it: they open and detach sessions but do not close the client.
`serve!` is your function; it returns when the service stops handling requests.

```clojure
(require '[copilot.sdk :as copilot] '[copilot.sdk.helpers :as h])

(defn run-service! [state-dir serve!]
  (copilot/with-client [client {:mode :empty :base-directory state-dir
                                :session-idle-timeout-seconds 600}]
    (serve! client (atom {}))))
```

The atom stands in for a trusted table: full session UUID to owner. On each
request, your authentication layer supplies `caller`, with `:owner` (for
example `[tenant-id user-id]`) and that user's current `:github-token`.
Do not take either field from the request body or store the token in the table.

```clojure
(defn session-options [caller]
  {:tools {:available-tools []} :github {:token (:github-token caller)}})

(defn start! [client owners caller prompt]
  (copilot/with-session [s client (session-options caller)]
    (let [id (copilot/session-id s)]
      (swap! owners assoc id (:owner caller))
      {:id id :answer (h/query!! s prompt)})))

(defn owned-id [owners caller requested-id]
  (let [[id owner] (find @owners requested-id)]
    (if (and owner (= owner (:owner caller)))
      id
      (throw (ex-info "Conversation not found" {:type :not-found})))))

(defn reply! [client owners caller requested-id prompt]
  (copilot/with-resumed-session [s client (owned-id owners caller requested-id)
                                 (session-options caller)]
    (h/query!! s prompt)))

(defn delete! [client owners caller requested-id]
  (let [id (owned-id owners caller requested-id)]
    (copilot/delete-session!! client id)
    (swap! owners dissoc id)
    nil))
```

`start!` lets the SDK generate the UUID. `reply!` accepts only an exact
match for this owner, never a prefix. A token authorizes model use, not
access to saved history. Build the UI's list from authorized records, not
the shared client's `list-sessions`. Check ownership before returning events
or history or deleting a conversation. If you add tools, allowlist only the
required tools and check access to the caller's data in each handler. For
short-lived credentials, supply a [session token provider](../reference/API.md#credentials-and-interactive-callbacks)
on both create and resume.

Skills are off in `:empty`. On create and resume, set `[:skills :enabled?]`
to `true` and select built-ins with `[:skills :included-builtin-skills]`
(default `[]`). For custom skills, the [skill example](../../examples/config_skill_output.clj)
uses `:directories` and `:disabled-skills`.

Detach keeps history; `delete!` removes it permanently from the runtime's
default store. With an [application-owned session filesystem](../reference/API.md#session-filesystem),
delete data through the provider after detach. Coordinate ownership changes
and deletion across requests.

A provider's *storage namespace* is the set of backing files it exposes.
Sessions that see the same consent files [share remembered approvals](https://github.com/microsoft/copilot-sdk/blob/b37e9a311f9fb6a7c31a568af13369ea059aa3e9/docs/setup/multi-tenancy.md?plain=1#L451-L467),
even with different session IDs. Partition approvals and transcripts by tenant
or session, authorize access, and reconnect each resumed session to its original
namespace. Do not give tools write access to consent files, even through shell
commands or path aliases. Coordinate writes when provider endpoints or processes
share backing files.

Memory writes are separate from session files. A local session can set
`[:state :memory]` to `{:enabled? true :store-memory writer}` (**experimental**).
Bind `writer` to the authorized store on each create and resume. Your
application supplies recall; the runtime does not read memories back from
your store. See the [writer example and cancellation contract](../reference/API.md#application-owned-memory-writes-experimental).

`:base-directory` sets the runtime's session and cache root, not a filesystem
sandbox. A positive `:session-idle-timeout-seconds` sets the idle cleanup
policy; it does not replace closing your handles.
`copilot/list-models` caches a successful list **per client**. Do not use
that list to decide which models a user may access.

For Mission Control requests, the upstream runtime reads
[`GITHUB_COPILOT_INTEGRATION_ID`](https://github.com/microsoft/copilot-sdk/blob/b37e9a311f9fb6a7c31a568af13369ea059aa3e9/docs/setup/multi-tenancy.md#integration-id)
from the service process environment for its `Copilot-Integration-Id` header.
It is not a session option. It identifies the integration, not the caller or the
[GitHub OAuth app](../reference/API.md#client-options).

## What survives a handoff?

To resume in a later process, finish the turn, save the full ID, then detach.
Both JVMs need the same session store: mount the same volume or back a
[session filesystem](../../examples/session_filesystem.clj) with durable storage.
A shared service must also persist its ownership table; the example atom
does not survive a restart.

Treat session archives as source data. In addition to the transcript,
`pr-survival-pending.json` can contain source text from before and after an
edit. Exclude that file from uploads when the text must stay on the host.
See the [runtime release notes](https://github.com/microsoft/copilot-sdk/releases/tag/v2.0.16).

In the new JVM, authorize the caller before using `with-resumed-session`.
For shared runtime-owned storage, use the full SDK-generated UUID from your
ownership record, not a UUID prefix or a custom ID that looks like one.
Supply the tool allowlist and any tool definitions, credentials, callbacks
and model catalog the session needs. The new owner gets a **new handle**:
neither the old handle nor its live turn moves. When the hosting JVM exits,
its loop stops. For a [pending tool or permission request](../../examples/manual_tool_resume.clj),
resume with `:continue-pending-work? true` and answer the saved request ID
with `respond!!`. To leave **new** permissions pending, also supply a
handler that returns `{:kind :no-result}`. Reapply session-scoped directory
trust only after checking the new host's working directory.

Reading saved events with `history` or observing an open session with
`subscribe` does not synchronize multiple live clients. That is the purpose
of the **Agent Host Protocol (AHP)**. The [upstream AHP host](https://github.com/microsoft/copilot-sdk/blob/b37e9a311f9fb6a7c31a568af13369ea059aa3e9/nodejs/src/client.ts#L3635-L3649)
is experimental and is not part of the public Clojure API.
