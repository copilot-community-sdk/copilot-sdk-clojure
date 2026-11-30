# Documentation

Use the native Clojure SDK to run Copilot inside your JVM.

| Task | Guide |
|---|---|
| Send one question, then read follow-ups from the terminal | [Getting started](getting-started.md) |
| Share a client and resume only the caller's conversations | [Serve multiple users](guides/deployment.md#serve-multiple-users) |
| Update a CLI-based application | [Migration from 1.x](guides/native-2x.md) |
| Choose an operation, handle errors, and release resources | [Public API](reference/API.md) |
| Run the demos | Use `./run-all-examples.sh --live` for the portable live suite, or `./run-all-examples.sh` for offline smoke tests. Add a demo name to run just one. See `examples/README.md`. |
| Choose where sessions run and where tools act | [Deployment patterns](guides/deployment.md), [native runtime decision](adr/2026-11-24-native-only-runtime.md) |
| Understand turn results and live session events | [Turn completion decision](adr/2026-11-27-turn-completion.md) |
| Maintain event schemas or documentation | [Code generation](codegen.md), [documentation style](style.md) |

`bb docs` generates the public namespace reference: `copilot.sdk`,
`copilot.sdk.helpers`, `copilot.sdk.specs`, `copilot.sdk.instrument`, and
`copilot.sdk.tool-set`. The protocol transport and generated wire
namespaces are internal, not application APIs.

The native decision defines the current scope. Earlier decisions in `doc/adr/`
record why 1.x worked as it did; they are not transport or feature promises for
2.x. See the [1.x documentation at its source revision](https://github.com/copilot-community-sdk/copilot-sdk-clojure/tree/01246672fc5fb8e8f2b50437eea6a55145e54934/doc)
for those APIs and the [historical benchmark evidence](https://github.com/copilot-community-sdk/copilot-sdk-clojure/tree/01246672fc5fb8e8f2b50437eea6a55145e54934/benchmarks)
for that implementation. No 2.x performance comparison follows from those measurements.

In `test/resources/`, `native_2_0_1_contracts.edn` is the frozen upstream and
preview inventory. `native_2_0_1_rc_overlay.edn` maps that inventory to the
candidate's source, tests, and outstanding gaps. A mapped symbol or a passing
example is not a certificate of complete upstream parity.
