# Getting started

Send one question, then keep a session open for follow-ups. A **client** owns
the native runtime; a **session** holds one conversation. A **turn** is one
prompt and its outcome.

## Run the examples

From a 2.x checkout with the Clojure CLI and a 64-bit JDK, run:

```bash
./run-all-examples.sh query        # One question and its answer.
./run-all-examples.sh basic-chat   # A follow-up that uses the first answer.
```

Both run the native SDK in a fresh home against a local model fixture; no
account is needed. The first dependency download needs network access.
Use `./run-all-examples.sh --live basic-chat` to try your Copilot-enabled
account instead. Live prompts may consume account usage.

## Use a GitHub-backed model

Start a REPL with `clojure -M:native-darwin-arm64` (macOS arm64) or
`clojure -M:native-linux-x64` (glibc Linux x64). These aliases belong to
the checkout. For another application, [add the SDK](#add-the-sdk-to-another-application)
and start `clojure -M`.

```clojure
(require '[copilot.sdk.helpers :as h])

(def config
  {:client {:mode :empty :base-directory "target/copilot-demo"
            :github {:use-logged-in-user? true}}
   :session {:tools {:available-tools []}}})

(h/query-once!! config "What makes a rainbow?")
```

`query-once!!` returns the assistant's text, detaches the session and closes
the client. This personal example opts in to your signed-in GitHub account
(`gh auth login`); the runtime does not use the Copilot CLI's normal state
directory or system keychain. For a service, [pass each user's credential on
the session](guides/deployment.md#serve-multiple-users), not on the client.

Choose `:empty` when you want to decide what the model can use. It disables
repository hooks, skills and cross-session memory by default. `[]` allows
no tools. Choose `:coding-agent` for a trusted personal workspace where you
want built-in coding tools and workspace discovery. Neither mode is a sandbox.

## Keep the conversation open

Define `chat!`, then call `(chat! config)` and type one question per line.
Each turn uses the same session, so you can refer to an earlier answer.

```clojure
(require '[clojure.string :as str] '[copilot.sdk.helpers :as h])

(defn chat! [config]
  (h/with-conversation [session config]
    (loop [prompt (read-line)]
      (when (and prompt (not (.equalsIgnoreCase "exit" prompt)))
        (when-not (str/blank? prompt)
          (println "Assistant:" (h/query!! session prompt)))
        (recur (read-line))))))
```

`exit` or end of input stops the loop without sending another prompt. The
scope detaches the session and closes the client on exit or error. A turn
timeout does not retry or abort a submitted prompt.

| To extend this conversation | What to use |
|---|---|
| Print text as it arrives | Set `:events {:streaming? true :on-event f}`. The [event callback](reference/API.md#events-and-history) receives text deltas; `query!!` still returns the final text. Try `query-streaming`. |
| Do other work before the answer | [Start a turn](reference/API.md#operations) with `start-turn!` **instead of** `query!!`. Its channel delivers that prompt's result. A [subscription](reference/API.md#events-and-history) observes all session events, not just that turn. Try `query-async`. |
| Let the model call your code | Add a [tool definition, allowlist and permission handler](reference/API.md#tool-and-permission-callbacks) to `:session`. An allowlist does not approve a call. Try `permission-policy`. |
| Change the tools on an open session | **Experimental:** [`set-tools!`](reference/API.md#tool-and-permission-callbacks) replaces this client's definitions. Pass `[]` to remove them without changing permissions. |
| Connect tools or change the assistant's instructions | Configure [Model Context Protocol (MCP) servers and custom agents](reference/API.md#mcp-servers-and-custom-agents), or set [`:system-message` in the session options](reference/API.md#session-options). |
| Trace requests | See [host telemetry, content capture and trace context](reference/API.md#host-telemetry-and-plugins). |

## Add the SDK to another application

Community SDK version in this checkout: `2.0.7.0`. Do not substitute
a published 1.x JAR or assume a development build is on Maven Central. For example,
place the 2.x checkout next to your application. On macOS arm64, use this
application `deps.edn`:

```edn
{:deps
 {io.github.copilot-community-sdk/copilot-sdk-clojure
  {:local/root "../copilot-sdk-clojure"}
  com.microsoft/copilot-sdk-runtime$darwin-arm64 {:mvn/version "2.0.7"}}}
```

For glibc Linux x64, use `com.microsoft/copilot-sdk-runtime$linux-x64`
instead. Include **one** matching classifier. This Maven artifact contains
the platform binary, not the Java SDK. The loader verifies its checksum and
needs a writable JVM temporary directory that permits native code loading.
If the classifier is absent or incompatible, opening the client fails; there
is no process or TCP fallback. The acceptance matrix covers glibc Linux x64
with JDK 17 and macOS arm64 with JDK 21, not every published classifier.

The checkout retains `:native-2.0.6-darwin-arm64` and
`:native-2.0.6-linux-x64` as opt-in aliases for the previous runtime. Use one
instead of the current native alias when running examples or tests from this
checkout against v2.0.6; applications can also pin runtime version `2.0.6`
in their own `deps.edn`.

**Keep the original classifier JAR as a separate file on the runtime
classpath.** An application uberjar (one JAR containing its dependencies)
can include the Clojure SDK and JNA, but must exclude the classifier from
merging, shading, or nesting. Put the unmodified classifier beside the
application JAR and include both on the classpath. Verification covers the
whole published classifier archive, not just `runtime.node`.

The SDK extracts the verified runtime once per JVM. A process crash can
leave its temporary files behind. On Windows a loaded native library can
remain locked until the JVM exits. Use a deployment-owned temporary directory
that you can clean up **after** the application stops.

The session storage root is not a filesystem sandbox. On macOS the pinned
runtime can create `~/Library/Application Support/Microsoft/DeveloperTools/deviceid`
under the process user's home, even if an `:empty` client only opens and
pings with a separate `:base-directory`. An application session filesystem
does not redirect host-wide files. If all writes must be isolated, run the
JVM under a dedicated OS account or container with its own home and temp
directory; enforce write restrictions at the OS boundary.

## Connect your own model

Use this configuration instead of `config` with either `h/query-once!!` or
`chat!`. Supply a private state directory, a trusted OpenAI-compatible endpoint
base URL (including `/v1` where required) and a model ID it serves. The
endpoint receives the prompt; this example sends no model key and grants no tools.

```clojure
(defn local-config [state-dir base-url model-id]
  {:client {:mode :empty :base-directory state-dir}
   :session {:model "local/chat"
             :inference {:providers [{:name "local" :provider-type :openai :base-url base-url}]
                         :models [{:provider "local" :id "chat" :model-id model-id :wire-model model-id}]}
             :github {:capi {:enabled? false}}
             :tools {:available-tools []}}})
```

`"local/chat"` selects the local catalog entry; `:wire-model` selects the
deployment the endpoint receives. Named provider catalogs are experimental
upstream.

## Verify a checkout

```bash
bb test
bb test:native native-darwin-arm64  # or native-linux-x64
./run-all-examples.sh
bb jar
bb test:artifact native-darwin-arm64  # or native-linux-x64
```

`bb jar` builds locally. Run `bb test:artifact` **after** building: it starts
a fresh consumer that resolves the JAR's dependencies from its POM. None of
these commands signs in or publishes a release. The protected release
dispatch has a separate authenticated smoke gate. A missing
`COPILOT_NATIVE_SMOKE_TOKEN` blocks that gate; the offline commands do not
use it.
