# Copilot SDK examples

Each `.clj` file here is a short, standalone program that shows one part of
the SDK. Read the file, run it, and compare its output with the code.

```bash
./run-all-examples.sh query          # Local model fixture; no account needed.
./run-all-examples.sh --live query   # Your Copilot account and a real model.
```

Both commands print the question and the answer, for example
`Assistant: Tokyo.` Start from this checkout on macOS arm64 or glibc Linux x64
with the Clojure CLI and a JDK. The first run downloads dependencies.

## How an example is set up

Every example uses only the public SDK namespaces, and every runnable
example has a `-main` without arguments. Most begin with the same options:

```clojure
(def config
  {:client {:mode :empty :base-directory "target/copilot-demo"
            :github {:use-logged-in-user? true}}
   :session {:tools {:available-tools []}}})
```

- `:empty` mode turns off repository hooks, skills and memory by default, and
  the session must list the tools that the model can use.
- `:base-directory` keeps session state in the git-ignored
  `target/copilot-demo`, not in your normal Copilot state.
- `:use-logged-in-user?` uses the account that you signed in with through the
  GitHub CLI (`gh auth login`). Examples that make no model request omit it.
- An empty tool list means that the model can only reply with text. Examples
  that give the model tools list exactly those tools.

To try other prompts or options, edit the example and run it again.

## Run one example directly

The script selects the platform for you. You can also run an example with
the Clojure CLI. On macOS arm64:

```bash
clojure -J--enable-native-access=ALL-UNNAMED -M:examples:native-darwin-arm64 -m session-resume
```

Use `native-linux-x64` instead on glibc Linux x64.

## Choose an example

`./run-all-examples.sh --live` runs these examples in this order against your
account. Live runs send prompts to the model, print its replies, and can
consume account usage.

| Example | What it shows |
|---|---|
| [query](query.clj) | `h/query-once!!` opens a client and a session, waits for the reply text, then closes both. |
| [basic-chat](basic_chat.clj) | `h/with-conversation` keeps one session, so a follow-up question can refer to the first answer. |
| [query-multi](query_multi.clj) | One client, a new session for each question: no answer sees another's history. |
| [session-resume](session_resume.clj) | Close a session, resume it by ID, continue the conversation, then delete it. |
| [structured-answer](structured_answer.clj) | `h/query-json!!` with a schema; the application still checks the values. |
| [structured-output](structured_output.clj) | Extract a summary and action items from a meeting note as JSON. |
| [query-streaming](query_streaming.clj) | Print text deltas from an `:on-event` callback; `h/query-once!!` returns the final text. |
| [query-async](query_async.clj) | Read events and the turn result from channels with `alts!!` on the application thread. |
| [session-events](session_events.clj) | Select the conversation events from a subscription, which also receives runtime telemetry. |
| [file-selection](file_selection.clj) | Attach selected text from a file; the model receives only that text. |
| [file-attachments](file_attachments.clj) | Attach a file path and give the model a tool that reads the file. |
| [tool-integration](tool_integration.clj) | A custom tool returns `:success` or `:failure` with text for the model. |
| [permission-policy](permission_policy.clj) | Reject a forbidden call first. For other calls, check whether the runtime permits Assisted or application approval. |
| [user-input-simple](user_input_simple.clj) | Answer the model's `ask_user` question in application code. |
| [user-input](user_input.clj) | Answer the question in one session and skip it in another. |
| [ask-user-failure](ask_user_failure.clj) | Skip the question by throwing from the callback; the turn still finishes. |
| [elicitation-provider](elicitation_provider.clj) | Fill only the application's own form; decline other forms and URL requests. No account needed. |
| [metadata-api](metadata_api.clj) | Read the runtime status and session metadata, then delete a session. No account needed. |
| [extension-events](extension_events.clj) | Subscribe before enabling extension-state notifications, then disable and close the subscription. No account needed. |
| [model-switch](model_switch.clj) | Check the `switch-model!` outcome before asking the second model about the first turn. |
| [reasoning-effort](reasoning_effort.clj) | Select a reasoning effort that `list-models` reports for a model. |
| [infinite-sessions](infinite_sessions.clj) | Configure automatic context compaction. A short conversation does not trigger it. |
| [config-skill-output](config_skill_output.clj) | Install a disabled skill, and save a large tool result to a file. |
| [lifecycle-hooks](lifecycle_hooks.clj) | Application hooks add context and report events while host-discovered user and plugin hooks are disabled. |
| [multi-agent](multi_agent.clj) | Start three research turns before waiting for any, then pass the findings to an analyst and a writer. |
| [manual-tool-resume](manual_tool_resume.clj) | Leave permissions pending with `:no-result`. Finish a tool call across three clients by saving and answering the request IDs. |

These examples run by name only:

| Example | What it shows |
|---|---|
| [session-filesystem](session_filesystem.clj) | Keep session state in a filesystem that the application provides. No account needed. |
| [structured-output-primitive](structured_output_primitive.clj) | The same extraction as `structured-output` with `send-and-wait!!` and `h/decode-json`. |
| [user-input-stdin](user_input_stdin.clj) | Answer the model's question with a line typed in the terminal, read before the turn starts. |
| [permission-bash](permission_bash.clj) | **Runs a real process.** A hook allows only two demo commands. The application approves the greeting only if the runtime permits host approval. |
| [commands](commands.clj) | Define slash commands. Only a UI host dispatches them, so this file has no `-main`; the offline runner acts as the host. |

## Use your own model endpoint

[byok-provider](byok_provider.clj) uses a named provider catalog instead of a
Copilot account. [mcp-local-server](mcp_local_server.clj) lists files through a
local Model Context Protocol (MCP) server, and
[mcp-local-server-with-custom-tools](mcp_local_server_with_custom_tools.clj)
passes the names to a Clojure tool. Both MCP examples check the runtime's
approval policy before approving a listed tool on the application's behalf.
Set `COPILOT_DEMO_MODEL` to a model or
deployment that your endpoint serves, and select the endpoint:

| `COPILOT_DEMO_BASE_URL` | Provider | Credential variable |
|---|---|---|
| `http://127.0.0.1:PORT/v1` | Local OpenAI-compatible server, including Ollama | None; no key is sent |
| `https://api.openai.com/v1` | OpenAI | `COPILOT_DEMO_OPENAI_KEY` |
| `https://RESOURCE.openai.azure.com` | Your Azure OpenAI resource | `COPILOT_DEMO_AZURE_KEY` |
| `https://api.anthropic.com` | Anthropic | `COPILOT_DEMO_ANTHROPIC_KEY` |

```bash
./run-all-examples.sh --live byok-provider
COPILOT_DEMO_PYTHON="$(command -v python3)" ./run-all-examples.sh --live mcp-local-server
```

The MCP examples start the [bundled server](fixtures/directory_server.py) with
the trusted Python 3 that `COPILOT_DEMO_PYTHON` names. See
[Getting started](../doc/getting-started.md#connect-your-own-model) for an
application that supplies its own endpoint.

## Run the offline smoke tests

```bash
./run-all-examples.sh                     # Every example, with a local model.
./run-all-examples.sh structured-output   # One example.
```

The [offline runner](offline_examples.clj) starts each example's unchanged
`-main` in a separate JVM with an empty home directory. In that JVM only, it
replaces the account in the options that the example passes to
`open-client!!`, `open-session!!` and `resume-session!!` with a local model.
The example's own choices, such as streaming and the selected model, stay
unchanged. The SDK, the native runtime and its protocol stay real. The runner then checks the lines that the
example printed and the requests that the model received, and prints
`PASS: <name>`. This command never uses a signed-in account.

The runner also covers cases that cannot run unattended against an account:
it dispatches `/guide` and `/status` to the [commands](commands.clj), sends the
form provider a URL request (`elicitation-url`), and gives `user-input-stdin`
a listed choice, a freeform answer and end of input. With Python 3 and cached dependencies,
`python3 -B examples/fixtures/optional_smoke.py` runs the bring-your-own-model
and MCP examples against a loopback model, and
`python3 -B examples/fixtures/permission_smoke.py` runs `permission-bash`.

Offline runs belong in CI. Live runs show the API with the account and model
that you use. Neither replaces the protected release check. To run the 1.x
examples or find the 2.x equivalent of one, see
[Example migration](../doc/guides/native-2x.md#example-migration).
