(ns file-attachments
  "Attach a file reference and give the model a tool that reads it. A path
  alone does not put the file's contents in the prompt."
  (:require [clojure.java.io :as io]
            [copilot.sdk :as copilot]
            [copilot.sdk.helpers :as h]))

(def manifest (io/file "target/copilot-demo/sample-deps.edn"))

(def read-attachment
  {:name "read_attachment" :description "Read the attached dependency manifest."
   :parameters {:type "object" :properties {}}
   :handler (fn [_ _]
              (println "Tool read_attachment:" (.getName manifest))
              (slurp manifest))})

(def config
  {:client {:mode :empty :base-directory "target/copilot-demo"
            :github {:use-logged-in-user? true}}
   :session {:tools {:available-tools ["custom:read_attachment"] :definitions [read-attachment]}
             ;; The tool list allows only read_attachment, so approve its calls.
             :permissions {:on-request copilot/approve-all}}})

(defn -main []
  (io/make-parents manifest)
  (spit manifest "{:deps {org.clojure/data.json {:mvn/version \"2.5.1\"}}}")
  (println "Assistant:"
           (h/query-once!! config {:prompt "Read the attached manifest with read_attachment, then name its dependency."
                                   :attachments [{:type :file :path (.getAbsolutePath manifest)}]})))
