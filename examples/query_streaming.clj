(ns query-streaming
  "Display streamed text with a callback and receive the final answer separately."
  (:require [clojure.string :as str]
            [copilot.sdk :as copilot]))

(def default-prompt "Explain immutability in two short sentences.")

(defn run
  ([client-options session-options] (run client-options session-options default-prompt))
  ([client-options session-options prompt]
   (let [text (atom "")
         observe (fn [{:keys [type data error]}]
                   (when error (binding [*out* *err*] (println "Live display stopped:" (:type (ex-data error)))))
                   (when (= type :copilot/assistant.message_delta)
                     (let [delta (:delta-content data)]
                       (swap! text str delta)
                       (print delta) (flush))))]
     (copilot/with-client [client client-options]
       (copilot/with-session [session client (assoc session-options :events {:streaming? true :on-event observe})]
         (println "You:" prompt)
         (print "Live: ") (flush)
         (let [reply (copilot/send-and-wait!! session {:prompt prompt :timeout-ms 60000})
               answer (get-in reply [:data :content])]
           (when (str/blank? answer) (throw (ex-info "The model returned no final answer" {})))
           (println)
           (println "Final:" answer)
           {:streamed @text :final answer}))))))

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
