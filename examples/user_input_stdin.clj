(ns user-input-stdin
  "Answer the model's ask_user question with a line typed in the terminal.
  The line is read before the turn starts, so no turn waits for a person."
  (:require [copilot.sdk.helpers :as h]))

(defn -main []
  (println "Type your answer (for example, Green), or press Ctrl-D to skip:")
  (let [line (read-line)
        answer (fn [{:keys [question choices allow-freeform?]} _]
                 (println "Question:" question)
                 (cond
                   (some #{line} choices) {:answer line :was-freeform? false}
                   (and line allow-freeform?) {:answer line :was-freeform? true}
                   ;; The legacy ask_user tool has no cancel result.
                   :else (throw (ex-info "No answer" {}))))
        config {:client {:mode :empty :base-directory "target/copilot-demo"
                         :github {:use-logged-in-user? true}}
                :session {:tools {:available-tools ["builtin:ask_user"]}
                          :interaction {:ask-user-variant :legacy :on-user-input-request answer}}}]
    (println "Assistant:"
             (h/query-once!! config "Use ask_user once to ask me to choose Blue or Green. Report my answer, or say no answer was available. Do not retry."))))
