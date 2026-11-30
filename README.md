# Copilot SDK for Clojure

Run Copilot in your JVM and work with Clojure maps and core.async channels. The
SDK uses JNA to call the Rust C interface directly. It does not use the Java
SDK, start a Copilot CLI, or connect to an existing runtime.

## Try a model conversation

From this **2.x checkout**, on macOS arm64 or glibc Linux x64:

```bash
./run-all-examples.sh basic-chat          # Local model fixture, no account.
./run-all-examples.sh --live basic-chat   # Your Copilot account and a real model.
./run-all-examples.sh --live              # Every portable example, in teaching order.
```

The two `basic-chat` questions share a session. `--live` uses a Copilot-enabled
account (for example, through `gh auth login`) and can consume account usage.
Omit `--live` for the same native runtime with a local model fixture. The
commands need the Clojure CLI, a JDK and access to fetch dependencies on first
use. Each [example](examples/README.md) is a short, standalone file.

The application code is short:

```clojure
(require '[copilot.sdk.helpers :as h])

(def config
  {:client {:mode :empty :base-directory "target/copilot-demo"
            :github {:use-logged-in-user? true}}
   :session {:tools {:available-tools []}}})

(h/query-once!! config "What is the capital of Japan?")
;; => "The capital of Japan is Tokyo."
```

This personal demo opts in to your signed-in account and gives the model no
tools. `query-once!!` waits for text and closes both handles. To ask follow-ups,
[keep the conversation open](./doc/getting-started.md#keep-the-conversation-open).
For a [shared service](./doc/guides/deployment.md#serve-multiple-users), keep one
`:empty` client, check session ownership, and supply each user's current credential
on session create and resume. The storage root is not a filesystem sandbox.

## Install and migrate

Use this checkout as a local dependency. Add **one** platform JAR from the
[upstream runtime dependency](https://central.sonatype.com/artifact/com.microsoft/copilot-sdk-runtime).
Use the version in the matching native alias in [`deps.edn`](./deps.edn),
not the latest Maven version. [Getting started](./doc/getting-started.md#add-the-sdk-to-another-application)
has a copyable example. `bb jar` builds the community SDK without bundling
the platform binary or publishing it.

| I want to… | Start here |
|---|---|
| Install the runtime or configure my own model | [Getting started](./doc/getting-started.md) |
| Port a 1.x application or check a deployment constraint | [Migration from 1.x](./doc/guides/native-2x.md) |
| Look up operations, option maps, or event behavior | [API reference](./doc/reference/API.md) |
| Run a live model demo or a credential-free smoke test | [Executable examples](./examples/README.md) |
| Choose where sessions run and where tools act | [Deployment patterns](./doc/guides/deployment.md) |
| Verify the JAR from another JVM before release | [Candidate and release checks](./PUBLISHING.md) |

The compatibility target is the **stable in-process** surface of the
[upstream Node.js SDK](https://github.com/microsoft/copilot-sdk) for that release,
not every generated RPC or experimental extension. In-process hosting is not
a security sandbox: a Rust panic terminates the host JVM. If you need a
separate CLI process, TCP, or a parent extension host, keep using the
[1.x SDK and its manual](https://github.com/copilot-community-sdk/copilot-sdk-clojure/tree/01246672fc5fb8e8f2b50437eea6a55145e54934).

See the [documentation index](./doc/index.md), [changelog](./CHANGELOG.md),
and [license](./LICENSE).
