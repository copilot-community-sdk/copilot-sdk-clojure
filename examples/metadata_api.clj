(ns metadata-api
  "Inspect the native runtime and find a session in its private demo store."
  (:require [copilot.sdk :as copilot]))

(defn run [client-options session-options]
  (copilot/with-client [client client-options]
    (let [{:keys [version protocol-version]} (copilot/await!! (copilot/status client))
          id (copilot/with-session [session client (assoc session-options :name "Metadata example")]
               (copilot/session-id session))
          listed (copilot/await!! (copilot/list-sessions client {:cwd (:working-directory session-options)}))
          metadata (copilot/await!! (copilot/session-metadata client id))]
      (when-not (and (= id (:session-id metadata)) (some #(= id (:session-id %)) listed))
        (throw (ex-info "The new demo session was not found in the store" {:session-id id})))
      (println "Runtime:" version "| protocol:" protocol-version)
      (println "Saved session:" id "| last modified:" (str (:modified-time metadata)))
      (copilot/delete-session!! client id)
      (println "Deleted this demo session.")
      :found-and-deleted)))

(defn -main [state-dir & args]
  (try
    (let [model (not-empty (System/getenv "COPILOT_DEMO_MODEL"))
          options (cond-> {:working-directory state-dir :tools {:available-tools []}
                           :enable-config-discovery? false :github {:telemetry-enabled? false}}
                    model (assoc :model model))
          client-options {:mode :empty :base-directory state-dir
                          :github {:use-logged-in-user? true}}]
      (apply run client-options options args))
    (finally (shutdown-agents))))
