(ns model-switch
  "Switch between two models while keeping one conversation's history."
  (:require [clojure.string :as str]
            [copilot.sdk :as copilot]
            [copilot.sdk.helpers :as h]))

(def default-prompt
  "What project name did I give you? Answer with the name only.")

(defn- ask [session prompt]
  (println "You:" prompt)
  (let [answer (h/query!! session prompt)]
    (when (str/blank? answer) (throw (ex-info "The model returned no chat answer" {})))
    (println "Assistant:" answer)
    answer))

(defn run
  ([client-options session-options] (run client-options session-options default-prompt))
  ([client-options session-options prompt]
   (copilot/with-client [client client-options]
     (let [models (copilot/await!! (copilot/list-models client))
           first-id (or (:model session-options) (:id (first models)))
           second-id (some #(when (not= first-id (:id %)) (:id %)) models)]
       (when-not (and first-id second-id)
         (throw (ex-info "Model switching needs two available models" {:initial-model first-id})))
       (copilot/with-session [session client (assoc session-options :model first-id)]
         (println "Initial model:" first-id)
         (ask session "Remember my project name: Maple Lantern. Confirm its name.")
         (copilot/await!! (copilot/set-model! session second-id))
         (println "Switched to:" second-id)
         (ask session prompt))))))

(defn -main [state-dir & args]
  (try
    (let [state-dir (.getCanonicalPath (java.io.File. state-dir))
          model (not-empty (System/getenv "COPILOT_DEMO_MODEL"))
          options (cond-> {:working-directory state-dir :tools {:available-tools []}
                           :enable-config-discovery? false :github {:telemetry-enabled? false}}
                    model (assoc :model model))
          client-options {:mode :empty :base-directory state-dir
                          :github {:use-logged-in-user? true}}]
      (apply run client-options options args))
    (finally (shutdown-agents))))
