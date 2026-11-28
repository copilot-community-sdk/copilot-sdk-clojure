(ns user-input
  "Answer a question with a preset, then demonstrate a skipped question."
  (:require [clojure.string :as str]
            [copilot.sdk :as copilot]))

(def default-prompt
  "Use ask_user once to ask me to choose Blue or Green. Report my answer, or say no answer was available. Do not retry.")

(defn- ask!! [client options prompt answer!]
  (let [handled (atom false)
        handle (fn [{:keys [question] :as request} _]
                 (println "Question:" question)
                 (if-let [reply (answer! request)]
                   (do (reset! handled true) reply)
                   (do (println "Input: skipped")
                       (reset! handled true)
                       ;; Legacy ask_user has no cancel result.
                       (throw (ex-info "Skipped the demo question" {})))))]
    (copilot/with-session
      [session client (assoc options :tools {:available-tools ["builtin:ask_user"]}
                             :interaction {:ask-user-variant :legacy :on-user-input-request handle})]
      (println "You:" prompt)
      (let [reply (copilot/send-and-wait!! session {:prompt prompt :timeout-ms 60000})
            answer (get-in reply [:data :content])]
        (when-not @handled (throw (ex-info "No ask_user request was handled" {})))
        (when (str/blank? answer) (throw (ex-info "The model returned no answer" {})))
        (println "Assistant:" answer)
        answer))))

(defn run
  ([client-options session-options] (run client-options session-options default-prompt))
  ([client-options session-options prompt]
   (copilot/with-client [client client-options]
     (println "When the application answers:")
     (let [answered (ask!! client session-options prompt
                           (fn [{:keys [choices allow-freeform?]}]
                             (let [answer (or (first choices) (when allow-freeform? "concise"))]
                               (when-not answer (throw (ex-info "No permitted preset answer" {})))
                               (println "Preset:" answer)
                               {:answer answer :was-freeform? (empty? choices)})))]
       (println "When the application skips the question:")
       {:answered answered :skipped (ask!! client session-options prompt (constantly nil))}))))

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
