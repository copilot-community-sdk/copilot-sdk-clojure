(ns ask-user-failure
  "Skip the model's ask_user question. Throwing from the callback tells the
  model that no answer is available; the turn can still finish."
  (:require [copilot.sdk.helpers :as h]))

(defn- skip [{:keys [question]} _]
  (println "Question:" question "| skipped")
  ;; The legacy ask_user tool has no cancel result.
  (throw (ex-info "No answer" {})))

(def config
  {:client {:mode :empty :base-directory "target/copilot-demo"
            :github {:use-logged-in-user? true}}
   :session {:tools {:available-tools ["builtin:ask_user"]}
             :interaction {:ask-user-variant :legacy :on-user-input-request skip}}})

(defn -main []
  (let [prompt "Use ask_user once to ask me to choose Blue or Green. Report my answer, or say no answer was available. Do not retry."]
    (println "You:" prompt)
    (println "Assistant:" (h/query-once!! config prompt))))
