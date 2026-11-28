(ns user-input-stdin
  "Read one answer before a turn and match it to the offered choices."
  (:require [clojure.string :as str]
            [copilot.sdk :as copilot]))

(def default-prompt
  "Use ask_user once to ask me to choose Blue or Green. Report my answer, or say no answer was available. Do not retry.")

(defn run
  ([client-options session-options] (run client-options session-options default-prompt))
  ([client-options session-options prompt] (run client-options session-options prompt read-line))
  ([client-options session-options prompt input!]
   (println "Supply one answer for this demo before the turn starts.")
   (println "Enter the text you want to answer (for example, Green), or EOF to skip:")
   (flush)
   (let [line (input!)
         handled (atom false)
         handle (fn [{:keys [question choices allow-freeform?]} _]
                  (println "Question:" question)
                  (doseq [[i text] (map-indexed vector choices)] (println (str (inc i) ".") text))
                  (if (nil? line)
                    (do (println "Input: EOF")
                        (println "Input: skipped")
                        (reset! handled true)
                        ;; Legacy ask_user has no cancel result.
                        (throw (ex-info "Skipped the demo question" {})))
                    (let [selected (some #{line} choices)]
                      (cond
                        selected (do (reset! handled true) {:answer selected :was-freeform? false})
                        (and allow-freeform? (not (str/blank? line)))
                        (do (reset! handled true) {:answer line :was-freeform? true})
                        :else (throw (ex-info "Expected one of the offered choices" {}))))))]
     (copilot/with-client [client client-options]
       (copilot/with-session
         [session client (assoc session-options :tools {:available-tools ["builtin:ask_user"]}
                                :interaction {:ask-user-variant :legacy :on-user-input-request handle})]
         (println "You:" prompt)
         (let [reply (copilot/send-and-wait!! session {:prompt prompt :timeout-ms 60000})
               answer (get-in reply [:data :content])]
           (when-not @handled (throw (ex-info "No ask_user request was handled" {})))
           (when (str/blank? answer) (throw (ex-info "The model returned no answer" {})))
           (println "Assistant:" answer)
           answer))))))

(defn -main
  ([state-dir] (-main state-dir default-prompt))
  ([state-dir prompt]
   (try
     (let [state-dir (.getCanonicalPath (java.io.File. state-dir))
           model (not-empty (System/getenv "COPILOT_DEMO_MODEL"))
           options (cond-> {:working-directory state-dir :tools {:available-tools []}
                            :enable-config-discovery? false :github {:telemetry-enabled? false}}
                     model (assoc :model model))
           client-options {:mode :empty :base-directory state-dir
                           :github {:use-logged-in-user? true}}]
       (run client-options options prompt))
     (finally (shutdown-agents)))))
