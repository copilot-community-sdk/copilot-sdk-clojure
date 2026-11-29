(ns structured-answer
  "Ask for JSON that matches a schema. The schema requests a shape; the
  application still checks the values."
  (:require [copilot.sdk.helpers :as h]))

(def config
  {:client {:mode :empty :base-directory "target/copilot-demo"
            :github {:use-logged-in-user? true}}
   :session {:tools {:available-tools []}}})

;; Some providers reject numeric minimum and maximum, so the range is checked below.
(def answer-schema
  {:type "object"
   :properties {:answer {:type "string"}
                :confidence {:type "number" :description "A confidence estimate from 0 to 1."}}
   :required ["answer" "confidence"]
   :additionalProperties false})

(defn -main []
  (let [{:strs [answer confidence]}
        (h/with-conversation [session config]
          (h/query-json!! session {:prompt "What is the capital of France? Include your confidence."
                                   :response-schema answer-schema}))]
    (when-not (and (string? answer) (number? confidence) (<= 0 confidence 1))
      (throw (ex-info "Expected an answer and a confidence between 0 and 1" {:answer answer :confidence confidence})))
    ;; Confidence is the model's own estimate, not a measured probability.
    (println "Answer:" answer "| confidence:" (str confidence))))
