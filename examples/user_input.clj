(ns user-input
  "Answer the model's ask_user question, then skip it in a second session.
  Throwing from the callback tells the model that no answer is available."
  (:require [copilot.sdk :as copilot]
            [copilot.sdk.helpers :as h]))

(def client-options
  {:mode :empty :base-directory "target/copilot-demo" :github {:use-logged-in-user? true}})

(defn- choose-first [{:keys [question choices allow-freeform?]} _]
  (let [choice (or (first choices) (when allow-freeform? "Blue"))]
    ;; With no choices and no free-form input, no answer is permitted.
    (when-not choice (throw (ex-info "No permitted answer" {})))
    (println "Question:" question "| answer:" choice)
    {:answer choice :was-freeform? (empty? choices)}))

(defn- skip [{:keys [question]} _]
  (println "Question:" question "| skipped")
  ;; The legacy ask_user tool has no cancel result.
  (throw (ex-info "No answer" {})))

(defn -main []
  (copilot/with-client [client client-options]
    (doseq [answer [choose-first skip]]
      (copilot/with-session [session client {:tools {:available-tools ["builtin:ask_user"]}
                                             :interaction {:ask-user-variant :legacy
                                                           :on-user-input-request answer}}]
        (let [prompt "Use ask_user once to ask me to choose Blue or Green. Report my answer, or say no answer was available. Do not retry."]
          (println "You:" prompt)
          (println "Assistant:" (h/query!! session prompt)))))))
