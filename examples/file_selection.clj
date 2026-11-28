(ns file-selection
  "Attach a selected range from a private sample file to a question."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [copilot.sdk :as copilot]
            [copilot.sdk.helpers :as h])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(def default-prompt "Which herb grows in the attached garden note?")

(defn run
  ([client-options session-options] (run client-options session-options default-prompt))
  ([client-options session-options prompt]
   (copilot/with-client [client client-options]
     (let [note "The community garden grows lemon thyme."
           path (Files/createTempFile (.toPath (io/file (:working-directory session-options)))
                                      "garden-note-" ".txt" (make-array FileAttribute 0))]
       (try
         (spit (.toFile path) (str note "\nThe next workday is Saturday.\n") :encoding "UTF-8")
         (println "Attachment:" (str (.getFileName path)))
         (copilot/with-session [session client session-options]
           (println "You:" prompt)
           (let [answer (h/query!! session {:prompt prompt
                                            :attachments [{:type :selection :file-path (str path)
                                                           :display-name (str (.getFileName path))
                                                           :text note :selection-range {:start {:line 0 :character 0}
                                                                                        :end {:line 0 :character (count note)}}}]})]
             (when (str/blank? answer)
               (throw (ex-info "The model returned no chat answer" {})))
             (println "Assistant:" answer)
             answer))
         (finally (Files/delete path)))))))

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
