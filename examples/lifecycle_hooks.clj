(ns lifecycle-hooks
  "Observe and steer a turn with lifecycle hooks. Hooks add context to the
  prompt and to a subagent, and report tool, agent and session events."
  (:require [copilot.sdk :as copilot]
            [copilot.sdk.helpers :as h]))

(def client-options
  {:mode :empty :base-directory "target/copilot-demo" :github {:use-logged-in-user? true}})

(def audience-brief "Explain this to a new reader. Use plain language and give one everyday example.")
(def reader-brief "Give the writer a short factual explanation, not a finished article.")

(defn- say
  "Hooks can run at the same time on different threads; print each line whole."
  [& parts]
  (locking *out* (apply println parts)))

(def handlers
  {:on-session-start (fn [{:keys [source]} _] (say "Hook session-start:" source))
   :on-user-prompt-submitted (fn [_ _]
                               (say "Hook prompt: added the audience brief")
                               {:additional-context audience-brief})
   :on-pre-tool-use (fn [{:keys [tool-name]} _] (say "Hook pre-tool:" tool-name))
   :on-post-tool-use (fn [{:keys [tool-name]} _] (say "Hook post-tool:" tool-name))
   :on-subagent-start (fn [{:keys [agent-name]} _]
                        (say "Hook subagent-start:" agent-name)
                        {:additional-context reader-brief})
   :on-subagent-stop (fn [{:keys [agent-name]} _] (say "Hook subagent-stop:" agent-name))
   :on-agent-stop (fn [{:keys [stop-reason]} _] (say "Hook agent-stop:" stop-reason))
   :on-session-end (fn [{:keys [reason]} _] (say "Hook session-end:" reason))
   :on-error-occurred (fn [{:keys [error]} _]
                        (say "Hook error:" error)
                        {:error-handling :abort})})

(def reader
  {:name "reader" :description "Prepare a factual note for the writer."
   :prompt "Give one fact that helps answer the reader's question." :tools []})

(defn -main []
  (copilot/with-client [client client-options]
    (copilot/with-session [session client {:tools {:available-tools ["builtin:task"]}
                                           :agents {:included-builtin-agents [] :definitions [reader]}
                                           :hooks {:enable-host-hooks? false :handlers handlers}}]
      (let [prompt "Call the reader agent once with the task tool. Use its note to answer: Why do bridges have expansion joints?"]
        (say "You:" prompt)
        (say "Assistant:" (h/query!! session prompt))))))
