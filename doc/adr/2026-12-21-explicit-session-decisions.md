# ADR: Keep session decisions explicit

Status: Accepted for 2.x.

An application can leave a permission request pending or decline to handle
permissions at all. These are different choices in the
[upstream permission contract](https://github.com/microsoft/copilot-sdk/blob/14faabdd6c979854d1302eb4468a48efbfb810c4/nodejs/src/types.ts#L4772-L4784).
Advertise a handler only when the application supplies one, on both create
and resume. A handler can return `{:kind :no-result}` to let the application
answer later. Attribute an Assisted approval only when the handler returns
`(copilot/accept-assisted-approval)`.

Observers and decision handlers run independently. An observer can see a
request before its handler starts. Do not delay event delivery or let a
manual answer preempt the handler. Instead, `respond!!` waits for that
handler within the existing admission deadline, outside the registry and
notification locks. Recheck ownership and intervening completions before
sending. A decision worker must not wait for its own pool. An application
`future` inherits the handler's bindings but does not occupy its worker.
The handler must return without waiting for the manual answer.

The [model switch contract](https://github.com/microsoft/copilot-sdk/blob/14faabdd6c979854d1302eb4468a48efbfb810c4/nodejs/src/session.ts#L3574-L3631)
also distinguishes a request from a decision. A successful RPC can ask for
permission to summarize history instead of switching models. Keep the `nil`
success value of `set-model!`, but report this case as a typed error with
the result. Use `switch-model!` to inspect or answer the confirmation. Both
operations submit one request. Neither retries or selects a decision on the
application's behalf. The [runtime's rules for noninteractive history
conversion](../reference/API.md#operations) still apply.

Compaction can outlast a local RPC deadline. Dropping the reply cannot
stop the runtime from changing models. Keep the wait with the session
until a reply or retirement, and bound unanswered requests per client
instead of guessing how long a model call will take.
