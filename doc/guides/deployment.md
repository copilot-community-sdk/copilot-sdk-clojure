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
| Many sessions on one client | [One `with-session` per conversation](../../examples/query_multi.clj) on the same client in a service JVM. | No tools, or tools that call the application's APIs. | Route each caller to its own session, credentials and stored state. |
| Promote a session to a sandbox | **No live promotion.** Between turns, detach in the service JVM and [resume by ID](../../examples/session_resume.clj) with a new handle in the sandbox JVM. | Start without shell or file tools; enable the required tools only in the sandbox. | Provision the sandbox, share the saved session state, and route the next request to the new owner. |
| Shared loop, isolated tools | Stays in the service JVM. | Shell and file operations run in the sandbox. It needs no agent. | Supply the sandbox and a [custom tool handler](../../examples/tool_integration.clj) that sends it an authorized operation and returns the result. Leave host shell and file tools off the allowlist. |
| Isolated workers | A coordinator session runs in the service JVM. Each worker runs its own client and session in a sandbox JVM. | Each worker uses the tools in its own sandbox. | Register a delegation tool. Start workers, send each a task rather than a single tool call, collect its result, and stop it. |
| Direct tools and workers | The coordinator keeps its loop; workers have their own loops. | A direct tool can read one file in the coordinator's sandbox; a worker can review a set of files in its own sandbox. | Register both tools on the coordinator session. Check permissions for direct operations and for delegated tasks. |

For a shared client, use `:mode :empty`. Register application tools in
`[:tools :definitions]` and list the allowed tools in `[:tools :available-tools]`
on each session (`[]` for none). An allowlist controls which tools the model
can request; it does not isolate a process or authorize access to another
user's data.

The [multi-agent example](../../examples/multi_agent.clj) starts parallel
turns and combines their results on **one client in one JVM**. It does not
create isolated workers. Nor can other application processes connect to that
client's runtime. Unlike the [Node.js 2.0.4 connection factories](https://github.com/microsoft/copilot-sdk/blob/b37e9a311f9fb6a7c31a568af13369ea059aa3e9/nodejs/src/types.ts#L348-L405),
the [Clojure SDK](../adr/2026-11-24-native-only-runtime.md#decision) neither
connects to a runtime over TCP nor starts one over stdio.

## What survives a handoff?

For promotion, finish the turn, save the full ID from `session-id`, then
detach. Both JVMs need the same saved state. Use a shared volume or back a
[session filesystem](../../examples/session_filesystem.clj) with durable
storage. The example uses memory shared by two clients in one JVM.

In the new JVM, authorize the caller before using `with-resumed-session`.
For shared runtime-owned storage, use the full SDK-generated UUID from your
ownership record, not a UUID prefix or a custom ID that looks like one.
Supply the tool allowlist and any tool definitions, credentials, callbacks
and model catalog the session needs. The new owner gets a **new handle**:
neither the old handle nor its live turn moves. When the hosting JVM exits,
its loop stops. For a [pending tool or permission request](../../examples/manual_tool_resume.clj),
resume with `:continue-pending-work? true` and answer the saved request ID
with `respond!!`.

Reading saved events with `history` or observing an open session with
`subscribe` does not synchronize multiple live clients. That is the purpose
of the **Agent Host Protocol (AHP)**. The [upstream AHP host](https://github.com/microsoft/copilot-sdk/blob/b37e9a311f9fb6a7c31a568af13369ea059aa3e9/nodejs/src/client.ts#L3635-L3649)
is experimental and is not part of the public Clojure API.
