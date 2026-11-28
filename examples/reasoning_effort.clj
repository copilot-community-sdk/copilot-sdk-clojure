(ns reasoning-effort
  "Select an advertised reasoning effort for a model that supports it."
  (:require [clojure.string :as str]
            [copilot.sdk :as copilot]
            [copilot.sdk.helpers :as h]))

(def default-prompt "What number comes next in 2, 6, 12, 20? Explain the pattern briefly.")

(defn- supported? [model id effort]
  (let [levels (:supported-reasoning-efforts model)]
    (and (or (nil? id) (= id (:id model)))
         (if effort (some #{effort} levels) (seq levels)))))

(defn run [client-options options & prompts]
  (when (next prompts) (throw (ex-info "Expected at most one prompt" {})))
  (let [prompt (or (first prompts) default-prompt)]
    (copilot/with-client [client client-options]
      (let [requested (:model options)
            requested-effort (not-empty (System/getenv "COPILOT_DEMO_REASONING_EFFORT"))
            models (copilot/await!! (copilot/list-models client))
            model (first (filter #(supported? % requested requested-effort) models))
            levels (:supported-reasoning-efforts model)
            effort (or requested-effort (some #{"low"} levels) (first levels))]
        (when-not model
          (throw (ex-info "No matching model advertises the requested reasoning effort"
                          {:requested-model requested :requested-effort requested-effort})))
        (copilot/with-session [session client options]
          (println "Model:" (:id model) "| supported efforts:" levels "| selected:" effort)
          (copilot/await!! (copilot/set-model! session (:id model) {:reasoning-effort effort}))
          (println "You:" prompt)
          (let [answer (h/query!! session prompt)]
            (when (str/blank? answer) (throw (ex-info "The model returned no chat answer" {})))
            (println "Assistant:" answer)
            answer))))))

(defn -main [state-dir & args]
  (try
    (let [state-dir (.getCanonicalPath (java.io.File. state-dir))
          model (not-empty (System/getenv "COPILOT_DEMO_MODEL"))
          options (cond-> {:working-directory state-dir :tools {:available-tools []}
                           :enable-config-discovery? false :github {:telemetry-enabled? false}}
                    model (assoc :model model))
          client-options {:mode :empty :base-directory state-dir :github {:use-logged-in-user? true}}]
      (apply run client-options options args))
    (finally (shutdown-agents))))
