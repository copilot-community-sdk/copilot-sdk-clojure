(ns user-input-simple
  "Answer the model's ask_user question in application code."
  (:require [copilot.sdk.helpers :as h]))

(defn- answer [{:keys [question choices]} _]
  (let [choice (or (first choices) "concise")]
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
