(ns commands
  "Define slash commands for a session. A UI host, not the model, dispatches
  /guide or /status to these handlers; the same text in a prompt runs nothing.
  Register them when you open a session:

    (copilot/with-session [session client {:tools {:available-tools []}
                                           :interaction {:commands commands/commands}}]
      ...)")

(def commands
  [{:name "guide" :description "List the commands."
    :handler (fn [_] (println "Commands: /guide, /status"))}
   {:name "status" :description "Show the current session."
    :handler (fn [{:keys [session-id]}] (println "Session:" session-id))}])
