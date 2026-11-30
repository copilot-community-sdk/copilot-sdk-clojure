# ADR: Acknowledge an application-owned memory after the write finishes

Status: Accepted as experimental for 2.x.

The [multi-tenancy guide](https://github.com/microsoft/copilot-sdk/blob/b37e9a311f9fb6a7c31a568af13369ea059aa3e9/docs/setup/multi-tenancy.md#memorystorememory)
lets each application use its own memory store. Accept a callback on a local
session, not a database or a new storage interface. The runtime validates
the memory and obtains approval. The application authorizes the destination
and completes the write.

Wait for the write, not for submission to a queue. Ignore the completed
callback's return value so a database row count needs no adapter. Failure
must not select a different store, and cancellation cannot undo a write
that already took effect. Recall and retention stay with the application.
See the [tagged Node callback](https://github.com/microsoft/copilot-sdk/blob/b37e9a311f9fb6a7c31a568af13369ea059aa3e9/nodejs/src/types.ts#L2544-L2597)
and the [Clojure writer contract](../reference/API.md#application-owned-memory-writes-experimental).
