(ns user-input-simple
  "Answer the model's ask_user question in application code."
  (:require [copilot.sdk.helpers :as h]))

(defn- answer [{:keys [question choices allow-freeform?]} _]
  (let [choice (or (first choices) (when allow-freeform? "concise"))]
    ;; With no choices and no free-form input, no answer is permitted.
    (when-not choice (throw (ex-info "No permitted answer" {})))
    (println "Question:" question "| answer:" choice)
    {:answer choice :was-freeform? (empty? choices)}))

(def config
  {:client {:mode :empty :base-directory "target/copilot-demo"
            :github {:use-logged-in-user? true}}
   :session {:tools {:available-tools ["builtin:ask_user"]}
             :interaction {:ask-user-variant :legacy :on-user-input-request answer}}})

(defn -main []
  (let [prompt "Use ask_user once to ask whether I prefer concise or verbose output. Then greet me in that style."]
    (println "You:" prompt)
    (println "Assistant:" (h/query-once!! config prompt))))
