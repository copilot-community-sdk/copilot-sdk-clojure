(ns live-examples
  "Run the portable examples, in teaching order, against your Copilot account.")

(def portable
  '[query basic-chat query-multi session-resume structured-answer structured-output
    query-streaming query-async session-events file-selection file-attachments
    tool-integration permission-policy user-input-simple user-input ask-user-failure
    elicitation-provider metadata-api extension-events model-switch reasoning-effort infinite-sessions
    config-skill-output lifecycle-hooks multi-agent manual-tool-resume])

(defn -main []
  (doseq [example portable]
    (println "\nLive example:" example)
    ((requiring-resolve (symbol (str example) "-main")))))
