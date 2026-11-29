(ns reasoning-effort
  "Select a reasoning effort that a model advertises. list-models reports the
  supported levels for each model."
  (:require [copilot.sdk :as copilot]
            [copilot.sdk.helpers :as h]))

(def client-options
  {:mode :empty :base-directory "target/copilot-demo" :github {:use-logged-in-user? true}})

(defn -main []
  (copilot/with-client [client client-options]
    (let [model (some #(when (seq (:supported-reasoning-efforts %)) %)
                      (copilot/await!! (copilot/list-models client)))
          effort (first (:supported-reasoning-efforts model))]
      (when-not model
        (throw (ex-info "No available model reports a reasoning effort" {})))
      (println "Model:" (:id model) "| reasoning effort:" effort)
      (copilot/with-session [session client {:tools {:available-tools []} :model (:id model)
                                             :inference {:reasoning-effort effort}}]
        (let [prompt "What number comes next in 2, 6, 12, 20? Explain the pattern briefly."]
          (println "You:" prompt)
          (println "Assistant:" (h/query!! session prompt)))))))
