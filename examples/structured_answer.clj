(ns structured-answer
  "Request and validate a JSON answer with model-estimated confidence."
  (:require [clojure.string :as str]
            [copilot.sdk :as copilot]
            [copilot.sdk.helpers :as h]))

(def default-prompt
  "What is the capital of France? Return the answer with a confidence from 0 to 1.")

(defn run
  ([client-options session-options] (run client-options session-options default-prompt))
  ([client-options session-options prompt]
   (let [schema {:type "object" :properties {:answer {:type "string"}
                                             :confidence {:type "number" :description "A confidence estimate from 0 to 1."}}
                 :required ["answer" "confidence"] :additionalProperties false}]
     (copilot/with-client [client client-options]
       (copilot/with-session [session client session-options]
         (println "You:" prompt)
         (let [{:strs [answer confidence] :as result} (h/query-json!! session {:prompt prompt :response-schema schema})]
           (when-not (and (map? result) (= #{"answer" "confidence"} (set (keys result)))
                          (string? answer) (not (str/blank? answer))
                          (number? confidence) (<= 0 confidence 1))
             (throw (ex-info "Expected a text answer and confidence between zero and one" {})))
           (println "Answer:" answer "| reported confidence:" (str confidence))
           result))))))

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
