(ns live-examples
  "Run one demo or the portable suite against a signed-in Copilot account."
  (:require [ask-user-failure]
            [basic-chat]
            [byok-provider]
            [clojure.string :as str]
            [config-skill-output]
            [elicitation-provider]
            [empty-mode]
            [file-attachments]
            [file-selection]
            [copilot.sdk :as copilot]
            [infinite-sessions]
            [lifecycle-hooks]
            [manual-tool-resume]
            [mcp-local-server]
            [mcp-local-server-with-custom-tools]
            [metadata-api]
            [model-switch]
            [multi-agent]
            [permission-bash]
            [permission-policy]
            [query]
            [query-async]
            [query-multi]
            [query-streaming]
            [reasoning-effort]
            [session-events]
            [session-resume]
            [structured-answer]
            [structured-output]
            [structured-output-primitive]
            [tool-integration]
            [user-input]
            [user-input-simple]
            [user-input-stdin]))

;; Each entry pairs a demo name with [function & default arguments].
;; The launcher supplies client and session option maps.
(def ^:private portable
  [;; Use a new client and session for one blocking query.
   ["query" [query/run query/default-prompt]]
   ;; Reuse one session so follow-up questions share conversation history.
   ["basic-chat" (into [basic-chat/run] basic-chat/default-prompts)]
   ;; Reuse a client, but start a separate session for each question.
   ["query-multi" (into [query-multi/run] query-multi/default-prompts)]
   ;; First teach a code word, then detach and resume. This prompt tests recall.
   ["session-resume" [session-resume/run session-resume/default-prompt]]
   ;; Request JSON and validate an answer with model-estimated confidence.
   ["structured-answer" [structured-answer/run structured-answer/default-prompt]]
   ;; Use query-json!! to extract a meeting summary and action items.
   ["structured-output" [structured-output/run structured-output/default-prompt]]
   ;; Stream text through an event callback and receive the final turn separately.
   ["query-streaming" [query-streaming/run query-streaming/default-prompt]]
   ;; Consume session events and the turn result on core.async channels.
   ["query-async" [query-async/run query-async/default-prompt]]
   ;; Count observed session events while streaming and awaiting the turn result.
   ["session-events" [session-events/run session-events/default-prompt]]
   ;; Attach selected text and its range from a file to a message.
   ["file-selection" [file-selection/run file-selection/default-prompt]]
   ;; Attach a file reference and allow a custom tool to read that file.
   ["file-attachments" [file-attachments/run file-attachments/default-prompt]]
   ;; Register a custom catalog tool that can return success or failure.
   ["tool-integration" (into [tool-integration/run] tool-integration/default-languages)]
   ;; Deny a custom-tool request with a permission callback before it executes.
   ["permission-policy" [permission-policy/run permission-policy/default-prompt]]
   ;; Answer a model's ask_user request with a preset.
   ["user-input-simple" [user-input-simple/run user-input-simple/default-prompt]]
   ;; Handle both an answered and a skipped ask_user request.
   ["user-input" [user-input/run user-input/default-prompt]]
   ;; Fail the user-input callback to simulate a skipped question.
   ["ask-user-failure" [ask-user-failure/run ask-user-failure/default-prompt]]
   ;; Handle a form request in the application without a model turn.
   ["elicitation-provider" [elicitation-provider/run]]
   ;; Inspect runtime status and stored session metadata, then delete the session.
   ["metadata-api" [metadata-api/run]]
   ;; Switch between two available models while keeping one session's history.
   ["model-switch" [model-switch/run model-switch/default-prompt]]
   ;; Select a model and one of its advertised reasoning-effort levels.
   ["reasoning-effort" [reasoning-effort/run reasoning-effort/default-prompt]]
   ;; Set context-compaction thresholds and inspect history for compaction events.
   ["infinite-sessions" (into [infinite-sessions/run] infinite-sessions/default-prompts)]
   ;; Disable a skill and save oversized custom-tool output to a file.
   ["config-skill-output" [config-skill-output/run config-skill-output/default-prompt]]
   ;; Add guidance and observe session, tool, and agent lifecycle hooks.
   ["lifecycle-hooks" [lifecycle-hooks/run lifecycle-hooks/default-prompt]]
   ;; Run research turns in parallel sessions, then synthesize their results.
   ["multi-agent" (into [multi-agent/run] multi-agent/default-topics)]
   ;; Resolve pending permission and tool requests across three client lifetimes.
   ["manual-tool-resume" [manual-tool-resume/run manual-tool-resume/default-prompt]]])

(def demos (into {} portable))

;; Select these by name; they use an application-provided model endpoint.
(def ^:private optional-demos
  {;; Register a named provider and model without signing in to GitHub Copilot.
   "byok-provider" [byok-provider/run byok-provider/default-prompt]
   ;; Use an application-owned session filesystem and a scoped tool set.
   "empty-mode" [empty-mode/run empty-mode/default-prompt]
   ;; Use a local Model Context Protocol (MCP) server to list files.
   "mcp-local-server" [mcp-local-server/run mcp-local-server/default-prompt]
   ;; Pass the MCP server's file names to a Clojure custom tool.
   "mcp-local-server-with-custom-tools" [mcp-local-server-with-custom-tools/run mcp-local-server-with-custom-tools/default-prompt]})

;; Select these by name rather than running them in the default suite.
(def named-demos
  {;; Execute one approved Bash command and deny another.
   "permission-bash" [permission-bash/run]
   ;; Send a structured-output request and decode its JSON without query-json!!.
   "structured-output-primitive" [structured-output-primitive/run structured-output-primitive/default-prompt]
   ;; Read an answer from stdin before starting the model turn.
   "user-input-stdin" [user-input-stdin/run user-input-stdin/default-prompt]})

(defn selected [demo prompts]
  (if (nil? demo)
    portable
    (let [all (merge demos named-demos optional-demos)
          [run & defaults :as entry] (get all demo)]
      (when-not entry (throw (ex-info "Unknown live demo" {:demo demo :available (keys all)})))
      (when (and (seq prompts)
                 (or (empty? defaults) (some str/blank? prompts)
                     (and (not (#{"basic-chat" "query-multi" "tool-integration" "infinite-sessions" "multi-agent"} demo))
                          (next prompts))))
        (throw (ex-info "Unexpected demo arguments" {:demo demo :default-prompts defaults})))
      [[demo (cons run (or (seq prompts) defaults))]])))

(defn -main [state-dir & [demo & prompts]]
  (try
    (let [state-dir (.getCanonicalPath (java.io.File. state-dir))
          runs (selected demo prompts)
          model (not-empty (System/getenv "COPILOT_DEMO_MODEL"))
          client-options {:mode :empty :base-directory state-dir :github {:use-logged-in-user? true}}]
      (if (contains? optional-demos demo)
        (let [[_ [run & args]] (first runs)]
          (println "Live demo:" demo)
          (apply run state-dir args))
        (do
          (println "Live demos:" (count runs) "| GitHub Copilot model:" (or model "account default"))
          (copilot/with-client [client client-options]
            (when-not (:authenticated? (copilot/await!! (copilot/auth-status client)))
              (throw (ex-info "No account available in isolated demo mode. Sign in with GitHub CLI (gh auth login) using a Copilot-enabled account, or omit --live." {}))))
          (let [options (cond-> {:tools {:available-tools []} :working-directory state-dir
                                 :enable-config-discovery? false :github {:telemetry-enabled? false}}
                          model (assoc :model model))]
            (doseq [[name [run & args]] runs]
              (println "\nLive demo:" name)
              (apply run client-options options args))))))
    (finally (shutdown-agents))))
