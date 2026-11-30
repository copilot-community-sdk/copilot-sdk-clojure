# ADR: Change tool handlers on the runtime reply

Status: Accepted for the experimental 2.x API.

Expose one operation, `set-tools!`, for [Node's complete tool replacement](https://github.com/microsoft/copilot-sdk/blob/b37e9a311f9fb6a7c31a568af13369ea059aa3e9/nodejs/src/session.ts#L3530-L3589).
Reuse the definitions accepted at session open. There is no separate API for
changing handlers or tool permissions.

The frame reader can receive a tool request before its callback worker is
ready. Bind that request to the handlers active at receipt. Switch handlers
on the successful replacement reply, not when the caller takes its result.

Silence is not a rejection: a written change might already have taken effect.
Keep later replacements on that handle waiting for the reply or close; do
not retry or block unrelated requests. Bound the number waiting rather than
guess which handlers are active when a timer expires.
