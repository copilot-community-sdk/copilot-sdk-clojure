(ns file-attachments
  "Attach a private sample manifest and allow one custom tool to read it."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [copilot.sdk :as copilot]
            [copilot.sdk.helpers :as h])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(def default-prompt "Read the attached manifest with read_attachment, then name its dependency.")

(defn run
  ([client-options session-options] (run client-options session-options default-prompt))
  ([client-options session-options prompt]
   (copilot/with-client [client client-options]
     (let [path (Files/createTempFile (.toPath (io/file (:working-directory session-options)))
                                      "sample-deps-" ".edn" (make-array FileAttribute 0))
           read? (atom false)
           tool {:name "read_attachment" :description "Read the single attached demo manifest."
                 :parameters {:type "object" :properties {} :additionalProperties false}
                 :handler (fn [_ _]
                            (println "Reading attachment:" (str (.getFileName path)))
                            (reset! read? true)
                            (slurp (.toFile path) :encoding "UTF-8"))}
           permit (fn [{:keys [kind tool-name args]} _]
                    (if (and (= kind "custom-tool") (= tool-name (:name tool)) (= args {}))
                      {:kind :approve-once} {:kind :reject}))]
       (try
         (spit (.toFile path) "{:deps {org.clojure/data.json {:mvn/version \"2.5.1\"}}}" :encoding "UTF-8")
         (println "Attached manifest:" (str (.getFileName path)))
         (copilot/with-session [session client (assoc session-options
                                                      :tools {:available-tools ["custom:read_attachment"] :definitions [tool]}
                                                      :permissions {:on-request permit})]
           (println "You:" prompt)
           (let [answer (h/query!! session {:prompt prompt :attachments [{:type :file :path (str path)}]})]
             (when (str/blank? answer)
               (throw (ex-info "The model returned no chat answer" {})))
             (println "Assistant:" answer)
             (when-not @read? (throw (ex-info "The model did not read the attached manifest" {})))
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
