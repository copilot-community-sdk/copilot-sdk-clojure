(ns model-switch
  "Switch the model in the middle of a conversation. The session keeps its
  history, so the second model can answer a question about the first turn."
  (:require [copilot.sdk :as copilot]
            [copilot.sdk.helpers :as h]))

(def client-options
  {:mode :empty :base-directory "target/copilot-demo" :github {:use-logged-in-user? true}})

(defn- ask [session prompt]
  (println "You:" prompt)
  (println "Assistant:" (h/query!! session prompt)))

(defn -main []
  (copilot/with-client [client client-options]
    (let [[first-model second-model] (map :id (copilot/await!! (copilot/list-models client)))]
      (when-not second-model
        (throw (ex-info "This example needs two available models" {})))
      (copilot/with-session [session client {:tools {:available-tools []} :model first-model}]
        (println "Model:" first-model)
        (ask session "Remember my project name: Maple Lantern. Confirm its name.")
        (let [{:keys [status deferred? model-id]} (copilot/await!! (copilot/switch-model! session second-model))]
          (println "Switch:" status)
          (when (and (not deferred?) (#{:applied :unchanged} status))
            (println "Model:" model-id)
            (ask session "What project name did I give you? Answer with the name only.")))))))
